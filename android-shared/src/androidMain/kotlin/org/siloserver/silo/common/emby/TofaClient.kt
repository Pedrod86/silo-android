package org.siloserver.silo.common.emby

import android.content.Context
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient.Account

/**
 * OmniPlay Media Tofa: signs in with a code approved in the viewer's Tofa account,
 * finds the account's servers, and talks to the server's public API
 * (docs.tofa.tv). Titles are turned into the shape Emby uses, so the OmniPlay Media
 * screens show every server the same way.
 *
 * Every profile of a server shares one sign-in, kept here rather than in the
 * [Account]: Tofa replaces the refresh token as it is used, and using an old
 * one signs the device out. [Account.userId] is the Tofa profile.
 *
 * Tofa keeps watch state per file, and episodes have no address of their own,
 * so ids here are "ep:show:episode" and "se:show:season" for those.
 */
object TofaClient {

    /** Tofa's account service; tests point it at a stand-in. */
    internal var cloud = "https://api.tofa.tv"
    private const val PREFS = "silo_plus_tofa"
    private const val KEY = "session"
    private const val TAG = "OmniplayTofa"
    private const val URL_SCHEME = "tofa:"
    private const val TICKS_PER_MS = 10_000L
    private const val DAY_MS = 86_400_000L

    data class Code(val deviceCode: String, val userCode: String, val link: String, val expiresSeconds: Int, val intervalSeconds: Int)
    data class Server(val name: String, val id: String, val raw: JSONObject)
    data class Profile(val id: String, val name: String, val locked: Boolean)

    class TofaException(message: String) : IOException(message)

    /** [message] stays "HTTP 401" for a refused sign-in, which the server screen looks for. */
    private class HttpError(val code: Int, val error: String, val detail: String) :
        IOException(if (code == 401 || detail.isBlank()) "HTTP $code" else detail)

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Mutex()
    private val addressLock = Mutex()

    // ---------- the saved sign-in ----------

    /**
     * server, access, refresh, expires, base (the address in use), urls (every
     * address, best first) and profiles {id: {name, locked, token, expires}}.
     */
    @Volatile private var session: JSONObject? = null
    @Volatile private var checkedAddressAt = 0L

    /** The artwork token and the profile it was made for. */
    @Volatile private var imageToken = ""
    @Volatile private var imageTokenFor = ""
    @Volatile private var imageTokenUntil = 0L

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun session(c: Context): JSONObject {
        session?.let { return it }
        val stored = EmbyClient.unseal(prefs(c).getString(KEY, "").orEmpty())
        return runCatching { JSONObject(stored) }.getOrNull()?.also { session = it } ?: throw HttpError(401, "not_signed_in", "")
    }

    /** Changes the saved sign-in and writes it before anything uses the new values. */
    @Synchronized
    private fun update(c: Context, change: JSONObject.() -> Unit) {
        val next = JSONObject((session ?: JSONObject()).toString()).apply(change)
        session = next
        prefs(c).edit().putString(KEY, EmbyClient.seal(next.toString())).commit()
    }

    @Synchronized
    internal fun clear(c: Context) {
        session = null
        imageToken = ""
        prefs(c).edit().remove(KEY).apply()
    }

    private fun base(c: Context): String = session(c).optString("base")

    private fun saveTokens(c: Context, granted: JSONObject) = update(c) {
        put("access", granted.getString("access_token"))
        granted.optString("refresh_token").takeIf { it.isNotEmpty() && it != "null" }?.let { put("refresh", it) }
        val life = granted.optLong("expires_in", 3600) * 1000
        put("life", life)
        put("expires", System.currentTimeMillis() + life)
    }

    // ---------- HTTP ----------

    private fun version(c: Context) =
        runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "1.0"

