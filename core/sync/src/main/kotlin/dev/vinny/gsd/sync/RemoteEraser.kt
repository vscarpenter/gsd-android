package dev.vinny.gsd.sync

import kotlinx.coroutines.delay

class E2eeEraseBlockedException(val state: E2eeState) :
    Exception("Cannot erase synced data while encryption sync is paused ($state)")

/**
 * Deletes every record of one account from a fresh listing (spec §9.8). The caller wipes this device
 * only after [erase] returns, so anything short of a confirmed, complete erase throws.
 */
class RemoteEraser(
    private val remote: SyncRemote,
    private val throttleMs: Long = 100,
    private val e2ee: SyncE2eeContext? = null,
) {
    private companion object { const val EPOCH = "1970-01-01 00:00:00.000Z" }

    /** Returns how many records it deleted (0 if atomic encrypted erase succeeded). */
    suspend fun erase(owner: String): Int {
        if (e2ee != null) {
            val status = e2ee.remote.fetchVaultStatus()
            val pin = e2ee.pinStore.load(owner)
            val storedKey = e2ee.keyStore.load(owner)
            val state = E2eeStateEvaluator.evaluate(owner, status, pin, storedKey)
            if (state.pausesSync) throw E2eeEraseBlockedException(state)
            if (state is E2eeState.Active) {
                remote.confirmIdentity(owner)
                e2ee.remote.eraseAllEncryptedTasks()
                return 0
            }
        }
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
