package org.siloserver.silo.viewmodel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.siloserver.silo.model.section.ResolvedSection

/**
 * OmniPlay Media "Not interested": the movies and series the active profile never
 * wants suggested. Home and For You leave them out of every row, together with
 * a hidden series' episodes. The apps load and save the list.
 */
object HiddenTitles {
    private val mutableIds = MutableStateFlow<Set<String>>(emptySet())
    val ids: StateFlow<Set<String>> = mutableIds.asStateFlow()

    fun set(ids: Set<String>) {
        mutableIds.value = ids
    }
}

/** These rows without [hidden] titles; a row left with nothing goes too. */
internal fun List<ResolvedSection>.withoutHidden(hidden: Set<String>): List<ResolvedSection> {
    if (hidden.isEmpty()) return this
    return mapNotNull { section ->
        val kept = section.items.filterNot { it.contentId in hidden || it.seriesId in hidden }
        when {
            kept.size == section.items.size -> section
            else -> section.copy(items = kept).takeIf { it.hasCards }
        }
    }
}
