package org.siloserver.silo.common.watchparty

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.siloserver.silo.model.feature.WatchPartyExposure

/** OmniPlay Media has no Watch Party: no menu entry, title action, invitation or setting. */
object WatchPartyRemoved : WatchPartyExposure {
    override val enabled: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
}
