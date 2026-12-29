package org.siloserver.silo.tv.ui.components

import android.app.Application
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.section.LibraryCollection
import kotlin.test.assertEquals

/** A remote's OK press on a cinema film: opens its menu, and the very next press picks a row. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvCinemaCardMenuTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun onePressOpensTheMenuAndTheNextAddsToTheWatchlist() {
        val card = FocusRequester()
        val saved = mutableListOf<Boolean>()
        var opened = 0
        composeRule.setContent {
            TvCollectionCard(
                collection = LibraryCollection(id = "4", name = "Film"),
                onClick = { opened++ },
                focusRequester = card,
                menu = TvMediaCardActions(onPlay = { opened++ }, playLabel = "Watch trailer", onToggleWatchlist = { saved += it }),
            )
        }
        composeRule.runOnIdle { card.requestFocus() }
        composeRule.onNode(isFocused()).performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.onNodeWithText("Watch trailer").assertExists()
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
        assertEquals(0, opened)

        val inMenu = { composeRule.onNode(isFocused() and (hasText("Watch trailer") or hasText("Add to Watchlist"))) }
        inMenu().performKeyInput { pressKey(Key.DirectionDown) }
        inMenu().performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.runOnIdle { assertEquals(listOf(true), saved) }
        composeRule.onNodeWithText("Watch trailer").assertDoesNotExist()
        assertEquals(0, opened)
    }
}
