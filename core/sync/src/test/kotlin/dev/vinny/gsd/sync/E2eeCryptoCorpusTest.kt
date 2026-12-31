package dev.vinny.gsd.sync

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class E2eeCryptoCorpusTest {
    private val corpus by lazy {
        val raw = checkNotNull(javaClass.getResourceAsStream("/e2ee-crypto-corpus.json")) {
            "e2ee-crypto-corpus.json missing from test resources"
        }.bufferedReader(Charsets.UTF_8).use { it.readText() }
        Json.parseToJsonElement(raw).jsonObject
    }

    @Test
    fun encodeLPMatchesCorpus() {
        val vec = corpus["encodeLPVector"]!!.jsonObject
        val fields = vec["fields"]!!.jsonArray.map { it.jsonPrimitive.content }
        val expected = vec["expectedBase64Url"]!!.jsonPrimitive.content
        val actual = E2eeCrypto.encodeBase64Url(E2eeCrypto.encodeLP(*fields.toTypedArray()))
        assertEquals(expected, actual)
    }

    @Test
    fun paddingVectorsAndStrictZeroCheckMatchCorpus() {
        val vectors = corpus["paddingVectors"]!!.jsonArray
        for (el in vectors) {
            val v = el.jsonObject
            val expectedBucket = v["expectedBucketBytes"]!!.jsonPrimitive.int
            val plain = v["plaintextUtf8"]?.jsonPrimitive?.content?.toByteArray(Charsets.UTF_8)
                ?: ByteArray(v["plaintextBytesLength"]!!.jsonPrimitive.int) { 'a'.code.toByte() }
            val padded = E2eeCrypto.padPayload(plain)
            assertEquals(expectedBucket, padded.size, "bucket size mismatch for ${v["name"]}")
            v["expectedPaddedBase64Url"]?.jsonPrimitive?.content?.let { expectedB64 ->
                assertEquals(expectedB64, E2eeCrypto.encodeBase64Url(padded))
            }
            assertContentEquals(plain, E2eeCrypto.unpadPayload(padded))

            // Non-zero trailing padding byte must fail closed when padding bytes exist
            if (padded.size > 4 + plain.size) {
                val mutated = padded.copyOf()
                mutated[mutated.lastIndex] = 1
                assertFailsWith<E2eeDecryptFailedException> {
                    E2eeCrypto.unpadPayload(mutated)
                }
            }
        }
    }

    @Test
    fun recoveryKeyFormatParseAliasesAndInvalidCasesMatchCorpus() {
        val vec = corpus["recoveryKeyVector"]!!.jsonObject
        val raw = E2eeCrypto.decodeBase64Url(vec["rawKeyBase64Url"]!!.jsonPrimitive.content)
        val formatted = vec["formatted"]!!.jsonPrimitive.content
        assertEquals(formatted, E2eeCrypto.formatRecoveryKey(raw))
        assertContentEquals(raw, E2eeCrypto.parseRecoveryKey(formatted))

        for (alias in vec["normalizedAliases"]!!.jsonArray) {
            assertContentEquals(raw, E2eeCrypto.parseRecoveryKey(alias.jsonPrimitive.content))
        }
        for (bad in vec["invalidCases"]!!.jsonArray) {
            assertFailsWith<E2eeInvalidRecoveryKeyException>("should reject ${bad.jsonPrimitive.content}") {
                E2eeCrypto.parseRecoveryKey(bad.jsonPrimitive.content)
            }
        }
    }

    @Test
    fun vaultVectorNfcPassphraseWrapAndAuthProofsMatchCorpus() {
        val v = corpus["vaultVector"]!!.jsonObject
        val userId = v["userId"]!!.jsonPrimitive.content
        val vaultUuid = v["vaultUuid"]!!.jsonPrimitive.content
        val dek1 = E2eeCrypto.decodeBase64Url(v["dek1Base64Url"]!!.jsonPrimitive.content)
        val dek2 = E2eeCrypto.decodeBase64Url(v["dek2Base64Url"]!!.jsonPrimitive.content)
        val passNfc = v["passphraseNfc"]!!.jsonPrimitive.content
        val passNfd = v["passphraseNfd"]!!.jsonPrimitive.content
        val kdf = v["kdf"]!!.jsonPrimitive.content
        val iterations = v["iterations"]!!.jsonPrimitive.int
        val kdfSaltB64 = v["kdfSaltBase64Url"]!!.jsonPrimitive.content
        val recSaltB64 = v["recoverySaltBase64Url"]!!.jsonPrimitive.content
        val kdfSalt = E2eeCrypto.decodeBase64Url(kdfSaltB64)
        val recSalt = E2eeCrypto.decodeBase64Url(recSaltB64)
        val authSalt1 = E2eeCrypto.decodeBase64Url(v["vaultAuthSalt1Base64Url"]!!.jsonPrimitive.content)
        val authSalt2 = E2eeCrypto.decodeBase64Url(v["vaultAuthSalt2Base64Url"]!!.jsonPrimitive.content)
        val recRaw = E2eeCrypto.decodeBase64Url(corpus["recoveryKeyVector"]!!.jsonObject["rawKeyBase64Url"]!!.jsonPrimitive.content)

        // NFC & NFD passphrases MUST derive byte-identical KEKs
        val passKekNfc = E2eeCrypto.derivePassphraseKek(passNfc, kdfSalt, iterations)
        val passKekNfd = E2eeCrypto.derivePassphraseKek(passNfd, kdfSalt, iterations)
        assertEquals(v["expectedPassphraseKekBase64Url"]!!.jsonPrimitive.content, E2eeCrypto.encodeBase64Url(passKekNfc))
        assertContentEquals(passKekNfc, passKekNfd)

        val recKek = E2eeCrypto.deriveRecoveryKek(recRaw, recSalt, userId, vaultUuid)
        assertEquals(v["expectedRecoveryKekBase64Url"]!!.jsonPrimitive.content, E2eeCrypto.encodeBase64Url(recKek))

        val passAad = E2eeCrypto.buildPassphraseWrapAad(userId, vaultUuid, 1, 1, kdf, iterations, kdfSaltB64)
        val recAad = E2eeCrypto.buildRecoveryWrapAad(userId, vaultUuid, 1, 1, recSaltB64)
        assertEquals(v["expectedPassphraseWrapAadBase64Url"]!!.jsonPrimitive.content, E2eeCrypto.encodeBase64Url(passAad))
        assertEquals(v["expectedRecoveryWrapAadBase64Url"]!!.jsonPrimitive.content, E2eeCrypto.encodeBase64Url(recAad))

        val ivPass = E2eeCrypto.decodeBase64Url(v["wrapIvPassphraseBase64Url"]!!.jsonPrimitive.content)
        val ivRec = E2eeCrypto.decodeBase64Url(v["wrapIvRecoveryBase64Url"]!!.jsonPrimitive.content)
        val wrappedPass = E2eeCrypto.wrapDek(dek1, passKekNfc, passAad, iv = ivPass)
        val wrappedRec = E2eeCrypto.wrapDek(dek1, recKek, recAad, iv = ivRec)
        assertEquals(v["expectedWrappedDekPassphrase"]!!.jsonPrimitive.content, wrappedPass)
        assertEquals(v["expectedWrappedDekRecovery"]!!.jsonPrimitive.content, wrappedRec)

        assertContentEquals(dek1, E2eeCrypto.unwrapDek(wrappedPass, passKekNfc, passAad))
        assertContentEquals(dek1, E2eeCrypto.unwrapDek(wrappedRec, recKek, recAad))

        // AAD tamper fails closed
        val tamperedAad = E2eeCrypto.buildPassphraseWrapAad(userId, vaultUuid, 2, 1, kdf, iterations, kdfSaltB64)
        assertFailsWith<E2eeDecryptFailedException> {
            E2eeCrypto.unwrapDek(wrappedPass, passKekNfc, tamperedAad)
        }

        // All 4 vaultAuthProof vectors
        val proofs = v["vaultAuthProofs"]!!.jsonObject
        val p11 = E2eeCrypto.deriveVaultAuthProof(dek1, authSalt1, userId, vaultUuid, keyVersion = 1, vaultVersion = 1)
        assertEquals(proofs["kv1_vv1"]!!.jsonObject["proofBase64Url"]!!.jsonPrimitive.content, p11.proofBase64Url)
        assertEquals(proofs["kv1_vv1"]!!.jsonObject["hashHex"]!!.jsonPrimitive.content, p11.hashHex)

        val p12 = E2eeCrypto.deriveVaultAuthProof(dek1, authSalt1, userId, vaultUuid, keyVersion = 1, vaultVersion = 2)
        assertEquals(proofs["kv1_vv2"]!!.jsonObject["proofBase64Url"]!!.jsonPrimitive.content, p12.proofBase64Url)
        assertEquals(proofs["kv1_vv2"]!!.jsonObject["hashHex"]!!.jsonPrimitive.content, p12.hashHex)

        val p22 = E2eeCrypto.deriveVaultAuthProof(dek2, authSalt2, userId, vaultUuid, keyVersion = 2, vaultVersion = 2)
        assertEquals(proofs["kv2_vv2_pending_or_fastpath"]!!.jsonObject["proofBase64Url"]!!.jsonPrimitive.content, p22.proofBase64Url)
        assertEquals(proofs["kv2_vv2_pending_or_fastpath"]!!.jsonObject["hashHex"]!!.jsonPrimitive.content, p22.hashHex)

        val p23 = E2eeCrypto.deriveVaultAuthProof(dek2, authSalt2, userId, vaultUuid, keyVersion = 2, vaultVersion = 3)
        assertEquals(proofs["kv2_vv3_post_finalize"]!!.jsonObject["proofBase64Url"]!!.jsonPrimitive.content, p23.proofBase64Url)
        assertEquals(proofs["kv2_vv3_post_finalize"]!!.jsonObject["hashHex"]!!.jsonPrimitive.content, p23.hashHex)
    }

    @Test
    fun allTaskVectorsEncryptAndDecryptByteIdentically() {
        val v = corpus["vaultVector"]!!.jsonObject
        val dek1 = E2eeCrypto.decodeBase64Url(v["dek1Base64Url"]!!.jsonPrimitive.content)
        val dek2 = E2eeCrypto.decodeBase64Url(v["dek2Base64Url"]!!.jsonPrimitive.content)
        val taskVectors = corpus["taskVectors"]!!.jsonArray

        for (el in taskVectors) {
            val tv = el.jsonObject
            val name = tv["name"]!!.jsonPrimitive.content
            val dek = if (tv["dekRef"]!!.jsonPrimitive.content == "dek2") dek2 else dek1
            val metaObj = tv["meta"]!!.jsonObject
            val meta = TaskAadMeta(
                owner = metaObj["owner"]!!.jsonPrimitive.content,
                taskId = metaObj["taskId"]!!.jsonPrimitive.content,
                clientUpdatedAt = metaObj["clientUpdatedAt"]!!.jsonPrimitive.content,
                encVersion = metaObj["encVersion"]!!.jsonPrimitive.int,
                keyVersion = metaObj["keyVersion"]!!.jsonPrimitive.int,
            )
            assertEquals(
                tv["expectedAadBase64Url"]!!.jsonPrimitive.content,
                E2eeCrypto.encodeBase64Url(E2eeCrypto.buildTaskAad(meta)),
                "AAD mismatch for $name",
            )
            val expectedCt = tv["expectedCiphertext"]!!.jsonPrimitive.content

            // Decrypt canonical corpus ciphertext
            val decryptedBytes = E2eeCrypto.decryptTaskPayload(dek, meta, expectedCt)
            val parsedPayload = Json.parseToJsonElement(decryptedBytes.toString(Charsets.UTF_8))
            assertEquals(tv["payload"], parsedPayload, "Decrypted payload mismatch for $name")

            // Re-encrypt canonical JSON bytes with corpus salt + iv -> must equal expectedCiphertext byte-for-byte
            val rSalt = E2eeCrypto.decodeBase64Url(tv["recordSaltBase64Url"]!!.jsonPrimitive.content)
            val iv = E2eeCrypto.decodeBase64Url(tv["ivBase64Url"]!!.jsonPrimitive.content)
            val reEncrypted = E2eeCrypto.encryptTaskPayload(dek, meta, decryptedBytes, recordSalt = rSalt, iv = iv)
            assertEquals(expectedCt, reEncrypted, "Ciphertext mismatch for $name")

            // Also verify E2eeWireMapper.decrypt produces a valid WireTask with preserved fields
            val wire = E2eeWireMapper.decrypt(
                EncryptedTaskRecord(
                    id = "rec_$name",
                    owner = meta.owner,
                    taskId = meta.taskId,
                    clientUpdatedAt = meta.clientUpdatedAt,
                    deviceId = "dev-1",
                    encVersion = meta.encVersion,
                    keyVersion = meta.keyVersion,
                    ciphertext = expectedCt,
                ),
                dek,
            )
            assertEquals(meta.taskId, wire.taskId)
            assertEquals(tv["payload"]!!.jsonObject["title"]!!.jsonPrimitive.content, wire.title)

            // Cross-record AAD transplant attack MUST fail closed
            val swappedMeta = meta.copy(taskId = meta.taskId + "_tampered")
            assertFailsWith<E2eeDecryptFailedException>("Swapped taskId AAD must fail for $name") {
                E2eeCrypto.decryptTaskPayload(dek, swappedMeta, expectedCt)
            }
            val swappedTs = meta.copy(clientUpdatedAt = "2026-12-31T12:00:00.000Z")
            assertFailsWith<E2eeDecryptFailedException>("Swapped clientUpdatedAt AAD must fail for $name") {
                E2eeCrypto.decryptTaskPayload(dek, swappedTs, expectedCt)
            }
        }
    }

    @Test
    fun kdfBoundsFailClosed() {
        assertFailsWith<E2eeUnsupportedKdfException> {
            E2eeCrypto.validateKdfParams("argon2id", 600_000)
        }
        assertFailsWith<E2eeUnsupportedKdfException> {
            E2eeCrypto.validateKdfParams("pbkdf2-sha256", 599_999)
        }
        assertFailsWith<E2eeUnsupportedKdfException> {
            E2eeCrypto.validateKdfParams("pbkdf2-sha256", 5_000_001)
        }
        // Valid boundaries succeed
        E2eeCrypto.validateKdfParams("pbkdf2-sha256", 600_000)
        E2eeCrypto.validateKdfParams("pbkdf2-sha256", 5_000_000)
        assertTrue(E2eeCrypto.encodeBase64Url(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(1).array()).isNotEmpty())
        assertNotEquals(
            E2eeCrypto.formatRecoveryKey(E2eeCrypto.randomBytes(32)),
            E2eeCrypto.formatRecoveryKey(E2eeCrypto.randomBytes(32)),
        )
    }
}
