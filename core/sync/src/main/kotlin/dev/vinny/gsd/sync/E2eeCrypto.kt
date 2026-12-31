package dev.vinny.gsd.sync

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object E2eeConstants {
    const val PROTOCOL = "GSD-E2EE-v1"
    const val ENVELOPE_VERSION = 1
    const val PAYLOAD_VERSION = 1
    const val DEK_BYTES = 32
    const val KEK_BYTES = 32
    const val RECOVERY_KEY_BYTES = 32
    const val SALT_BYTES = 32
    const val RECORD_SALT_BYTES = 16
    const val IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val PBKDF2_DEFAULT_ITERATIONS = 600_000
    const val PBKDF2_MIN_ITERATIONS = 600_000
    const val PBKDF2_MAX_ITERATIONS = 5_000_000
    const val KDF_NAME = "pbkdf2-sha256"
    const val SMALL_BUCKET_THRESHOLD = 4096
    const val SMALL_BUCKET_SIZE = 256
    const val LARGE_BUCKET_SIZE = 1024
}

open class E2eeCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)
class E2eeInvalidInputException(message: String) : E2eeCryptoException(message)
class E2eeUnsupportedKdfException(message: String) : E2eeCryptoException(message)
class E2eeDecryptFailedException(message: String, cause: Throwable? = null) : E2eeCryptoException(message, cause)
class E2eeInvalidRecoveryKeyException(message: String) : E2eeCryptoException(message)
class E2eeKeyMismatchException(message: String = "Decrypted key does not match vault authentication hash") : E2eeCryptoException(message)

data class VaultAuthProof(
    val proofBase64Url: String,
    val hashHex: String,
)

data class TaskAadMeta(
    val owner: String,
    val taskId: String,
    val clientUpdatedAt: String,
    val encVersion: Int = E2eeConstants.ENVELOPE_VERSION,
    val keyVersion: Int,
)

/**
 * Pure-JVM implementation of the canonical `GSD-E2EE-v1` cryptographic protocol.
 * Zero Android imports — pinned byte-for-byte against `e2ee-crypto-corpus.json`.
 */
object E2eeCrypto {
    private val rng = SecureRandom()
    private val b64Encoder = Base64.getUrlEncoder().withoutPadding()
    private val b64Decoder = Base64.getUrlDecoder()
    private val strictB64UrlRegex = Regex("^[A-Za-z0-9_-]*$")
    private val recoveryChecksumDomain = "gsd:rk-chk:v1|".toByteArray(Charsets.UTF_8)
    private const val CROCKFORD_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val crockfordDecodeMap: IntArray = IntArray(128) { -1 }.apply {
        CROCKFORD_ALPHABET.forEachIndexed { idx, ch -> this[ch.code] = idx }
        this['I'.code] = 1
        this['L'.code] = 1
        this['O'.code] = 0
    }

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { rng.nextBytes(it) }

    fun encodeBase64Url(bytes: ByteArray): String = b64Encoder.encodeToString(bytes)

    fun decodeBase64Url(encoded: String): ByteArray {
        if (!strictB64UrlRegex.matches(encoded) || encoded.length % 4 == 1) {
            throw E2eeInvalidInputException("Invalid Base64URL encoding")
        }
        val decoded = try {
            b64Decoder.decode(encoded)
        } catch (err: IllegalArgumentException) {
            throw E2eeInvalidInputException("Invalid Base64URL encoding")
        }
        if (encodeBase64Url(decoded) != encoded) {
            throw E2eeInvalidInputException("Non-canonical Base64URL encoding")
        }
        return decoded
    }

