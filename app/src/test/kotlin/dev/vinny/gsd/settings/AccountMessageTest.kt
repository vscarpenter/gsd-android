package dev.vinny.gsd.settings

import dev.vinny.gsd.R
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The line under the account rows, which outlives the sign-out it reports on. */
class AccountMessageTest {
    @Test
    fun `a failed sign out everywhere is reported only while signed in`() {
        val failed = R.string.sign_out_everywhere_failed
        assertEquals(failed, accountMessageToShow(failed, signedIn = true))
        assertNull(accountMessageToShow(failed, signedIn = false))
    }

    @Test
    fun `an outcome that signed the user out stays visible after it`() {
        for (outcome in listOf(R.string.sign_out_everywhere_this_device_only, R.string.account_delete_local_incomplete)) {
            assertEquals(outcome, accountMessageToShow(outcome, signedIn = false))
        }
    }
}
