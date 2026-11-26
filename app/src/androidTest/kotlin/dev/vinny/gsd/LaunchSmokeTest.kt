package dev.vinny.gsd

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test

class LaunchSmokeTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    @Test
    fun bottomNavShowsFourDestinationsAndSwitches() {
        // First launch on a fresh install shows onboarding (spec §8.19) — skip through it
        if (rule.onAllNodesWithText("Skip").fetchSemanticsNodes().isNotEmpty()) {
            rule.onNodeWithText("Skip").performClick()
            rule.waitForIdle()
        }
        rule.onAllNodesWithText("Matrix").onFirst().assertIsDisplayed()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Today").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Today").assertIsDisplayed()
        rule.onNodeWithText("Browse").assertIsDisplayed()
        rule.onNodeWithText("Dashboard").assertIsDisplayed()
        rule.onNodeWithText("Settings").assertIsDisplayed()
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithText("Appearance", ignoreCase = true).assertIsDisplayed()
    }
}
