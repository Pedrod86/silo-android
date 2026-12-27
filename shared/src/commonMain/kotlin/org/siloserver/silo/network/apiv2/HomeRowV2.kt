package org.siloserver.silo.network.apiv2

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.siloserver.silo.model.catalog.CatalogQueryGroup
import org.siloserver.silo.model.catalog.CatalogQueryRule

/** A filtered library view, as the "Save to Home" action turns it into a Home row. */
data class HomeRowQuery(
    val libraryId: Int,
    /** `movie`, `series`, `audiobook`, …; null leaves the library's own mix. */
    val mediaType: String?,
    val groups: List<CatalogQueryGroup>,
    val matchAll: Boolean,
    val sort: String,
    val order: String,
) {
    /** A starting name from the picked genres and decades ("Science Fiction 1990s"), or empty. */
    val suggestedTitle: String
        get() = groups.flatMap { it.rules }.mapNotNull { rule ->
            when {
                rule.field == "genre" -> rule.value.content
                rule.field == "year" && rule.values.isNotEmpty() -> "${rule.values.first()}s"
                else -> null
            }
        }.take(3).joinToString(" ")

    internal fun toSectionConfig(): JsonObject = buildJsonObject {
        put("library_ids", JsonArray(listOf(JsonPrimitive(libraryId))))
        mediaType?.let { put("media_scope", it) }
        put("match", if (matchAll) "all" else "any")
        put("groups", buildJsonArray {
            groups.forEach { group ->
                add(buildJsonObject {
                    put("match", group.match)
                    put("rules", buildJsonArray { group.rules.forEach { add(it.toSectionRule()) } })
                })
            }
        })
        put("sort", buildJsonObject {
            put("field", sort)
            put("order", order)
        })
    }
}

private fun CatalogQueryRule.toSectionRule(): JsonObject = buildJsonObject {
    put("field", field)
    put("op", op)
    // A range is an array in a stored definition, and its years are numbers.
    put("value", if (values.isEmpty()) value else JsonArray(values.map { v -> v.toIntOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(v) }))
}

/** What `PUT /api/v2/profile/sections` accepts back from its GET; the timestamps are read-only. */
private val READ_ONLY_OVERRIDE_MEMBERS = setOf("created_at", "updated_at")

/** Rows the server fills a Home row with. */
private const val HOME_ROW_ITEM_LIMIT = 20

/**
 * The profile's whole Home override set with [row] added last. The PUT replaces
 * the set, so every saved override goes back as it was read.
 */
internal fun homeOverridesWithRow(
    settings: JsonObject,
    overrides: JsonObject,
    title: String,
    row: HomeRowQuery,
): JsonObject {
    val shown = requireNotNull(settings["items"] as? JsonArray) { "Missing Home rows." }
    val saved = requireNotNull(overrides["items"] as? JsonArray) { "Missing Home row settings." }
    val last = shown.maxOfOrNull { (it.jsonObject["position"] as? JsonPrimitive)?.intOrNull ?: 0 } ?: -1
    return buildJsonObject {
        put("overrides", buildJsonArray {
            saved.forEach { element: JsonElement -> add(JsonObject(element.jsonObject - READ_ONLY_OVERRIDE_MEMBERS)) }
            add(buildJsonObject {
                put("is_user_added", true)
                put("user_section_type", "custom_filter")
                put("user_title", title.trim())
                put("user_config", row.toSectionConfig())
                put("item_limit", HOME_ROW_ITEM_LIMIT)
                put("position", last + 1)
            })
        })
    }
}
