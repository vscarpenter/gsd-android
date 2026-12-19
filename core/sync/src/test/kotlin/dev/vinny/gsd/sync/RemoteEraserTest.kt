package dev.vinny.gsd.sync

import dev.vinny.gsd.model.Task
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Erase everywhere wipes this device once the remote erase returns. PocketBase reads a refused token
 * as a guest, and a guest's listing is 200 with zero items, so an empty listing proves nothing until
 * the server has confirmed whose token it is (iOS docs/2026-12-19-guest-listing.md).
 */
class RemoteEraserTest {
    private val t0 = Instant.parse("2026-07-19T12:00:00.000Z")

    private fun record(id: String) = WireMapper.push(
        Task(id = id, title = id, urgent = false, important = false, createdAt = t0, updatedAt = t0),
        "device", "user-1", defaultReminder = 15,
    )

    private fun eraser(remote: FakeRemote) = RemoteEraser(remote, throttleMs = 0)

    @Test
    fun `a refused token's empty listing is not an erased account`() = runTest {
        val remote = FakeRemote().apply { rejectIdentity = true } // a guest: nothing listed, auth-refresh refused

        assertFailsWith<PocketBaseApi.Unauthorized> { eraser(remote).erase("user-1") }
    }

    @Test
    fun `nothing is deleted until the token is confirmed`() = runTest {
        val remote = FakeRemote().apply { records["r1"] = record("task-1"); otherAccount = true }

        assertFailsWith<IdentityMismatch> { eraser(remote).erase("user-1") }
        assertTrue("delete" !in remote.calls)
        assertEquals(setOf("r1"), remote.records.keys)
    }

    @Test
    fun `a confirmed account has every record deleted`() = runTest {
        val remote = FakeRemote().apply { records["r1"] = record("task-1"); records["r2"] = record("task-2") }

        assertEquals(2, eraser(remote).erase("user-1"))
        assertTrue(remote.records.isEmpty())
        assertEquals(listOf("list", "confirmIdentity", "delete", "delete"), remote.calls)
    }

    @Test
    fun `an account that really is empty erases cleanly`() = runTest {
        assertEquals(0, eraser(FakeRemote()).erase("user-1"))
    }
}