    private fun http(
        c: Context,
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        json: JSONObject? = null,
        form: String? = null,
        connectMs: Int = 8_000,
        readMs: Int = 30_000,
    ): Any? {
        val con = URL(url).openConnection() as HttpURLConnection
        try {
            con.requestMethod = method
            con.connectTimeout = connectMs
            con.readTimeout = readMs
            // A sign-in token must not follow a redirect to another host.
            con.instanceFollowRedirects = false
            con.setRequestProperty("Accept", "application/json")
            con.setRequestProperty("User-Agent", "OmniPlay Media/${version(c)}")
            headers.forEach { (k, v) -> con.setRequestProperty(k, v) }
            val body = json?.toString() ?: form
            if (body != null) {
                con.doOutput = true
                con.setRequestProperty("Content-Type", if (json != null) "application/json" else "application/x-www-form-urlencoded")
                con.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = con.responseCode
            if (code !in 200..299) {
                val text = runCatching { con.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                val o = runCatching { JSONObject(text) }.getOrNull()
                throw HttpError(code, o?.optString("error").orEmpty(), o?.optString("message").orEmpty())
            }
            val text = con.inputStream.bufferedReader().use { it.readText() }.trim()
            return when {
                text.startsWith("{") -> JSONObject(text)
                text.startsWith("[") -> JSONArray(text)
                else -> null
            }
        } finally {
            con.disconnect()
        }
    }

    private fun bearer(token: String) = mapOf("Authorization" to "Bearer $token")

    /** The address didn't lead to the server (as opposed to the server refusing). */
    private fun unreachable(t: Throwable) = when (t) {
        is HttpError -> t.code == 502 || t.code == 504 || (t.code == 503 && t.error in setOf("server_relay_not_connected", "server_offline"))
        else -> t is IOException
    }

    /** One call to the server as [profileId], renewing the sign-in and changing address when needed. */
    private suspend fun api(c: Context, profileId: String, method: String, path: String, json: JSONObject? = null): Any? = withContext(Dispatchers.IO) {
        renew(c)
        var sent = ""
        fun send(): Any? {
            val s = session(c)
            sent = s.optString("access")
            val headers = HashMap(bearer(sent))
            headers["X-Tofa-Device-Id"] = EmbyClient.deviceId(c)
            headers["X-Tofa-Client"] = "OmniPlay Media"
            headers["X-Tofa-Client-Version"] = version(c)
            headers["X-Tofa-Platform"] = "android"
            headers["X-Tofa-Device-Name"] = (android.os.Build.MODEL ?: "Android").filter { it.code in 32..126 }
            val pin = pinToken(c, profileId)
            if (pin != null) headers["X-Profile-Token"] = pin else if (profileId.isNotEmpty()) headers["X-Profile-Id"] = profileId
            return http(c, method, s.optString("base") + path, headers, json)
        }
        try {
            send()
        } catch (t: IOException) {
            when {
                t is HttpError && t.code in setOf(401, 403) && needsPin(c, profileId) ->
                    throw TofaException("This Tofa profile is locked. Open Tofa in OmniPlay Media and enter its PIN.")
                t is HttpError && t.code == 401 -> {
                    renew(c, refused = sent)
                    send()
                }
                unreachable(t) -> {
                    val before = base(c)
                    findAddress(c, failed = before)
                    if (base(c) == before) throw t
                    send()
                }
                else -> throw t
            }
        }
    }

    private suspend fun getObject(c: Context, a: Account, path: String): JSONObject =
        api(c, a.userId, "GET", path) as? JSONObject ?: JSONObject()

    private suspend fun getArray(c: Context, a: Account, path: String): List<JSONObject> = when (val r = api(c, a.userId, "GET", path)) {
        is JSONArray -> r.objects()
        is JSONObject -> r.optJSONArray("items").objects()
        else -> emptyList()
    }

    /** Renews the sign-in when it is due, or when the server refused the access token [refused]. */
    private suspend fun renew(c: Context, refused: String? = null) {
        val force = refused != null
        fun due(s: JSONObject): Boolean =
            System.currentTimeMillis() > s.optLong("expires") - minOf(7 * DAY_MS, s.optLong("life") / 2)
        // The token that was refused, not the newest: another call may have renewed it since.
        val seen = refused ?: session(c).optString("access")
        if (!force && !due(session(c))) return
        refreshLock.withLock {
            val s = session(c)
            // Another call renewed it while this one waited.
            if (s.optString("access") != seen) return
            if (!force && !due(s)) return
            try {
                val granted = http(
                    c, "POST", "$cloud/servers/${s.optString("server")}/device-token/refresh",
                    json = JSONObject().put("refresh_token", s.optString("refresh")),
                ) as? JSONObject ?: throw TofaException("Tofa didn't renew the sign-in")
                saveTokens(c, granted)
            } catch (t: IOException) {
                val ended = t is HttpError && t.code in setOf(400, 401, 403)
                // Tofa's own service being unreachable doesn't end a sign-in that still works.
                if (!ended && !force && s.optLong("expires") > System.currentTimeMillis()) return
                throw if (ended) HttpError(401, "signed_out", "") else t
            }
        }
    }

    // ---------- addresses ----------

    /**
     * Whether [url] is this very server. A home address can belong to another
     * device on another network, which must never be sent the sign-in, so one
     * without encryption has to name the server's id.
     */
    private fun answers(c: Context, url: String, serverId: String): Boolean = runCatching {
        val r = http(c, "GET", "$url/api/v1/auth/status", connectMs = 3_500, readMs = 5_000) as? JSONObject ?: return false
        val id = r.optString("server_id")
        id == serverId || (url.startsWith("https://") && (id.isEmpty() || id == "null"))
    }.getOrDefault(false)

    /** Uses the best address that answers; [failed] is tried last. */
    private suspend fun findAddress(c: Context, failed: String? = null) = addressLock.withLock {
        val s = session(c)
        // Another call already moved to a working address.
        if (failed != null && s.optString("base") != failed) return@withLock
        val urls = s.optJSONArray("urls").strings().filter { it != failed }
        val works = coroutineScope { urls.map { u -> async(Dispatchers.IO) { u to answers(c, u, s.optString("server")) } }.awaitAll() }
        checkedAddressAt = System.currentTimeMillis()
        works.firstOrNull { it.second }?.first?.let { best -> if (best != s.optString("base")) update(c) { put("base", best) } }
        Unit
    }

    /** Back home after being out: returns to the home address, now and then. */
    private fun recheckAddress(c: Context) {
        val s = session ?: return
        if (s.optString("base") == s.optJSONArray("urls").strings().firstOrNull()) return
        if (System.currentTimeMillis() - checkedAddressAt < 5 * 60_000) return
        checkedAddressAt = System.currentTimeMillis()
        background.launch { runCatching { findAddress(c.applicationContext) } }
    }

    // ---------- sign in ----------

    /** A code to approve at Tofa's site, signed in to the viewer's own account. */
    suspend fun newCode(c: Context): Code = withContext(Dispatchers.IO) {
        val name = "OmniPlay Media on " + (android.os.Build.MODEL ?: "Android")
        val r = http(c, "POST", "$cloud/device/code", json = JSONObject().put("client_name", name).put("client_type", "android")) as? JSONObject
            ?: throw TofaException("Tofa didn't give a code")
        Code(r.getString("device_code"), r.getString("user_code"), r.getString("verification_uri"), r.optInt("expires_in", 600), r.optInt("interval", 5))
    }

    /** The account's short-lived token once the code is approved, otherwise null. */
    suspend fun checkCode(c: Context, code: Code): String? = withContext(Dispatchers.IO) {
        val form = "grant_type=${EmbyClient.enc("urn:ietf:params:oauth:grant-type:device_code")}&device_code=${EmbyClient.enc(code.deviceCode)}"
        try {
            (http(c, "POST", "$cloud/device/token", form = form) as? JSONObject)?.optString("access_token")?.takeIf { it.isNotEmpty() }
        } catch (e: HttpError) {
            if (e.error in setOf("authorization_pending", "slow_down") || e.code >= 500 || e.code == 429) null else throw TofaException(e.detail.ifBlank { "Tofa refused the code" })
        } catch (_: IOException) {
            null
        }
    }

    suspend fun servers(c: Context, accountToken: String): List<Server> = withContext(Dispatchers.IO) {
        val r = http(c, "GET", "$cloud/servers", bearer(accountToken))
        val list = if (r is JSONArray) r.objects() else (r as? JSONObject)?.optJSONArray("items").objects()
        list.filter { it.optString("id").isNotEmpty() }.map { Server(it.text("name") ?: "Tofa", it.optString("id"), it) }
    }

    /** Signs this device in to [server] and returns the profiles to choose from. */
    suspend fun connect(c: Context, server: Server, accountToken: String): List<Profile> = withContext(Dispatchers.IO) {
        val urls = LinkedHashSet<String>()
        server.raw.optJSONObject("connection")?.let { local ->
            val ip = local.text("local_ip")
            val port = local.optInt("port")
            if (ip != null && port > 0) urls += "http://${if (ip.contains(':')) "[$ip]" else ip}:$port"
        }
        runCatching { http(c, "GET", "$cloud/servers/${server.id}/connection-info", bearer(accountToken)) as? JSONObject }.getOrNull()
            ?.optJSONArray("candidates").objects()
            .filter { it.optString("type") in setOf("lan-direct", "wan-direct", "relay") && it.optBoolean("available", true) }
            .sortedBy { listOf("lan-direct", "wan-direct", "relay").indexOf(it.optString("type")) }
            .forEach { o -> o.text("url")?.let { urls += it.trimEnd('/') } }
        server.raw.text("connect_url")?.let { urls += it.trimEnd('/') }
        // Tofa's relay, for when no direct address answers. Kept last.
        val relay = "$cloud/servers/${server.id}/relay"
        urls -= relay
        urls += relay

        val found = coroutineScope { urls.map { u -> async { u to answers(c, u, server.id) } }.awaitAll() }.firstOrNull { it.second }?.first
            ?: throw TofaException("Couldn't reach ${server.name}. Check it's switched on and online, then try again.")
        val granted = http(c, "POST", "$cloud/servers/${server.id}/server-session", bearer(accountToken)) as? JSONObject
            ?: throw TofaException("Tofa didn't return a sign-in for ${server.name}")
        clear(c)
        update(c) {
            put("server", server.id)
            put("name", server.name)
            put("base", found)
            put("urls", JSONArray(urls.toList()))
            put("profiles", JSONObject())
        }
        saveTokens(c, granted)
        profiles(c)
    }

    /** Everyone on this Tofa account. */
    suspend fun profiles(c: Context): List<Profile> {
        val list = (api(c, "", "GET", "/api/v1/profiles") as? JSONArray).objects()
            .map { Profile(it.optString("id"), it.text("name") ?: "Tofa", it.optBoolean("is_locked")) }
        update(c) {
            val known = optJSONObject("profiles") ?: JSONObject()
            put("profiles", JSONObject().apply {
                list.forEach { put(it.id, (known.optJSONObject(it.id) ?: JSONObject()).put("name", it.name).put("locked", it.locked)) }
            })
        }
        return list
    }

    /** The account entry for one profile (not yet the active one). */
    fun accountFor(c: Context, profile: Profile): Account {
        val s = session(c)
        return Account(s.optString("base"), s.optString("name"), s.optString("server"), profile.id, profile.name, "tofa", EmbyClient.TOFA)
    }

    private fun pinToken(c: Context, profileId: String): String? {
        val p = session(c).optJSONObject("profiles")?.optJSONObject(profileId) ?: return null
        return p.text("token")?.takeIf { p.optLong("expires") > System.currentTimeMillis() + 30_000 }
    }

    /** A locked profile stays open for a few hours after its PIN, as the server decides. */
    fun needsPin(c: Context, profileId: String): Boolean = runCatching {
        session(c).optJSONObject("profiles")?.optJSONObject(profileId)?.optBoolean("locked") == true && pinToken(c, profileId) == null
    }.getOrDefault(false)

    suspend fun unlock(c: Context, profileId: String, pin: String) {
        val r = try {
            // Sent without the profile: the server refuses a locked one before its PIN.
            api(c, "", "POST", "/api/v1/profiles/${EmbyClient.enc(profileId)}/verify-pin", JSONObject().put("pin", pin)) as? JSONObject
        } catch (e: HttpError) {
            throw TofaException(if (e.code in setOf(400, 401, 403)) "Wrong PIN" else e.detail.ifBlank { "Tofa couldn't check the PIN (HTTP ${e.code})" })
        } ?: throw TofaException("Tofa couldn't check the PIN")
        update(c) {
            optJSONObject("profiles")?.optJSONObject(profileId)
                ?.put("token", r.getString("profile_token"))?.put("expires", time(r.optString("expires_at")) ?: (System.currentTimeMillis() + 3_600_000))
        }
    }

    // ---------- library ----------

    suspend fun libraries(c: Context, a: Account): List<JSONObject> {
        recheckAddress(c)
        return getArray(c, a, "/api/v1/libraries").map { l ->
            JSONObject().put("Id", l.optString("id")).put("Name", l.optString("name")).put("IsFolder", true).put("Type", "CollectionFolder")
                .put("CollectionType", when (l.text("library_kind") ?: l.optString("media_type")) {
                    "movie" -> "movies"
                    "tv" -> "tvshows"
                    else -> "mixed"
                })
        }
    }

    suspend fun resume(c: Context, a: Account): List<JSONObject> = continuing(c, a, "resume")

    /** Next episodes; for one show when [seriesId] is given. */
    suspend fun nextUp(c: Context, a: Account, seriesId: String?): List<JSONObject> {
        if (seriesId == null) return continuing(c, a, "next_up")
        val d = detail(c, a, seriesId)
        val next = d.optJSONObject("next_up")?.text("episode_id") ?: return emptyList()
        return episodeItems(c, a, d) { it.optString("id") == next }
    }

    private suspend fun continuing(c: Context, a: Account, kind: String): List<JSONObject> {
        images(c, a)
        return getArray(c, a, "/api/v1/users/me/continue").filter { it.optString("kind") == kind }.map { m ->
            val show = m.optString("media_id")
            val episode = m.text("episode_id")
            val o = JSONObject()
            if (episode != null) {
                o.put("Id", "ep:$show:$episode").put("Type", "Episode").put("Name", m.text("episode_title") ?: m.optString("title"))
                    .put("SeriesName", m.optString("title")).put("SeriesId", show)
                m.text("season_id")?.let { o.put("SeasonId", "se:$show:$it") }
                m.number("season_number")?.let { o.put("ParentIndexNumber", it) }
                m.number("episode_number")?.let { o.put("IndexNumber", it) }
            } else {
                o.put("Id", show).put("Type", "Movie").put("Name", m.optString("title"))
            }
            o.put("IsFolder", false)
            m.text("overview")?.let { o.put("Overview", it) }
            m.number("year")?.let { o.put("ProductionYear", it) }
            m.text("content_rating")?.let { o.put("OfficialRating", it) }
            val position = m.optLong("position_ms")
            val length = m.optLong("duration_ms")
            if (length > 0) o.put("RunTimeTicks", length * TICKS_PER_MS)
            val ud = JSONObject().put("Played", false)
            if (position > 0) ud.put("PlaybackPositionTicks", position * TICKS_PER_MS)
            if (position > 0 && length > 0) ud.put("PlayedPercentage", position * 100.0 / length)
            time(m.optString("updated_at"))?.let { ud.put("_lastAt", it) }
            o.put("UserData", ud)
            art(o, m)
        }
    }

    suspend fun latest(c: Context, a: Account, libraryId: String): List<JSONObject> =
        page(c, a, "library_id=${EmbyClient.enc(libraryId)}&sort=added_at&order=desc&page=1&per_page=20").first

    suspend fun browse(c: Context, a: Account, libraryId: String, sort: String, start: Int, limit: Int): Pair<List<JSONObject>, Int> {
        val order = when (sort) {
            "added" -> "added_at&order=desc"
            "year" -> "release_date&order=desc"
            "rating" -> "rating&order=desc"
            else -> "title&order=asc"
        }
        return page(c, a, "library_id=${EmbyClient.enc(libraryId)}&sort=$order&page=${start / limit + 1}&per_page=$limit")
    }

    private suspend fun page(c: Context, a: Account, query: String): Pair<List<JSONObject>, Int> {
        images(c, a)
        val r = getObject(c, a, "/api/v1/media?$query")
        val list = r.optJSONArray("items").objects().map(::summary)
        return list to r.optInt("total", list.size)
    }

    suspend fun search(c: Context, a: Account, query: String, limit: Int): List<JSONObject> {
        images(c, a)
        return getObject(c, a, "/api/v1/search?q=${EmbyClient.enc(query)}&movie_limit=$limit&local_images=true")
            .optJSONArray("movies").objects().take(limit).map(::summary)
    }

    private suspend fun detail(c: Context, a: Account, mediaId: String): JSONObject {
        images(c, a)
        return getObject(c, a, "/api/v1/media/${EmbyClient.enc(mediaId)}?local_images=true")
    }

    suspend fun item(c: Context, a: Account, id: String): JSONObject {
        val (kind, media, part) = parts(id)
        val d = detail(c, a, media)
        return when (kind) {
            "ep" -> episodeItems(c, a, d) { it.optString("id") == part }.firstOrNull() ?: throw TofaException("Tofa couldn't find this episode")
            "se" -> seasonItems(d).firstOrNull { it.optString("Id") == id } ?: throw TofaException("Tofa couldn't find this season")
            else -> title(c, a, d)
        }
    }

    suspend fun seasons(c: Context, a: Account, seriesId: String): List<JSONObject> = seasonItems(detail(c, a, seriesId))

    suspend fun episodes(c: Context, a: Account, seriesId: String, seasonId: String): List<JSONObject> {
        val season = parts(seasonId).third
        return episodeItems(c, a, detail(c, a, seriesId)) { it.optString("season_id") == season }
    }

    suspend fun setPlayed(c: Context, a: Account, id: String, played: Boolean) {
        val body = JSONObject().put("watched", played)
        val (kind, media, part) = parts(id)
        val path = when (kind) {
            "se" -> "/api/v1/seasons/$part/watched"
            else -> {
                val d = detail(c, a, media)
                if (kind != "ep" && d.optString("media_type") == "tv") {
                    "/api/v1/shows/$media/watched"
                } else {
                    val holder = if (kind == "ep") allEpisodes(d).firstOrNull { it.optString("id") == part } else d
                    val file = holder?.let(::files)?.firstOrNull()?.optString("id") ?: throw TofaException("Tofa has no file for this")
                    "/api/v1/media/$file/watched"
                }
            }
        }
        api(c, a.userId, "PUT", path, body)
    }

    // ---------- Tofa → the shape the OmniPlay Media screens use ----------

    /** (kind, title id, episode or season id); kind is empty for a film or show. */
    private fun parts(id: String): Triple<String, String, String> {
        val p = id.split(':')
        return if (p.size == 3) Triple(p[0], p[1], p[2]) else Triple("", id, "")
    }

    private fun summary(m: JSONObject): JSONObject {
        val show = m.optString("media_type") == "tv"
        val o = JSONObject().put("Id", m.optString("id")).put("Name", m.optString("title")).put("Type", if (show) "Series" else "Movie").put("IsFolder", show)
        about(o, m)
        m.number("runtime_minutes")?.let { o.put("RunTimeTicks", it * 60_000L * TICKS_PER_MS) }
        val ud = JSONObject().put("Played", m.optBoolean("watched"))
        m.number("unwatched_episode_count")?.let { ud.put("UnplayedItemCount", it) }
        m.optJSONObject("watch_mark")?.number("progress_percent")?.takeIf { it in 1..99 }?.let { ud.put("PlayedPercentage", it.toDouble()) }
        o.put("UserData", ud)
        return art(o, m)
    }

    private fun about(o: JSONObject, m: JSONObject) {
        m.text("overview")?.let { o.put("Overview", it) }
        m.text("release_date")?.take(4)?.toIntOrNull()?.let { o.put("ProductionYear", it) }
        m.text("content_rating")?.let { o.put("OfficialRating", it) }
        val rating = m.optDouble("imdb_rating", 0.0).takeIf { it > 0 } ?: m.optDouble("rating", 0.0)
        if (rating > 0) o.put("CommunityRating", rating)
        m.optJSONArray("genres")?.let { o.put("Genres", it) }
    }

    private fun art(o: JSONObject, m: JSONObject): JSONObject {
        o.put("_poster", m.text("poster_path").orEmpty())
        o.put("_wide", m.text("backdrop_path").orEmpty())
        o.put("_backdrop", m.text("backdrop_path").orEmpty())
        return o
    }

    private suspend fun title(c: Context, a: Account, d: JSONObject): JSONObject {
        val o = summary(d)
        val people = JSONArray()
        d.optJSONArray("crew").objects().filter { it.optString("job") == "Director" }
            .forEach { people.put(JSONObject().put("Name", it.optString("name")).put("Type", "Director")) }
        d.optJSONArray("cast").objects().forEach { people.put(JSONObject().put("Name", it.optString("name")).put("Role", it.text("role").orEmpty()).put("Type", "Actor")) }
        if (people.length() > 0) o.put("People", people)
        d.text("youtube_trailer_id")?.let {
            o.put("RemoteTrailers", JSONArray().put(JSONObject().put("Name", "Trailer").put("Url", "https://www.youtube.com/watch?v=$it")))
        }
        if (o.optString("Type") == "Series") {
            val seasons = seasonItems(d)
            val shown = allEpisodes(d).filter { files(it).isNotEmpty() }
            val watched = watched(c, a, shown.flatMap(::files))
            val left = shown.count { e -> files(e).none { watched[it.optString("id")]?.optBoolean("completed") == true } }
            return o.put("ChildCount", seasons.size).put("UserData", JSONObject().put("Played", shown.isNotEmpty() && left == 0).put("UnplayedItemCount", left))
        }
        val files = files(d)
        o.put("MediaSources", sources(files))
        files.firstOrNull()?.optLong("duration_ms")?.takeIf { it > 0 }?.let { o.put("RunTimeTicks", it * TICKS_PER_MS) }
        return o.put("UserData", userData(files, watched(c, a, files)))
    }

    private fun allEpisodes(d: JSONObject): List<JSONObject> =
        d.optJSONArray("seasons").objects().flatMap { it.optJSONArray("episodes").objects() }

    /** Seasons with something to play. */
    private fun seasonItems(d: JSONObject): List<JSONObject> {
        val show = d.optString("id")
        return d.optJSONArray("seasons").objects().filter { s -> s.optJSONArray("episodes").objects().any { files(it).isNotEmpty() } }.map { s ->
            val n = s.optInt("season_number")
            JSONObject().put("Id", "se:$show:${s.optString("id")}").put("Type", "Season").put("IsFolder", true)
                .put("Name", s.text("title") ?: if (n == 0) "Specials" else "Season $n").put("IndexNumber", n)
                .put("SeriesId", show).put("SeriesName", d.optString("title"))
                .put("_poster", s.text("poster_path") ?: d.text("poster_path").orEmpty())
                .put("_wide", d.text("backdrop_path").orEmpty()).put("_backdrop", d.text("backdrop_path").orEmpty())
        }
    }

    private suspend fun episodeItems(c: Context, a: Account, d: JSONObject, wanted: (JSONObject) -> Boolean): List<JSONObject> {
        val show = d.optString("id")
        val rows = d.optJSONArray("seasons").objects().flatMap { s ->
            s.optJSONArray("episodes").objects().filter { files(it).isNotEmpty() && wanted(it) }.map { s to it }
        }
        val progress = watched(c, a, rows.flatMap { files(it.second) })
        return rows.map { (s, e) ->
            val files = files(e)
            val n = e.optInt("episode_number")
            val still = e.text("image_path") ?: e.text("still_path")
            val length = files[0].optLong("duration_ms").takeIf { it > 0 } ?: ((e.number("runtime_minutes") ?: 0) * 60_000L)
            JSONObject().put("Id", "ep:$show:${e.optString("id")}").put("Type", "Episode").put("IsFolder", false)
                .put("Name", e.text("title") ?: "Episode $n").put("IndexNumber", n).put("ParentIndexNumber", s.optInt("season_number"))
                .put("SeriesId", show).put("SeriesName", d.optString("title")).put("SeasonId", "se:$show:${s.optString("id")}")
                .put("Overview", e.text("overview").orEmpty()).put("RunTimeTicks", length * TICKS_PER_MS)
                .put("MediaSources", sources(files)).put("UserData", userData(files, progress))
                .put("_poster", s.text("poster_path") ?: d.text("poster_path").orEmpty()).put("_still", still.orEmpty())
                .put("_wide", still ?: d.text("backdrop_path").orEmpty()).put("_backdrop", d.text("backdrop_path").orEmpty())
        }
    }

    /** What can be played of a film or episode, the server's own choice first. */
    private fun files(o: JSONObject): List<JSONObject> {
        val first = o.text("play_media_file_id")
        return o.optJSONArray("files").objects()
            .filter { it.optBoolean("available", true) && (it.number("part_number") ?: 1) <= 1 }
            .sortedBy { if (it.optString("id") == first) 0 else 1 }
    }

    private fun sources(files: List<JSONObject>) = JSONArray().apply {
        files.forEach { f ->
            val audio = f.optJSONArray("audio_tracks").objects().firstOrNull()
            val height = f.number("height") ?: 0
            put(
                JSONObject().put("Id", f.optString("id")).put("Container", f.text("container").orEmpty()).put("Size", f.optLong("file_size"))
                    .put("_res", f.optJSONObject("format")?.text("resolution_label") ?: f.text("resolution") ?: if (height > 0) height.toString() else "")
                    .put("_vcodec", f.text("video_codec").orEmpty()).put("_acodec", f.text("audio_codec").orEmpty())
                    .put("_channels", audio?.number("channels") ?: 0).put("_edition", f.text("edition").orEmpty()),
            )
        }
    }

    /** Watch progress by file id. */
    private suspend fun watched(c: Context, a: Account, files: List<JSONObject>): Map<String, JSONObject> =
        files.map { it.optString("id") }.distinct().chunked(400).flatMap { ids ->
            val r = api(c, a.userId, "POST", "/api/v1/media/progress/batch", JSONObject().put("media_file_ids", JSONArray(ids)))
            (r as? JSONObject)?.optJSONArray("items").objects()
        }.associateBy { it.optString("media_file_id") }

    private fun userData(files: List<JSONObject>, progress: Map<String, JSONObject>): JSONObject {
        val seen = files.mapNotNull { progress[it.optString("id")] }
        val latest = seen.maxByOrNull { time(it.optString("updated_at")) ?: 0L }
        val done = latest?.optBoolean("completed") == true
        val ud = JSONObject().put("Played", done || seen.any { it.optBoolean("completed") })
        val at = latest?.optLong("position_ms") ?: 0L
        val length = files.firstOrNull()?.optLong("duration_ms") ?: 0L
        if (at > 0 && !done) {
            ud.put("PlaybackPositionTicks", at * TICKS_PER_MS)
            if (length > 0) ud.put("PlayedPercentage", at * 100.0 / length)
        }
        return ud
    }

    // ---------- artwork ----------

    /** Gets the token artwork addresses carry, which [image] then uses. */
    private suspend fun images(c: Context, a: Account) {
        if (imageTokenFor == a.userId && System.currentTimeMillis() < imageTokenUntil - 60_000) return
        val r = runCatching { getObject(c, a, "/api/v1/auth/image-token") }.getOrNull() ?: return
        imageToken = r.optString("token")
        imageTokenFor = a.userId
        imageTokenUntil = System.currentTimeMillis() + r.optLong("expires_in") * 1000
    }

    fun image(path: String): String? {
        val base = session?.optString("base") ?: return null
        val url = when {
            // Tofa's public artwork needs no token, and must not be sent one.
            path.startsWith("http") && !path.startsWith("$base/") -> return path
            path.startsWith("http") -> path
            path.startsWith("/cache/") -> base + path
            else -> base + "/cache/" + path.trimStart('/')
        }
        if (imageToken.isEmpty()) return null
        return url + (if (url.contains('?')) "&" else "?") + "st=" + EmbyClient.enc(imageToken) + if (path.contains("images/posters/")) "&w=480" else ""
    }

    // ---------- playback ----------

    /** Stands in for the stream until [open] asks the server for it, just before it plays. */
    fun placeholder(fileId: String) = URL_SCHEME + fileId

    fun isPlaceholder(url: String) = url.startsWith(URL_SCHEME)

    fun reportSpec(a: Account, item: JSONObject, version: JSONObject): JSONObject =
        JSONObject().put("kind", EmbyClient.TOFA).put("user", a.userId).put("item", version.optString("Id"))
            .put("duration", item.optLong("RunTimeTicks") / TICKS_PER_MS)

    /**
     * Starts a stream of [spec]'s file and returns its address. The app plays
     * the original file; the player decodes what the device can't.
     */
    suspend fun open(c: Context, spec: JSONObject): String {
        val file = spec.optString("item")
        val r = api(
            c, spec.optString("user"), "GET",
            "/api/v1/stream/${EmbyClient.enc(file)}/info?dry_run=false&resume_ticks=0" +
                "&direct_play_video_codecs=h264,hevc,av1,vp9,vp8,mpeg4,mpeg2video,vc1" +
                "&direct_play_audio_codecs=aac,mp3,mp2,ac3,eac3,dts,dtshd,truehd,flac,alac,opus,vorbis,pcm" +
                "&direct_play_containers=mkv,mp4,mov,webm,ts,m2ts,avi" +
                "&hdr_supported=true&h264_10bit_supported=true&hevc_10bit_supported=true&dolby_vision_supported=true" +
                "&dolby_vision_profile_5_supported=true&deinterlacing_supported=true&direct_play_audio_selection=true" +
                "&include_text_subtitles=true&client_render_bitmap_subtitles=true&client_render_vobsub_subtitles=true" +
                "&client_render_embedded_vobsub_subtitles=true",
        ) as? JSONObject ?: throw TofaException("Tofa didn't start the stream")
        spec.put("session", r.optString("session_id")).put("st", r.optString("session_token")).put("subs", r.optJSONArray("subtitle_tracks") ?: JSONArray())
        r.optLong("duration_ms").takeIf { it > 0 }?.let { spec.put("duration", it) }
        val url = r.optString("stream_url")
        if (r.optString("play_method") != "DirectPlay" || url.isEmpty()) {
            stop(c, spec)
            throw TofaException("Tofa will only send this one converted, which OmniPlay Media can't play yet")
        }
        return if (url.startsWith("http")) url else base(c) + "/" + url.trimStart('/')
    }

    private suspend fun stream(c: Context, spec: JSONObject, action: String, json: JSONObject? = null) {
        val id = spec.optString("session").ifEmpty { return }
        api(c, spec.optString("user"), "POST", "/api/v1/stream/s/$id/$action?st=${EmbyClient.enc(spec.optString("st"))}", json)
    }

    private suspend fun stop(c: Context, spec: JSONObject) = runCatching { stream(c, spec, "stopped") }

    /** Tells the server where playback is, so resume points and watched marks sync. */
    fun report(context: Context, spec: JSONObject, positionMs: Long, paused: Boolean, stopped: Boolean) {
        val c = context.applicationContext
        // The player may start the same item again: this report belongs to the stream it had.
        val s = JSONObject(spec.toString())
        val length = s.optLong("duration")
        val at = positionMs.coerceAtLeast(0)
        val ended = stopped && length > 0 && at >= length - 1_000
        background.launch {
            runCatching {
                api(c, s.optString("user"), "PUT", "/api/v1/media/${s.optString("item")}/progress", JSONObject().put("position_ms", at).put("ended", ended))
            }.onFailure { Log.w(TAG, "progress not saved: ${it.message}") }
            runCatching {
                stream(c, s, "progress", JSONObject().put("position_ticks", at * TICKS_PER_MS).put("is_paused", paused).put("ended", ended))
            }
            if (stopped) stop(c, s)
        }
    }

    /** Skip markers, chapters and the subtitle files kept beside the video. */
    suspend fun extras(c: Context, spec: JSONObject): PlaybackExtrasApi.Extras {
        val q = api(c, spec.optString("user"), "GET", "/api/v1/media/${spec.optString("item")}/quickview") as? JSONObject ?: JSONObject()
        val length = spec.optLong("duration")
        val segments = q.optJSONArray("segments").objects().mapNotNull { s ->
            val kind = when (s.optString("segment_type").lowercase()) {
                "intro" -> PlaybackExtrasApi.SegmentKind.INTRO
                "recap" -> PlaybackExtrasApi.SegmentKind.RECAP
                "preview" -> PlaybackExtrasApi.SegmentKind.PREVIEW
                "outro", "credits" -> PlaybackExtrasApi.SegmentKind.CREDITS
                "commercial" -> PlaybackExtrasApi.SegmentKind.COMMERCIAL
                else -> return@mapNotNull null
            }
            val start = s.optLong("start_ticks") / TICKS_PER_MS
            var end = s.optLong("end_ticks") / TICKS_PER_MS
            if (kind == PlaybackExtrasApi.SegmentKind.CREDITS && (s.optBoolean("runs_to_end") || (length > 0 && end >= length - 2_000))) end = Long.MAX_VALUE
            if (end > start) PlaybackExtrasApi.Segment(kind, start, end) else null
        }
        val chapters = q.optJSONArray("chapters").objects().mapIndexed { i, ch ->
            PlaybackExtrasApi.Chapter(ch.text("title") ?: "Chapter ${i + 1}", ch.optLong("start_ticks") / TICKS_PER_MS)
        }
        val id = spec.optString("session")
        val subs = spec.optJSONArray("subs").objects().filter { id.isNotEmpty() && it.optBoolean("external") && it.optString("render", "text") == "text" }.map { s ->
            val index = s.optInt("index")
            PlaybackExtrasApi.ExternalSub(
                "${base(c)}/api/v1/stream/s/$id/subtitles/$index/full.vtt?st=${EmbyClient.enc(spec.optString("st"))}", "text/vtt",
                s.text("language"), s.text("title") ?: s.text("language")?.uppercase() ?: "External", key = "tofa:$index",
            )
        }
        return PlaybackExtrasApi.Extras(segments.sortedBy { it.startMs }, chapters, subs)
    }

    // ---------- JSON ----------

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }

    /** A string that is there: not absent, null or blank. */
    private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun JSONObject.number(key: String): Int? = if (isNull(key)) null else optInt(key)

    private fun time(iso: String): Long? = runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()
}
