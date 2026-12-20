package dev.vinny.gsd.sync

import kotlinx.coroutines.delay

/**
 * Deletes every record of one account from a fresh listing (spec §9.8). The caller wipes this device
 * only after [erase] returns, so anything short of a confirmed, complete erase throws.
 */
class RemoteEraser(private val remote: SyncRemote, private val throttleMs: Long = 100) {
    private companion object { const val EPOCH = "1970-01-01 00:00:00.000Z" }

    /** Returns how many records it deleted. */
    suspend fun erase(owner: String): Int {
        val recordIds = BoundedListing.collect(EPOCH, remote::listTasks).map { it.id }
        // A refused token lists as an empty account. Only the identity check tells the two apart, so it
        // runs before the listing is trusted and before the first delete.
        remote.confirmIdentity(owner)
        recordIds.forEach { recordId ->
            remote.deleteTask(recordId)
            delay(throttleMs)
        }
        return recordIds.size
    }
}
