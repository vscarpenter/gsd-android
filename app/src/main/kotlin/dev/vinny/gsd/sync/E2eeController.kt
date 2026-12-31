package dev.vinny.gsd.sync

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * UI-facing controller bridging [E2eeVaultManager], [DeviceOwnerAuth], and [SyncCoordinator].
 * Never logs passphrases, recovery keys, or DEK bytes (spec §13.4).
 */
class E2eeController(
    private val manager: E2eeVaultManager,
    private val deviceOwnerAuth: DeviceOwnerAuth,
    private val stateFlow: MutableStateFlow<E2eeState?>,
    private val onUnlockedSync: suspend () -> Unit,
) {
    val state: StateFlow<E2eeState?> = stateFlow.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _progress = MutableStateFlow<E2eeProgress?>(null)
    val progress: StateFlow<E2eeProgress?> = _progress.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _generatedRecoveryKey = MutableStateFlow<String?>(null)
    val generatedRecoveryKey: StateFlow<String?> = _generatedRecoveryKey.asStateFlow()

    private val _exportedMcpJson = MutableStateFlow<String?>(null)
    val exportedMcpJson: StateFlow<String?> = _exportedMcpJson.asStateFlow()

    val isDeviceOwnerRecoveryAvailable: Boolean
        get() = deviceOwnerAuth.isAvailable()

    fun clearError() {
        _errorMessage.value = null
    }

    fun clearRecoveryKey() {
        _generatedRecoveryKey.value = null
    }

    fun clearExportedMcpJson() {
        _exportedMcpJson.value = null
    }

    suspend fun refresh(silentOnError: Boolean = false) {
        if (silentOnError) {
            try {
                stateFlow.value = manager.refreshStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep existing state silently when offline or unreachable during passive refresh.
            }
            return
        }
        runAction(clearProgress = false) {
            stateFlow.value = manager.refreshStatus()
        }
    }

    suspend fun enableAndMigrate(passphrase: String): Boolean = runAction {
        var recoveryReady = false
        try {
            val (_, recoveryKey) = manager.enableAndMigrate(
                passphrase = passphrase,
                onRecoveryKeyReady = {
                    recoveryReady = true
                    _generatedRecoveryKey.value = it
                },
                onProgress = { _progress.value = it },
            )
            _generatedRecoveryKey.value = recoveryKey
            stateFlow.value = manager.refreshStatus()
            onUnlockedSync()
        } catch (err: Exception) {
            if (recoveryReady && err !is CancellationException) {
                runCatching { stateFlow.value = manager.refreshStatus() }
            }
            throw err
        }
    }

    suspend fun resumeMigration(passphrase: String? = null, recoveryKey: String? = null): Boolean = runAction {
        manager.resumeMigration(passphrase, recoveryKey) { _progress.value = it }
        stateFlow.value = manager.refreshStatus()
        onUnlockedSync()
    }

    suspend fun abortMigration(): Boolean = runAction {
        manager.abortMigration()
        stateFlow.value = manager.refreshStatus()
        onUnlockedSync()
    }

    suspend fun unlock(passphrase: String? = null, recoveryKey: String? = null): Boolean = runAction {
        manager.unlock(passphrase, recoveryKey)
        stateFlow.value = manager.refreshStatus()
        onUnlockedSync()
    }

    suspend fun changePassphrase(currentPassphrase: String, newPassphrase: String): Boolean = runAction {
        manager.changePassphrase(currentPassphrase, newPassphrase)
        stateFlow.value = manager.refreshStatus()
    }

    suspend fun resetPassphraseWithDeviceAuth(
        newPassphrase: String,
        promptTitle: String,
        promptSubtitle: String,
    ): Boolean {
        _errorMessage.value = null
        when (val auth = deviceOwnerAuth.authorize(promptTitle, promptSubtitle)) {
            DeviceOwnerAuthResult.Authorized -> Unit
            DeviceOwnerAuthResult.Cancelled -> return false
            is DeviceOwnerAuthResult.Unavailable -> {
                _errorMessage.value = auth.reason
                return false
            }
        }
        return runAction {
            manager.resetPassphraseFromUnlockedDevice(newPassphrase)
            stateFlow.value = manager.refreshStatus()
        }
    }

    suspend fun regenerateRecoveryKey(): Boolean = runAction {
        val (_, recoveryKey) = manager.regenerateRecoveryKey()
        _generatedRecoveryKey.value = recoveryKey
        stateFlow.value = manager.refreshStatus()
    }

    suspend fun exportMcpKeyJson(): Boolean = runAction {
        _exportedMcpJson.value = manager.exportMcpKeyJson()
    }

    suspend fun rotateDek(newPassphrase: String, revokeOtherSessions: Boolean): Boolean = runAction {
        var recoveryReady = false
        try {
            val (_, recoveryKey) = manager.rotateDek(
                newPassphrase = newPassphrase,
                revokeOtherSessions = revokeOtherSessions,
                onRecoveryKeyReady = {
                    recoveryReady = true
                    _generatedRecoveryKey.value = it
                },
                onProgress = { _progress.value = it },
            )
            _generatedRecoveryKey.value = recoveryKey
            stateFlow.value = manager.refreshStatus()
            onUnlockedSync()
        } catch (err: Exception) {
            if (recoveryReady && err !is CancellationException) {
                runCatching { stateFlow.value = manager.refreshStatus() }
            }
            throw err
        }
    }

    suspend fun abortRotation(): Boolean = runAction {
        manager.abortRotation()
        stateFlow.value = manager.refreshStatus()
        onUnlockedSync()
    }

    suspend fun resetVault(newPassphrase: String): Boolean = runAction {
        var recoveryReady = false
        try {
            val (_, recoveryKey) = manager.resetVault(
                newPassphrase = newPassphrase,
                onRecoveryKeyReady = {
                    recoveryReady = true
                    _generatedRecoveryKey.value = it
                },
            )
            _generatedRecoveryKey.value = recoveryKey
            stateFlow.value = manager.refreshStatus()
            onUnlockedSync()
        } catch (err: Exception) {
            if (recoveryReady && err !is CancellationException) {
                runCatching { stateFlow.value = manager.refreshStatus() }
            }
            throw err
        }
    }

    suspend fun acknowledgeVaultChanged(passphrase: String? = null, recoveryKey: String? = null): Boolean = runAction {
        manager.acknowledgeVaultChanged(passphrase, recoveryKey)
        stateFlow.value = manager.refreshStatus()
        onUnlockedSync()
    }

    suspend fun onSignOut() {
        manager.signOutCleanup()
        stateFlow.value = null
        _generatedRecoveryKey.value = null
        _exportedMcpJson.value = null
    }

    suspend fun onEraseLocal() {
        manager.eraseLocalCleanup()
        stateFlow.value = null
        _generatedRecoveryKey.value = null
        _exportedMcpJson.value = null
    }

    private suspend fun runAction(clearProgress: Boolean = true, block: suspend () -> Unit): Boolean {
        _busy.value = true
        _errorMessage.value = null
        if (clearProgress) _progress.value = null
        return try {
            block()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            runCatching { Log.w("GsdE2ee", "vault action failed: ${err.javaClass.simpleName}") }
            _errorMessage.value = friendlyMessage(err)
            false
        } finally {
            _busy.value = false
            if (clearProgress) _progress.value = null
        }
    }

    private fun friendlyMessage(err: Exception): String = when (err) {
        is E2eeVaultOperationException -> err.message ?: "Operation failed."
        is E2eeInvalidRecoveryKeyException -> "That Recovery Key is invalid. Check for typos and try again."
        is E2eeDecryptFailedException, is E2eeKeyMismatchException ->
            "Incorrect passphrase or Recovery Key."
        is E2eeUnsupportedKdfException -> "Update GSD to unlock this encryption vault."
        is PocketBaseApi.VaultConflict -> "Vault state changed on another device. Refreshing…"
        is PocketBaseApi.Unauthorized -> "Your session expired. Sign in again."
        else -> "Couldn't complete encryption operation. Check your connection and try again."
    }
}
