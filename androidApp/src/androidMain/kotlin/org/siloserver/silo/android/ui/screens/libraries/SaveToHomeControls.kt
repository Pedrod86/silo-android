package org.siloserver.silo.android.ui.screens.libraries

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.catalog.filter.CatalogFilterQueryBuilder
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.plus.SaveToHome
import org.siloserver.silo.network.apiv2.HomeRowQuery

/** The Browse page's filters and sort as a Home row; null before a library is chosen. */
internal fun LibrariesUiState.homeRowQuery(): HomeRowQuery? {
    val library = libraries.firstOrNull { it.id == selectedLibraryId } ?: return null
    return HomeRowQuery(
        libraryId = library.id,
        mediaType = mediaScope ?: SaveToHome.mediaTypeFor(library.type),
        groups = CatalogFilterQueryBuilder.buildGroups(filterState),
        matchAll = filterState.matchAll,
        sort = browseSort.wireValue,
        order = browseOrder,
    )
}

/** Leads the active-filter chips, brighter than they are: it acts, they only describe. */
@Composable
internal fun SaveToHomeChip(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.Home,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = SaveToHome.LABEL,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

@Composable
internal fun SaveToHomeDialog(saveToHome: SaveToHome) {
    val row = saveToHome.row ?: return
    var title by remember(row) { mutableStateOf(row.suggestedTitle) }
    val canSave = title.isNotBlank() && !saveToHome.busy
    AlertDialog(
        onDismissRequest = saveToHome::cancel,
        title = { Text(SaveToHome.LABEL) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(SaveToHome.HINT)
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(200) },
                    label = { Text(SaveToHome.NAME_LABEL) },
                    singleLine = true,
                    enabled = !saveToHome.busy,
                    isError = saveToHome.error != null,
                    supportingText = saveToHome.error?.let { message -> { Text(message) } },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (canSave) saveToHome.save(title) }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { saveToHome.save(title) }, enabled = canSave) {
                Text(stringResource(CommonR.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = saveToHome::cancel, enabled = !saveToHome.busy) {
                Text(stringResource(CommonR.string.common_cancel))
            }
        },
    )
}
