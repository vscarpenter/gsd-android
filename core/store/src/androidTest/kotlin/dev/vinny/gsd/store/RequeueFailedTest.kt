package dev.vinny.gsd.store

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals

/**
 * A revived row starts over (spec §9.5). With its spent retries kept, the run that revived it skipped it behind
 * the five-minute backoff, and one more failure failed it again.
 */
@RunWith(AndroidJUnit4::class)
class RequeueFailedTest {
    private lateinit var db: GsdDatabase

    @Before
    fun setUp() {
        db = GsdDatabase.buildInMemory(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() = db.close()

    private fun row(taskId: String, status: String, retryCount: Int) = SyncQueueEntity(
        taskId = taskId, operation = SyncOp.UPDATE, timestamp = 1_790_000_000_000, retryCount = retryCount,
        payloadJson = null, status = status, lastError = "HTTP 500", lastAttemptAt = 1_790_000_060_000,
        failedAt = if (status == SyncQueueEntity.STATUS_FAILED) 1_790_000_060_000 else null,
    )

    @Test
    fun aRevivedRowStartsOver() = runTest {
        db.syncQueueDao().insert(row("failed", SyncQueueEntity.STATUS_FAILED, retryCount = 5))

        db.syncQueueDao().requeueFailed()

        val revived = db.syncQueueDao().pending().single()
        assertEquals(0, revived.retryCount)
        assertEquals(null, revived.lastAttemptAt)
        assertEquals(null, revived.failedAt)
        assertEquals("HTTP 500", revived.lastError)
    }

    @Test
    fun aRowStillRetryingKeepsItsCountAndBackoff() = runTest {
        db.syncQueueDao().insert(row("retrying", SyncQueueEntity.STATUS_PENDING, retryCount = 2))

        db.syncQueueDao().requeueFailed()

        val untouched = db.syncQueueDao().pending().single()
        assertEquals(2, untouched.retryCount)
        assertEquals(1_790_000_060_000, untouched.lastAttemptAt)
    }
}
