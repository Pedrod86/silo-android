package org.siloserver.silo.tv.ui.screens.library

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.plus.SaveToHome
import org.siloserver.silo.network.apiv2.HomeRowQuery
import org.siloserver.silo.tv.ui.components.TvTextInputDialog

/** The Browse grid's filters and sort as a Home row. */
internal fun TvLibraryDetailViewModel.UiState.homeRowQuery(libraryId: Int): HomeRowQuery = HomeRowQuery(
    libraryId = libraryId,
    mediaType = mediaScope ?: SaveToHome.mediaTypeFor(libraryType),
    groups = browseFilter.facetSelection.toQueryGroups(),
    matchAll = browseFilter.facetSelection.matchAll,
    sort = browseFilter.sort,
    order = browseFilter.order,
)

@Composable
internal fun TvSaveToHomeDialog(saveToHome: SaveToHome) {
    val row = saveToHome.row ?: return
    TvTextInputDialog(
        title = SaveToHome.LABEL,
        label = SaveToHome.NAME_LABEL,
        confirmLabel = stringResource(CommonR.string.common_save),
        onConfirm = saveToHome::save,
        onDismiss = saveToHome::cancel,
        initialValue = row.suggestedTitle,
        isBusy = saveToHome.busy,
        errorMessage = saveToHome.error,
    )
}
