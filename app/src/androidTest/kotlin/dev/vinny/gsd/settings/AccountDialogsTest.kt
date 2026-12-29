package dev.vinny.gsd.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.vinny.gsd.theme.GsdTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals

/** The approved sign-out wording and what each button does (spec §8.17.3, §8.21). iOS pins the same text. */
@RunWith(AndroidJUnit4::class)
class AccountDialogsTest {
    @get:Rule
    val rule = createComposeRule()

    private val calls = mutableListOf<String>()
    private val edits =
        "Edits stay on this device and upload the next time you sign in. Tasks you deleted may come back."
    private val everySession =
        "This ends every session for this account, on this device and every other one, including AI assistants " +
            "set up with a token from it. Each one will need to sign in again."

    private fun show(content: @Composable () -> Unit) = rule.setContent { GsdTheme { content() } }

    private fun showSignOut(unsynced: Int) = show {
        SignOutDialog(
            unsynced,
            onSyncNow = { calls += "sync" },
            onSignOut = { calls += "sign out" },
            onDismiss = { calls += "dismiss" },
        )
    }

    private fun showEverywhere(unsynced: Int) = show {
        SignOutEverywhereDialog(
            unsynced, onConfirm = { calls += "everywhere" }, onDismiss = { calls += "dismiss" },
        )
    }

    private fun showSwitch(unsynced: Int) = show {
        AccountSwitchDialog(
            unsynced,
            onKeep = { calls += "keep" },
            onStartFresh = { calls += "fresh" },
            onCancel = { calls += "cancel" },
        )
    }

    @Test
    fun signingOutWithUnsyncedChangesSaysWhatHappensToThem() {
        showSignOut(unsynced = 3)
        rule.onNodeWithText("3 changes haven't synced").assertIsDisplayed()
        rule.onNodeWithText(edits).assertIsDisplayed()
    }

    @Test
    fun oneUnsyncedChangeReadsAsOne() {
        showSignOut(unsynced = 1)
        rule.onNodeWithText("1 change hasn't synced").assertIsDisplayed()
    }

    @Test
    fun eachSignOutButtonDoesWhatItSays() {
        showSignOut(unsynced = 3)
        rule.onNodeWithText("Sync now").performClick()
        rule.onNodeWithText("Sign out anyway").performClick()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("sync", "sign out", "dismiss"), calls)
    }

    @Test
    fun signingOutEverywhereWarnsAboutEverySession() {
        showEverywhere(unsynced = 0)
        rule.onNodeWithText("Sign out everywhere?").assertIsDisplayed()
        rule.onNodeWithText(everySession).assertIsDisplayed()
        rule.onNodeWithText(edits, substring = true).assertDoesNotExist()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Sign out everywhere").performClick()
        assertEquals(listOf("dismiss", "everywhere"), calls)
    }

    @Test
    fun signingOutEverywhereAlsoMentionsUnsyncedChanges() {
        showEverywhere(unsynced = 2)
        rule.onNodeWithText(everySession).assertIsDisplayed()
        rule.onNodeWithText("2 changes haven't synced. $edits").assertIsDisplayed()
    }

    @Test
    fun startingFreshSaysHowManyChangesItErases() {
        showSwitch(unsynced = 3)
        rule.onNodeWithText("3 changes on this device haven't synced. Starting fresh erases them.").assertIsDisplayed()
        rule.onNodeWithText("Keep my tasks").performClick()
        rule.onNodeWithText("Start fresh (erase tasks on this device)").performClick()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("keep", "fresh", "cancel"), calls)
    }

    @Test
    fun anAccountSwitchWithEverythingSyncedShowsNoCount() {
        showSwitch(unsynced = 0)
        rule.onNodeWithText("Different account").assertIsDisplayed()
        rule.onNodeWithText("synced", substring = true).assertDoesNotExist()
    }
}
