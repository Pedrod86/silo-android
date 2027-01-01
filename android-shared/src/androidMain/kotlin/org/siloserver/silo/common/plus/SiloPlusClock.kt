package org.siloserver.silo.common.plus

import android.text.format.DateFormat
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import kotlinx.coroutines.delay
import java.util.Date

/**
 * OmniPlay Media: the time of day, while Settings › Clock is on. It follows the
 * device's 12 or 24 hour setting and draws nothing while the setting is off.
 */
@Composable
fun SiloPlusClock(fontSize: TextUnit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    if (!SiloPlusThemes.showClock) return
    val time by produceState(DateFormat.getTimeFormat(context).format(Date()), context) {
        while (true) {
            // Changes with the minute, not up to a minute late.
            delay(60_000 - System.currentTimeMillis() % 60_000 + 50)
            value = DateFormat.getTimeFormat(context).format(Date())
        }
    }
    BasicText(
        text = time,
        modifier = modifier,
        maxLines = 1,
        style = TextStyle(
            color = Color.White.copy(alpha = 0.92f),
            fontSize = fontSize,
            fontWeight = FontWeight.SemiBold,
            fontFamily = SiloPlusThemes.family(FontFamily.Default),
            shadow = Shadow(Color.Black.copy(alpha = 0.9f), Offset(0f, 2f), 8f),
        ),
    )
}
