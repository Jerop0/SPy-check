package app.spycheck

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opens every main screen and keeps a picture of it. */
@RunWith(AndroidJUnit4::class)
class ScreensTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun tab(name: String) = rule.onAllNodes(hasText(name) and hasClickAction()).onFirst().performClick()

    @Test
    fun everyTabOpens() {
        rule.waitUntil(60_000) { shown("Check again") }
        screenshot("1-check")
        tab("Apps")
        rule.waitUntil(10_000) { shown("Search apps") }
        rule.onNodeWithText("All apps").performClick()
        rule.waitForIdle()
        screenshot("2-apps")
        rule.onNodeWithText("Search apps").performTextInput("com.android.settings")
        Espresso.closeSoftKeyboard()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Settings") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        tab("Settings")
        rule.waitUntil(10_000) { shown("What it may use") }
        screenshot("3-app")
        tab("Network")
        rule.waitUntil(10_000) { shown("The monitor is off") }
        screenshot("4-network")
        tab("Records")
        rule.waitUntil(10_000) { shown("Camera and microphone") }
        screenshot("5-records")
        tab("Account")
        rule.waitUntil(10_000) { shown("Optional. An account") || shown("not connected to a server") }
        screenshot("6-account")
    }
}
