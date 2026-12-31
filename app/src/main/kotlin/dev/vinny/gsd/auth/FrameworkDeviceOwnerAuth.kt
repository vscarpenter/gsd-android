package dev.vinny.gsd.auth

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import dev.vinny.gsd.sync.DeviceOwnerAuth
import dev.vinny.gsd.sync.DeviceOwnerAuthResult
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Android framework `BiometricPrompt` implementation of [DeviceOwnerAuth] (minSdk 31+ requires no
 * extra Gradle dependencies). Fails closed whenever the device has no lock-screen PIN/pattern/password
 * or biometric authenticator configured.
 */
class FrameworkDeviceOwnerAuth(private val context: Context) : DeviceOwnerAuth {
    private val authenticators =
        BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL

    override fun isAvailable(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
        if (!keyguard.isDeviceSecure) return false
        val biometrics = context.getSystemService(BiometricManager::class.java) ?: return false
        return biometrics.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }

    override suspend fun authorize(title: String, subtitle: String): DeviceOwnerAuthResult {
        if (!isAvailable()) {
            return DeviceOwnerAuthResult.Unavailable("Set up a device screen lock to reset your passphrase from this device.")
        }
        return suspendCancellableCoroutine { cont ->
            val signal = CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }
            try {
                val prompt = BiometricPrompt.Builder(context)
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setAllowedAuthenticators(authenticators)
                    .build()
                prompt.authenticate(
                    signal,
                    context.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            if (cont.isActive) cont.resume(DeviceOwnerAuthResult.Authorized)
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
}
