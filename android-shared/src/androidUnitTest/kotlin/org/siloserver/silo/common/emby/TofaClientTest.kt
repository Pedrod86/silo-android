package org.siloserver.silo.common.emby

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Tofa sign-in rules that would sign a viewer out, or leak their sign-in, if broken. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class TofaClientTest {
    private class Seen(val method: String, val path: String, val auth: String?, val profile: String?, val body: String)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val seen = Collections.synchronizedList(mutableListOf<Seen>())
    private val strangers = Collections.synchronizedList(mutableListOf<String?>())
    private lateinit var tofa: HttpServer
    private lateinit var stranger: HttpServer
    @Volatile private var access = "a1"
    @Volatile private var refresh = "r1"

    private fun serve(answer: (HttpExchange, String) -> Pair<Int, String>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { x ->
                val body = x.requestBody.bufferedReader().readText()
                val (code, text) = answer(x, body)
                x.sendResponseHeaders(code, text.length.toLong())
                x.responseBody.use { it.write(text.toByteArray()) }
            }
            start()
        }

    private val HttpServer.url get() = "http://127.0.0.1:${address.port}"

    @BeforeTest
    fun start() {
        stranger = serve { x, _ ->
            strangers += x.requestHeaders.getFirst("Authorization")
            200 to """{"server_id":"someone-else"}"""
        }
        tofa = serve { x, body ->
            val path = x.requestURI.toString()
            val auth = x.requestHeaders.getFirst("Authorization")
            seen += Seen(x.requestMethod, path, auth, x.requestHeaders.getFirst("X-Profile-Id"), body)
            when {
                path == "/servers/s1/connection-info" -> 200 to """{"candidates":[]}"""
                path == "/servers/s1/server-session" -> 200 to """{"access_token":"$access","refresh_token":"$refresh","expires_in":2592000}"""
                path == "/servers/s1/device-token/refresh" -> synchronized(this) {
                    if (JSONObject(body).optString("refresh_token") != refresh) {
                        401 to """{"error":"invalid_refresh_token","message":"no"}"""
                    } else {
                        access = "a2"
                        refresh = "r2"
                        200 to """{"access_token":"a2","refresh_token":"r2","expires_in":2592000}"""
                    }
                }
                path.endsWith("/api/v1/auth/status") -> 200 to """{"server_id":"s1"}"""
                auth != "Bearer $access" -> 401 to """{"error":"unauthorized","message":"Invalid or expired token"}"""
                path.endsWith("/profiles") -> 200 to """[{"id":"p1","name":"Alex","is_locked":false},{"id":"p2","name":"Sam","is_locked":true}]"""
                path.endsWith("/libraries") -> 200 to """[{"id":"L1","name":"Films","media_type":"movie","library_kind":"movie"}]"""
                path.endsWith("/image-token") -> 200 to """{"token":"img","expires_in":3600}"""
                path.contains("/api/v1/media/show1?") -> 200 to SHOW
                path.endsWith("/progress/batch") -> 200 to """{"items":[{"media_file_id":"f2","position_ms":30000,"completed":false,"updated_at":"2026-12-28T10:00:00.123Z"}]}"""
                path.contains("/stream/f2/info") -> 200 to
                    """{"play_method":"DirectPlay","stream_url":"/api/v1/stream/f2/direct?st=x","session_id":"S","session_token":"x","duration_ms":60000,"subtitle_tracks":[]}"""
                else -> 404 to """{"error":"not_found","message":"$path"}"""
            }
        }
        TofaClient.cloud = tofa.url
    }

    @AfterTest
    fun stop() {
        TofaClient.clear(context)
        tofa.stop(0)
        stranger.stop(0)
    }

    private fun signIn(profile: Int = 0): EmbyClient.Account = runBlocking {
        val raw = JSONObject().put("connect_url", tofa.url).put("connection", JSONObject().put("local_ip", "127.0.0.1").put("port", stranger.address.port))
        val people = TofaClient.connect(context, TofaClient.Server("Living Room", "s1", raw), "account")
        TofaClient.accountFor(context, people[profile])
    }

    @Test
    fun neverSendsTheSignInToAnotherDeviceAtTheHomeAddress() {
        val account = signIn()
        assertEquals(tofa.url, account.api)
        assertEquals(listOf<String?>(null), strangers.toList())
    }

    @Test
    fun renewsOnceWhenSeveralCallsAreRefusedTogether() = runBlocking {
        val account = signIn()
        access = "expired-everything"
        List(4) { async { MediaApi.libraries(context, account) } }.awaitAll().forEach { assertEquals("movies", it.single().optString("CollectionType")) }
        assertEquals(1, seen.count { it.path.endsWith("/device-token/refresh") })
        // The replaced refresh token is what the next renewal sends.
        access = "expired-again"
        MediaApi.libraries(context, account)
        assertEquals("r2", JSONObject(seen.last { it.path.endsWith("/device-token/refresh") }.body).optString("refresh_token"))
    }

    @Test
    fun saysSignedOutOnlyWhenTofaRefusesToRenew() = runBlocking {
        val account = signIn()
        access = "gone"
        refresh = "gone"
        val e = assertFailsWith<java.io.IOException> { MediaApi.libraries(context, account) }
        assertEquals("HTTP 401", e.message)
    }

    @Test
    fun lockedProfileNeedsItsPinRatherThanANewSignIn() = runBlocking {
        val sam = signIn(profile = 1)
        assertTrue(TofaClient.needsPin(context, sam.userId))
        access = "gone"
        val e = assertFailsWith<TofaClient.TofaException> { MediaApi.libraries(context, sam) }
        assertTrue(e.message!!.contains("PIN"))
        assertFalse(seen.any { it.path.endsWith("/device-token/refresh") })
    }

    @Test
    fun episodesCarryTheirPlaceAndPlayTheOriginalFile() = runBlocking {
        val account = signIn()
        val season = MediaApi.seasons(context, account, "show1").single()
        val episodes = MediaApi.episodes(context, account, "show1", season.optString("Id"))
        assertEquals(listOf("Part 1", "Part 2"), episodes.map { it.optString("Name") })
        val second = MediaApi.item(context, account, episodes[1].optString("Id"))
        assertEquals(30_000L * 10_000, second.getJSONObject("UserData").optLong("PlaybackPositionTicks"))
        assertEquals("${tofa.url}/cache/images/posters/show1.jpg?st=img&w=480", MediaApi.image(account, second, MediaApi.Img.POSTER))

        val version = MediaApi.versions(second).single()
        assertTrue(TofaClient.isPlaceholder(MediaApi.streamUrl(context, account, second, version)))
        val spec = MediaApi.reportSpec(account, second, version)
        assertEquals("${tofa.url}/api/v1/stream/f2/direct?st=x", TofaClient.open(context, spec))
        assertEquals("p1", seen.last().profile)
    }

    private companion object {
        fun episode(n: Int, files: String) =
            """{"id":"e$n","season_id":"s1","episode_number":$n,"title":"Part $n","files":[$files]}"""
        fun file(id: String) = """{"id":"$id","container":"mkv","available":true,"duration_ms":60000,"part_number":null,"height":1080}"""
        val SHOW = """{"id":"show1","media_type":"tv","title":"Harbour Lights","poster_path":"images/posters/show1.jpg","seasons":[
            {"id":"s1","season_number":1,"title":null,"poster_path":null,"episodes":[${episode(1, file("f1"))},${episode(2, file("f2"))},${episode(3, "")}]}]}"""
    }
}
