package dev.vinny.gsd.auth

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import dev.vinny.gsd.R
import dev.vinny.gsd.sync.DeviceOwnerAuth
import dev.vinny.gsd.sync.DeviceOwnerAuthResult
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Hardware-backed Android framework `BiometricPrompt` implementation of [DeviceOwnerAuth]
 * (minSdk 31+). Binds authentication to a per-use `AndroidKeyStore` AES/GCM [BiometricPrompt.CryptoObject]
 * so [onAuthenticationSucceeded] cryptographically verifies Keystore authorization before
 * returning [DeviceOwnerAuthResult.Authorized]. Fails closed whenever strong biometrics are unavailable.
 */
class FrameworkDeviceOwnerAuth(private val context: Context) : DeviceOwnerAuth {
    private val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
    private val secureRandom = SecureRandom()

    override fun isAvailable(): Boolean {
        val biometrics = context.getSystemService(BiometricManager::class.java) ?: return false
        return biometrics.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }

    override suspend fun authorize(title: String, subtitle: String): DeviceOwnerAuthResult {
        if (!isAvailable()) {
            return DeviceOwnerAuthResult.Unavailable(
                "Set up strong biometric unlock (fingerprint or face) on this device to reset your passphrase without your Recovery Key.",
            )
        }
        val cipher = try {
            initAuthCipher()
        } catch (err: Exception) {
            return DeviceOwnerAuthResult.Unavailable(err.javaClass.simpleName)
        }
        val challenge = ByteArray(32).also { secureRandom.nextBytes(it) }
        return suspendCancellableCoroutine { cont ->
            val signal = CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }
            try {
                val prompt = BiometricPrompt.Builder(context)
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setAllowedAuthenticators(authenticators)
                    .setNegativeButton(context.getString(R.string.dialog_cancel), context.mainExecutor) { _, _ ->
                        if (cont.isActive) cont.resume(DeviceOwnerAuthResult.Cancelled)
                    }
                    .build()
                prompt.authenticate(
                    BiometricPrompt.CryptoObject(cipher),
                    signal,
                    context.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            if (!cont.isActive) return
                            val authedCipher = result?.cryptoObject?.cipher
                            if (authedCipher == null) {
                                cont.resume(DeviceOwnerAuthResult.Unavailable("Hardware-backed biometric verification failed."))
                                return
                            }
                            try {
                                val sealed = authedCipher.doFinal(challenge)
                                cont.resume(
                                    if (sealed.isNotEmpty()) {
                                        DeviceOwnerAuthResult.Authorized
                                    } else {
                                        DeviceOwnerAuthResult.Unavailable("Hardware-backed biometric verification failed.")
                                    },
                                )
                            } catch (err: Exception) {
                                cont.resume(DeviceOwnerAuthResult.Unavailable(err.javaClass.simpleName))
                            }
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            if (!cont.isActive) return
                            if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                                errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                            ) {
                                cont.resume(DeviceOwnerAuthResult.Cancelled)
                            } else {
                                cont.resume(
                                    DeviceOwnerAuthResult.Unavailable(
                                        errString?.toString().orEmpty().ifBlank { "Authentication unavailable" },
                                    ),
                                )
                            }
                        }
                    },
                )
            } catch (err: Exception) {
                if (cont.isActive) {
                    cont.resume(DeviceOwnerAuthResult.Unavailable(err.javaClass.simpleName))
                }
            }
        }
    }

    private fun initAuthCipher(): Cipher {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return try {
            newEncryptCipher(loadOrCreateKey(keyStore))
        } catch (_: KeyPermanentlyInvalidatedException) {
            keyStore.deleteEntry(AUTH_KEY_ALIAS)
            newEncryptCipher(generateKey())
        } catch (_: UnrecoverableKeyException) {
            keyStore.deleteEntry(AUTH_KEY_ALIAS)
            newEncryptCipher(generateKey())
        }
    }

    private fun newEncryptCipher(key: SecretKey): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
        }

    private fun loadOrCreateKey(keyStore: KeyStore): SecretKey {
        (keyStore.getKey(AUTH_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return generateKey()
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                AUTH_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val AUTH_KEY_ALIAS = "gsd-e2ee-owner-auth"
    }
}
