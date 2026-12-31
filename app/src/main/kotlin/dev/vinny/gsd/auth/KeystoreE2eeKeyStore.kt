package dev.vinny.gsd.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.vinny.gsd.prefs.GsdPrefs
import dev.vinny.gsd.prefs.resetOnCorruption
import dev.vinny.gsd.sync.E2eeKeyStore
import dev.vinny.gsd.sync.E2eePin
import dev.vinny.gsd.sync.E2eePinStore
import dev.vinny.gsd.sync.StoredE2eeKey
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json

private val Context.e2eeDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "gsd_e2ee",
    corruptionHandler = resetOnCorruption,
)

/**
 * Persists the unlocked E2EE DEK encrypted with a hardware-backed AndroidKeyStore AES/GCM key.
 * Excluded from both cloud backups and device-to-device transfers in `data_extraction_rules.xml`.
 * Never logged, never written in plaintext.
 */
class KeystoreE2eeKeyStore(private val context: Context) : E2eeKeyStore {
    private val keyPref = stringPreferencesKey("e2ee_dek")
    private val json = Json { ignoreUnknownKeys = true }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    override suspend fun load(ownerId: String): StoredE2eeKey? {
        val stored = context.e2eeDataStore.data.first()[keyPref] ?: return null
        return try {
            val (ivPart, cipherPart) = stored.split(':', limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(128, Base64.decode(ivPart, Base64.NO_WRAP)),
            )
            val raw = cipher.doFinal(Base64.decode(cipherPart, Base64.NO_WRAP)).toString(Charsets.UTF_8)
            json.decodeFromString(StoredE2eeKey.serializer(), raw).takeIf { it.ownerId == ownerId }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun save(key: StoredE2eeKey) {
        val raw = json.encodeToString(StoredE2eeKey.serializer(), key)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(raw.toByteArray(Charsets.UTF_8))
        val payload = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        context.e2eeDataStore.edit { it[keyPref] = payload }
    }

    override suspend fun clear() {
        context.e2eeDataStore.edit { it.remove(keyPref) }
    }

    private companion object {
        const val KEY_ALIAS = "gsd-e2ee-key"
    }
}

/** Monotonic TOFU pin store backed by `GsdPrefs` (survives sign-out; cleared on Erase All Data). */
class PrefsE2eePinStore(private val prefs: GsdPrefs) : E2eePinStore {
    override suspend fun load(ownerId: String): E2eePin? = prefs.e2eePin()?.takeIf { it.ownerId == ownerId }
    override suspend fun save(pin: E2eePin) = prefs.setE2eePin(pin)
    override suspend fun clear() = prefs.setE2eePin(null)
}
