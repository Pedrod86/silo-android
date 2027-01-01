package org.siloserver.silo.common.plus

import android.app.AlertDialog
import android.content.Context

/** "About OmniPlay Media": who made it, and thanks to the people who made Silo. */
object SiloPlusAbout {
    /** Google Play requires the privacy policy inside the app as well as in the listing. */
    const val PRIVACY_POLICY_URL = "https://github.com/Pedrod86/silo-android/blob/main/PRIVACY.md"

    fun show(context: Context) {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("About OmniPlay Media $version")
            .setMessage(
                "A huge thank you to the Silo development team for their work on this project.\n\n" +
                    "I personally wanted a few extra bits included, so I decided to make OmniPlay Media. " +
                    "It's Silo, with a few extras included (Live TV, folders and more).\n\n" +
                    "OmniPlay Media is made by Pedrod86.\n\n" +
                    "Silo is free software under the GNU AGPL-3.0, and so is OmniPlay Media. Source code:\n" +
                    "github.com/Pedrod86/silo-android (silo-plus branch)\n" +
                    "Silo: github.com/Silo-Server\n\n" +
                    "Privacy policy:\n${PRIVACY_POLICY_URL.removePrefix("https://")}",
            )
            .setPositiveButton("Close", null)
            .show()
    }
}