    fun constantTimeEqual(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String {
        val digest = sha256(data)
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    /** Length-prefixed canonical encoding: 4-byte big-endian unsigned byte length + UTF-8 bytes per field. */
    fun encodeLP(vararg fields: String): ByteArray {
        val out = ByteArrayOutputStream()
        val lenBuf = ByteArray(4)
        for (field in fields) {
            val utf8 = field.toByteArray(Charsets.UTF_8)
            val len = utf8.size
            lenBuf[0] = (len ushr 24).toByte()
            lenBuf[1] = (len ushr 16).toByte()
            lenBuf[2] = (len ushr 8).toByte()
            lenBuf[3] = len.toByte()
            out.write(lenBuf)
            out.write(utf8)
        }
        return out.toByteArray()
    }

    /** Bucketed padding: 4-byte big-endian plaintext length + plaintext + zero padding to 256B (<=4096B) or 1024B (>4096B). */
    fun padPayload(plaintext: ByteArray): ByteArray {
        val total = 4 + plaintext.size
        val bucket = if (total <= E2eeConstants.SMALL_BUCKET_THRESHOLD) {
            ((total + E2eeConstants.SMALL_BUCKET_SIZE - 1) / E2eeConstants.SMALL_BUCKET_SIZE) * E2eeConstants.SMALL_BUCKET_SIZE
        } else {
            ((total + E2eeConstants.LARGE_BUCKET_SIZE - 1) / E2eeConstants.LARGE_BUCKET_SIZE) * E2eeConstants.LARGE_BUCKET_SIZE
        }
        val out = ByteArray(bucket)
        val len = plaintext.size
        out[0] = (len ushr 24).toByte()
        out[1] = (len ushr 16).toByte()
        out[2] = (len ushr 8).toByte()
        out[3] = len.toByte()
        System.arraycopy(plaintext, 0, out, 4, len)
        return out
    }

    /** Strict unpadding: rejects truncated buffers, out-of-range lengths, and non-zero padding bytes. */
    fun unpadPayload(padded: ByteArray): ByteArray {
        if (padded.size < 4) throw E2eeDecryptFailedException("Padded payload too short")
        val len = ByteBuffer.wrap(padded, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        if (len < 0 || 4L + len.toLong() > padded.size.toLong()) {
            throw E2eeDecryptFailedException("Invalid padded payload length")
        }
        for (i in (4 + len) until padded.size) {
            if (padded[i] != 0.toByte()) {
                throw E2eeDecryptFailedException("Non-zero padding byte detected")
            }
        }
        return padded.copyOfRange(4, 4 + len)
    }

    /** RFC 5869 HKDF-SHA256. */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        if (length <= 0 || length > 255 * 32) {
            throw E2eeInvalidInputException("Invalid HKDF output length")
        }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val okm = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, okm, offset, copyLen)
            offset += copyLen
            counter++
        }
        return okm
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun validateKdfParams(kdf: String, iterations: Int) {
        if (kdf != E2eeConstants.KDF_NAME) {
            throw E2eeUnsupportedKdfException("Unsupported KDF: $kdf")
        }
        if (iterations < E2eeConstants.PBKDF2_MIN_ITERATIONS || iterations > E2eeConstants.PBKDF2_MAX_ITERATIONS) {
            throw E2eeUnsupportedKdfException("Unsupported PBKDF2 iteration count: $iterations")
        }
    }

    /** Derive 32-byte KEK from NFC-normalized passphrase using PBKDF2-HMAC-SHA256. */
    fun derivePassphraseKek(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        validateKdfParams(E2eeConstants.KDF_NAME, iterations)
        val normalized = Normalizer.normalize(passphrase, Normalizer.Form.NFC)
        val utf8Bytes = normalized.toByteArray(Charsets.UTF_8)
        // JCA PBKDF2WithHmacSHA256 expects UTF-8 via char[] -> encodes UTF-8 internally in JDK 8+.
        // To guarantee exact RFC 2898 / WebCrypto UTF-8 byte parity across all Android/JVM runtimes
        // (including non-ASCII characters like 'é'), use direct PBKDF2-HMAC-SHA256 over raw UTF-8 bytes.
        return pbkdf2HmacSha256(utf8Bytes, salt, iterations, E2eeConstants.KEK_BYTES)
    }

    suspend fun derivePassphraseKekAsync(passphrase: String, salt: ByteArray, iterations: Int): ByteArray =
        withContext(Dispatchers.Default) {
            derivePassphraseKek(passphrase, salt, iterations)
        }

    /**
     * Exact RFC 2898 PBKDF2-HMAC-SHA256 over raw UTF-8 password bytes.
     * Avoids any JCA PBEKeySpec ASCII-truncation or platform charset quirks while keeping speed high
     * (reuses a single initialized Mac per block).
     */
    private fun pbkdf2HmacSha256(passwordUtf8: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        // Fast path: when password is pure ASCII, JCA's native PBKDF2WithHmacSHA256 matches byte-for-byte
        // and runs in native BoringSSL/OpenJDK C code (~3-5x faster on mobile CPUs).
        val isAscii = passwordUtf8.all { (it.toInt() and 0x80) == 0 }
        if (isAscii) {
            val chars = CharArray(passwordUtf8.size) { passwordUtf8[it].toInt().toChar() }
            return try {
                val spec = PBEKeySpec(chars, salt, iterations, dkLen * 8)
                try {
                    SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
                } finally {
                    spec.clearPassword()
                }
            } finally {
                chars.fill('\u0000')
            }
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(passwordUtf8, "HmacSHA256"))
        val hLen = 32
        val blocks = (dkLen + hLen - 1) / hLen
        val out = ByteArray(blocks * hLen)
        val intBuf = ByteArray(4)
        for (block in 1..blocks) {
            intBuf[0] = (block ushr 24).toByte()
            intBuf[1] = (block ushr 16).toByte()
            intBuf[2] = (block ushr 8).toByte()
            intBuf[3] = block.toByte()
            mac.update(salt)
            mac.update(intBuf)
            var u = mac.doFinal()
            val t = u.copyOf()
            for (iter in 2..iterations) {
                u = mac.doFinal(u)
                for (j in 0 until hLen) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, out, (block - 1) * hLen, hLen)
        }
        return if (out.size == dkLen) out else out.copyOf(dkLen)
    }

    fun deriveRecoveryKek(
        recoveryKey: ByteArray,
        recoverySalt: ByteArray,
        userId: String,
        vaultUuid: String,
    ): ByteArray {
        if (recoveryKey.size != E2eeConstants.RECOVERY_KEY_BYTES) {
            throw E2eeInvalidInputException("Recovery key must be 32 bytes")
        }
        val info = encodeLP("gsd:recovery-kek:v1", userId, vaultUuid)
        return hkdfSha256(ikm = recoveryKey, salt = recoverySalt, info = info, length = E2eeConstants.KEK_BYTES)
    }

    fun deriveVaultAuthProof(
        dek: ByteArray,
        vaultAuthSalt: ByteArray,
        userId: String,
        vaultUuid: String,
        keyVersion: Int,
        vaultVersion: Int,
    ): VaultAuthProof {
        val info = encodeLP("gsd:vault-auth:v1", userId, vaultUuid, keyVersion.toString(), vaultVersion.toString())
        val proof = hkdfSha256(ikm = dek, salt = vaultAuthSalt, info = info, length = 32)
        val proofB64 = encodeBase64Url(proof)
        return VaultAuthProof(
            proofBase64Url = proofB64,
            hashHex = sha256Hex(proofB64.toByteArray(Charsets.UTF_8)),
        )
    }

    fun buildPassphraseWrapAad(
        userId: String,
        vaultUuid: String,
        keyVersion: Int,
        passphraseVersion: Int,
        kdf: String,
        iterations: Int,
        kdfSalt: String,
    ): ByteArray = encodeLP(
        "gsd:dek-wrap:v1",
        userId,
        vaultUuid,
        "passphrase",
        keyVersion.toString(),
        passphraseVersion.toString(),
        kdf,
        iterations.toString(),
        kdfSalt,
    )

    fun buildRecoveryWrapAad(
        userId: String,
        vaultUuid: String,
        keyVersion: Int,
        recoveryVersion: Int,
        recoverySalt: String,
    ): ByteArray = encodeLP(
        "gsd:dek-wrap:v1",
        userId,
        vaultUuid,
        "recovery",
        keyVersion.toString(),
        recoveryVersion.toString(),
        "hkdf-sha256",
        recoverySalt,
    )

    fun buildTaskAad(meta: TaskAadMeta): ByteArray = encodeLP(
        "gsd:task:v1",
        meta.owner,
        meta.taskId,
        meta.clientUpdatedAt,
        meta.encVersion.toString(),
        meta.keyVersion.toString(),
    )

    fun wrapDek(dek: ByteArray, kek: ByteArray, aad: ByteArray, iv: ByteArray? = null): String {
        if (dek.size != E2eeConstants.DEK_BYTES) throw E2eeInvalidInputException("DEK must be 32 bytes")
        if (kek.size != E2eeConstants.KEK_BYTES) throw E2eeInvalidInputException("KEK must be 32 bytes")
        val nonce = iv ?: randomBytes(E2eeConstants.IV_BYTES)
        if (nonce.size != E2eeConstants.IV_BYTES) throw E2eeInvalidInputException("IV must be 12 bytes")
        val ctAndTag = aesGcmEncrypt(kek, nonce, aad, dek)
        val combined = ByteArray(nonce.size + ctAndTag.size)
        System.arraycopy(nonce, 0, combined, 0, nonce.size)
        System.arraycopy(ctAndTag, 0, combined, nonce.size, ctAndTag.size)
        return encodeBase64Url(combined)
    }

    fun unwrapDek(wrapped: String, kek: ByteArray, aad: ByteArray): ByteArray {
        if (kek.size != E2eeConstants.KEK_BYTES) throw E2eeInvalidInputException("KEK must be 32 bytes")
        val raw = try {
            decodeBase64Url(wrapped)
        } catch (err: E2eeCryptoException) {
            throw E2eeDecryptFailedException("Malformed wrapped DEK", err)
        }
        if (raw.size != E2eeConstants.IV_BYTES + E2eeConstants.DEK_BYTES + E2eeConstants.GCM_TAG_BYTES) {
            throw E2eeDecryptFailedException("Unexpected wrapped DEK size")
        }
        val iv = raw.copyOfRange(0, E2eeConstants.IV_BYTES)
        val ctAndTag = raw.copyOfRange(E2eeConstants.IV_BYTES, raw.size)
        val dek = aesGcmDecrypt(kek, iv, aad, ctAndTag)
        if (dek.size != E2eeConstants.DEK_BYTES) throw E2eeDecryptFailedException("Invalid unwrapped DEK length")
        return dek
    }

    fun encryptTaskPayload(
        dek: ByteArray,
        meta: TaskAadMeta,
        payloadJson: ByteArray,
        recordSalt: ByteArray? = null,
        iv: ByteArray? = null,
    ): String {
        if (dek.size != E2eeConstants.DEK_BYTES) throw E2eeInvalidInputException("DEK must be 32 bytes")
        val rSalt = recordSalt ?: randomBytes(E2eeConstants.RECORD_SALT_BYTES)
        val nonce = iv ?: randomBytes(E2eeConstants.IV_BYTES)
        if (rSalt.size != E2eeConstants.RECORD_SALT_BYTES) throw E2eeInvalidInputException("record_salt must be 16 bytes")
        if (nonce.size != E2eeConstants.IV_BYTES) throw E2eeInvalidInputException("IV must be 12 bytes")

        val keyInfo = encodeLP("gsd:task-cek:v1", meta.owner, meta.keyVersion.toString(), meta.encVersion.toString())
        val recordKey = hkdfSha256(ikm = dek, salt = rSalt, info = keyInfo, length = 32)
        val aad = buildTaskAad(meta)
        val padded = padPayload(payloadJson)
        val ctAndTag = aesGcmEncrypt(recordKey, nonce, aad, padded)

        val envelope = ByteArray(1 + rSalt.size + nonce.size + ctAndTag.size)
        envelope[0] = meta.encVersion.toByte()
        System.arraycopy(rSalt, 0, envelope, 1, rSalt.size)
        System.arraycopy(nonce, 0, envelope, 1 + rSalt.size, nonce.size)
        System.arraycopy(ctAndTag, 0, envelope, 1 + rSalt.size + nonce.size, ctAndTag.size)
        return encodeBase64Url(envelope)
    }

    fun decryptTaskPayload(dek: ByteArray, meta: TaskAadMeta, ciphertext: String): ByteArray {
        if (dek.size != E2eeConstants.DEK_BYTES) throw E2eeInvalidInputException("DEK must be 32 bytes")
        if (meta.encVersion != E2eeConstants.ENVELOPE_VERSION) {
            throw E2eeDecryptFailedException("Unsupported envelope version: ${meta.encVersion}")
        }
        val raw = try {
            decodeBase64Url(ciphertext)
        } catch (err: E2eeCryptoException) {
            throw E2eeDecryptFailedException("Malformed task ciphertext", err)
        }
        val headerSize = 1 + E2eeConstants.RECORD_SALT_BYTES + E2eeConstants.IV_BYTES
        if (raw.size < headerSize + E2eeConstants.GCM_TAG_BYTES + 4) {
            throw E2eeDecryptFailedException("Ciphertext envelope too short")
        }
        val versionByte = raw[0].toInt() and 0xFF
        if (versionByte != meta.encVersion) {
            throw E2eeDecryptFailedException("Envelope version byte mismatch")
        }
        val rSalt = raw.copyOfRange(1, 1 + E2eeConstants.RECORD_SALT_BYTES)
        val iv = raw.copyOfRange(1 + E2eeConstants.RECORD_SALT_BYTES, headerSize)
        val ctAndTag = raw.copyOfRange(headerSize, raw.size)

        val keyInfo = encodeLP("gsd:task-cek:v1", meta.owner, meta.keyVersion.toString(), meta.encVersion.toString())
        val recordKey = hkdfSha256(ikm = dek, salt = rSalt, info = keyInfo, length = 32)
        val aad = buildTaskAad(meta)
        val padded = aesGcmDecrypt(recordKey, iv, aad, ctAndTag)
        return unpadPayload(padded)
    }

    fun generateRecoveryKey(): Pair<ByteArray, String> {
        val raw = randomBytes(E2eeConstants.RECOVERY_KEY_BYTES)
        return raw to formatRecoveryKey(raw)
    }

    /** Formats a 32-byte raw recovery key into `GSD1-XXXX-...` (56 Crockford Base32 chars with 24-bit SHA-256 checksum). */
    fun formatRecoveryKey(rawKey: ByteArray): String {
        if (rawKey.size != E2eeConstants.RECOVERY_KEY_BYTES) {
            throw E2eeInvalidInputException("Recovery key must be 32 bytes")
        }
        val checksum = sha256(recoveryChecksumDomain + rawKey)
        val bytes = ByteArray(35)
        System.arraycopy(rawKey, 0, bytes, 0, 32)
        bytes[32] = checksum[0]
        bytes[33] = checksum[1]
        bytes[34] = checksum[2]

        val chars = StringBuilder(56)
        var bitBuf = 0
        var bitCount = 0
        for (b in bytes) {
            bitBuf = (bitBuf shl 8) or (b.toInt() and 0xFF)
            bitCount += 8
            while (bitCount >= 5) {
                bitCount -= 5
                val idx = (bitBuf ushr bitCount) and 0x1F
                chars.append(CROCKFORD_ALPHABET[idx])
            }
        }
        val encoded = chars.toString()
        return buildString(6 + 56 + 13) {
            append("GSD1")
            for (i in 0 until 56 step 4) {
                append('-')
                append(encoded, i, i + 4)
            }
        }
    }

    fun parseRecoveryKey(input: String): ByteArray {
        val stripped = input.uppercase().filterNot { it == '-' || it.isWhitespace() }
        if (!stripped.startsWith("GSD1")) {
            throw E2eeInvalidRecoveryKeyException("Recovery key must begin with GSD1-")
        }
        val payload = stripped.substring(4)
        if (payload.length != 56) {
            throw E2eeInvalidRecoveryKeyException("Recovery key must contain 56 characters after GSD1")
        }
        val bytes = ByteArray(35)
        var bitBuf = 0
        var bitCount = 0
        var byteIdx = 0
        for (ch in payload) {
            val code = ch.code
            val value = if (code < 128) crockfordDecodeMap[code] else -1
            if (value < 0) {
                throw E2eeInvalidRecoveryKeyException("Invalid character in recovery key")
            }
            bitBuf = (bitBuf shl 5) or value
            bitCount += 5
            if (bitCount >= 8) {
                bitCount -= 8
                bytes[byteIdx++] = ((bitBuf ushr bitCount) and 0xFF).toByte()
            }
        }
        val rawKey = bytes.copyOfRange(0, 32)
        val expectedChecksum = sha256(recoveryChecksumDomain + rawKey).copyOfRange(0, 3)
        val actualChecksum = bytes.copyOfRange(32, 35)
        if (!constantTimeEqual(expectedChecksum, actualChecksum)) {
            throw E2eeInvalidRecoveryKeyException("Recovery key checksum verification failed")
        }
        return rawKey
    }

    private fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(E2eeConstants.GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    private fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, aad: ByteArray, ctAndTag: ByteArray): ByteArray {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(E2eeConstants.GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(ctAndTag)
        } catch (err: GeneralSecurityException) {
            throw E2eeDecryptFailedException("AES-GCM authentication failed", err)
        }
    }
}
