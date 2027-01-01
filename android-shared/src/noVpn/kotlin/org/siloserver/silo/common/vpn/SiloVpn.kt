package org.siloserver.silo.common.vpn

import android.content.Context
import org.json.JSONObject

/**
 * Stands in for the VPN in the Google Play build, which has none: Play allows
 * VpnService only in apps whose main purpose is a VPN. The real one is in
 * src/vpn; android-shared/build.gradle.kts picks between them.
 */
@Suppress("UNUSED_PARAMETER")
object SiloVpn {
    val available: Boolean get() = false

    enum class Phase { OFF, CONNECTING, CONNECTED, DISCONNECTING }

    val changes = androidx.compose.runtime.mutableIntStateOf(0)
    val phase: Phase get() = Phase.OFF

    fun statusLine(context: Context): String = ""
    fun export(context: Context): JSONObject? = null
    fun summary(vpn: JSONObject?): String? = null
    fun importFrom(context: Context, vpn: JSONObject?) = Unit
}

@Suppress("UNUSED_PARAMETER")
object VpnActivity {
    fun start(context: Context) = Unit
}
