package org.siloserver.silo.viewmodel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import org.siloserver.silo.model.section.ResolvedSection

class HiddenTitlesTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    private fun row(id: String, vararg items: String) = json.decodeFromString<ResolvedSection>(
        """{"id":"$id","type":"recently_added","section_type":"recently_added","title":"$id","items":[${items.joinToString(",")}]}""",
    )

    private fun item(id: String, type: String = "movie", series: String? = null) =
        """{"content_id":"$id","type":"$type","title":"$id"${series?.let { ""","series_id":"$it"""" }.orEmpty()}}"""

    @Test
    fun hidesTheTitleItsEpisodesAndRowsLeftEmpty() {
        val rows = listOf(
            row("a", item("emily", "series"), item("film")),
            row("b", item("ep1", "episode", "emily")),
            row("c", item("film")),
        )
        val shown = rows.withoutHidden(setOf("emily"))
        assertEquals(listOf("a", "c"), shown.map { it.id })
        assertEquals(listOf("film"), shown.first().items.map { it.contentId })
        assertEquals(rows, rows.withoutHidden(emptySet()))
    }
}
