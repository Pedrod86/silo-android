package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.siloserver.silo.catalog.filter.*
import org.siloserver.silo.network.*
import kotlin.test.*

class HomeRowV2Test {
    private val owner = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = owner
    }

    // The PUT replaces the profile's whole Home, so a dropped member loses a saved row.
    @Test fun addsTheRowLastAndReturnsSavedRowsUnchanged() = runTest {
        var put: JsonObject? = null
        val client = HttpClient(MockEngine { request ->
            assertEquals("home", request.url.parameters["scope"])
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when {
                request.method == HttpMethod.Put -> {
                    put = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    respond("", HttpStatusCode.NoContent)
                }
                request.url.encodedPath.endsWith("/settings") -> respond("""{"items":[{"id":"a","position":0},{"id":"b","position":7}]}""", HttpStatusCode.OK, json)
                else -> respond("""{"items":[{"id":"o","section_id":"a","position":null,"hidden":true,"user_config":{},"title":"Kept","created_at":"2026-01-02T03:04:05.000Z","updated_at":null}]}""", HttpStatusCode.OK, json)
            }
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val filters = CatalogFilterState().toggle(CatalogFacet.Genre, "Science Fiction").toggle(CatalogFacet.Decade, "1990")
                .toggle(CatalogFacet.WatchStatus, "unwatched")
            val row = HomeRowQuery(3, "movie", CatalogFilterQueryBuilder.buildGroups(filters), true, "title", "asc")
            assertEquals("Science Fiction 1990s", row.suggestedTitle)
            assertIs<ApiResult.Success<Unit>>(HomeSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted).saveRow(" Sci-Fi Night ", row, owner))
            assertEquals<JsonElement?>(
                SiloJson.parseToJsonElement(
                    """{"overrides":[{"id":"o","section_id":"a","position":null,"hidden":true,"user_config":{},"title":"Kept"},
                    {"is_user_added":true,"user_section_type":"custom_filter","user_title":"Sci-Fi Night","user_config":{"library_ids":[3],"media_scope":"movie","match":"all",
                    "groups":[{"match":"any","rules":[{"field":"genre","op":"contains","value":"Science Fiction"}]},
                    {"match":"any","rules":[{"field":"year","op":"between","value":[1990,1999]}]},
                    {"match":"all","rules":[{"field":"watched","op":"is","value":false}]}],
                    "sort":{"field":"title","order":"asc"}},"item_limit":20,"position":8}]}""",
                ),
                put,
            )
        } finally { client.close() }
    }
}
