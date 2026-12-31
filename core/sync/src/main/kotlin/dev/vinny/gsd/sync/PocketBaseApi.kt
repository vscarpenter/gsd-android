package dev.vinny.gsd.sync

import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class TaskListPage(
    val page: Int,
    val totalPages: Int,
    val totalItems: Int = items.size,
    val items: List<WireTask>,
    /** raw `updated` stamps aligned with items — the pull cursor source */
    val updatedStamps: List<String>,
)

@Serializable
data class OAuthProvider(
    val name: String,
    val displayName: String = "",
    val state: String = "",
    val authURL: String = "",
    val codeVerifier: String = "",
    val codeChallenge: String = "",
    val codeChallengeMethod: String = "",
)

@Serializable
data class AuthResult(val token: String, val record: AuthRecord)

@Serializable
data class AuthRecord(val id: String, val email: String = "")

/**
 * Minimal PocketBase client (spec §9). The auth header is the RAW JWT — no
 * `Bearer ` prefix — on every authenticated call including auth-refresh.
 */
class PocketBaseApi(
    private val baseUrl: String,
    private val token: () -> String?,
    private val client: OkHttpClient = OkHttpClient(),
) : SyncRemote, AccountRemote, E2eeRemote {
    class RateLimited : Exception("HTTP 429")
    class VersionConflict : Exception("HTTP 412")
    class VaultConflict(body: String) : Exception("HTTP 409: ${body.take(200)}")
    /**
     * A 401 or a 403. Either stops a run. Only a 401 is the server refusing this token, so only a 401 ends
     * the session ([endsSession]). PocketBase answers a refused token with 401. A 403 more likely comes from
     * something in front of the server and says nothing about the session (spec §10.3, web `isSessionRefusal`).
     */
    class Unauthorized(val code: Int) : Exception("HTTP $code") {
        val endsSession: Boolean get() = code == 401
    }
    class HttpError(val code: Int, body: String) : Exception("HTTP $code: ${body.take(200)}")

    private val jsonType = "application/json".toMediaType()
    private val lenient = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val batchClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    private fun request(path: String, authenticated: Boolean = true): Request.Builder {
        val builder = Request.Builder().url("$baseUrl$path")
        if (authenticated) token()?.let { builder.header("Authorization", it) }
        return builder
    }

    private suspend fun execute(request: Request, useBatchTimeout: Boolean = false): String = withContext(Dispatchers.IO) {
        val http = if (useBatchTimeout) batchClient else client
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            when {
                response.isSuccessful -> body
                response.code == 429 -> throw RateLimited()
                response.code == 412 -> throw VersionConflict()
                response.code == 409 -> throw VaultConflict(body)
                response.code == 401 || response.code == 403 -> throw Unauthorized(response.code)
                else -> throw HttpError(response.code, body)
            }
        }
    }

    override suspend fun listTasks(page: Int, updatedCursor: String): TaskListPage {
        val filter = URLEncoder.encode("updated >= \"$updatedCursor\"", "UTF-8")
        val raw = execute(
            request("/api/collections/tasks/records?page=$page&perPage=200&sort=updated,id&filter=$filter")
                .get().build(),
        )
        val envelope = Json.parseToJsonElement(raw).jsonObject
        val elements = envelope["items"]?.jsonArray ?: emptyList<JsonElement>()
        val decoded = elements.mapNotNull { element ->
            WireJson.decodeOrNull(element)?.let { wire ->
                wire to (element.jsonObject["updated"]?.jsonPrimitive?.content ?: "")
            }
        }
        return TaskListPage(
            page = envelope["page"]?.jsonPrimitive?.int ?: page,
            totalPages = envelope["totalPages"]?.jsonPrimitive?.int ?: 1,
            totalItems = envelope["totalItems"]?.jsonPrimitive?.int ?: decoded.size,
            items = decoded.map { it.first },
            updatedStamps = decoded.map { it.second },
        )
    }

    override suspend fun createTask(wire: WireTask): WireTask {
        val raw = execute(
            request("/api/collections/tasks/records")
                .post(WireJson.encode(wire.copy(id = "")).toRequestBody(jsonType)).build(),
        )
        return WireJson.decodeOrNull(raw) ?: throw HttpError(200, "unparseable create response")
    }

    override suspend fun updateTaskGuarded(recordId: String, expectedVersion: String, wire: WireTask) {
        // the server rejects keys off its allow-list, so the record id and autodates stay out of data
        val data = Json.parseToJsonElement(WireJson.encode(wire)).jsonObject
            .filterKeys { it !in NON_WRITABLE_KEYS }
        val body = buildJsonObject {
            put("expected_version", expectedVersion)
            put("data", JsonObject(data))
        }
        execute(
            request(guardedPath(recordId)).patch(body.toString().toRequestBody(jsonType)).build(),
        )
    }

    override suspend fun deleteTaskGuarded(recordId: String, expectedVersion: String) {
        val body = buildJsonObject { put("expected_version", expectedVersion) }
        execute(
            request(guardedPath(recordId)).delete(body.toString().toRequestBody(jsonType)).build(),
        )
    }

    private fun guardedPath(recordId: String) =
        "/api/gsd/tasks/${URLEncoder.encode(recordId, "UTF-8").replace("+", "%20")}"

    override suspend fun deleteTask(recordId: String) {
        execute(request("/api/collections/tasks/records/$recordId").delete().build())
    }

    /**
     * auth-refresh needs a valid token whatever the collection rules say, so a guest gets a 401
     * here even where a listing would answer 200 with zero items. The fresh token is not kept.
     */
    override suspend fun confirmIdentity(ownerId: String) {
        if (authRefresh().record.id != ownerId) throw IdentityMismatch()
    }

    suspend fun authMethods(): List<OAuthProvider> {
        val raw = execute(request("/api/collections/users/auth-methods", authenticated = false).get().build())
        val oauth = Json.parseToJsonElement(raw).jsonObject["oauth2"]?.jsonObject
        val providers = oauth?.get("providers")?.jsonArray ?: return emptyList()
        return providers.mapNotNull {
            try {
                lenient.decodeFromJsonElement(OAuthProvider.serializer(), it)
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun authWithOAuth2(
        provider: String,
        code: String,
        codeVerifier: String,
        redirectUrl: String,
    ): AuthResult {
        val body = buildJsonObject {
            put("provider", provider)
            put("code", code)
            put("codeVerifier", codeVerifier)
            put("redirectURL", redirectUrl)
        }
        val raw = execute(
            request("/api/collections/users/auth-with-oauth2", authenticated = false)
                .post(body.toString().toRequestBody(jsonType)).build(),
        )
        return lenient.decodeFromString(AuthResult.serializer(), raw)
    }

    suspend fun authRefresh(): AuthResult {
        val raw = execute(
            request("/api/collections/users/auth-refresh")
                .post(ByteArray(0).toRequestBody(null)).build(),
        )
        return lenient.decodeFromString(AuthResult.serializer(), raw)
    }

    override suspend fun deleteAccountViaRoute() {
        execute(request("/api/gsd/account").delete().build())
    }

    /** `DELETE /api/gsd/sessions`: ends every session for this account, this one included. */
    suspend fun revokeSessions() {
        execute(request("/api/gsd/sessions").delete().build())
    }

    override suspend fun deleteUser(userId: String) {
        execute(request("/api/collections/users/records/$userId").delete().build())
    }

    // --- E2EE Vault, Migration, Rotation & Encrypted Tasks (GSD-E2EE-v1) ---

    override suspend fun fetchVaultStatus(): VaultStatusResponse {
        return try {
            val raw = execute(request("/api/gsd/e2ee/vault").get().build())
            lenient.decodeFromString(VaultStatusResponse.serializer(), raw)
        } catch (err: HttpError) {
            if (err.code == 404) {
                VaultStatusResponse(hasVault = false, enrollEnabled = false, accountMode = "legacy_opt_in", vault = null)
            } else {
                throw err
            }
        }
    }

    override suspend fun createVault(req: VaultCreateRequest): VaultRecord {
        val body = lenient.encodeToString(VaultCreateRequest.serializer(), req).toRequestBody(jsonType)
        val raw = execute(request("/api/gsd/e2ee/vault").post(body).build())
        return lenient.decodeFromString(VaultMutationResponse.serializer(), raw).vault
    }

    override suspend fun patchVault(req: VaultPatchRequest): VaultRecord {
        val body = lenient.encodeToString(VaultPatchRequest.serializer(), req).toRequestBody(jsonType)
        val raw = execute(request("/api/gsd/e2ee/vault").patch(body).build())
        return lenient.decodeFromString(VaultMutationResponse.serializer(), raw).vault
    }

    override suspend fun resetVault(req: VaultResetRequest): VaultRecord {
        val body = lenient.encodeToString(VaultResetRequest.serializer(), req).toRequestBody(jsonType)
        val raw = execute(request("/api/gsd/e2ee/vault/reset").post(body).build(), useBatchTimeout = true)
        return lenient.decodeFromString(VaultMutationResponse.serializer(), raw).vault
    }

    override suspend fun fetchMigrationSource(page: Int, perPage: Int): MigrationSourcePage {
        val raw = execute(
            request("/api/gsd/e2ee/migration-source?page=$page&perPage=$perPage").get().build(),
            useBatchTimeout = true,
        )
        val envelope = Json.parseToJsonElement(raw).jsonObject
        val elements = envelope["items"]?.jsonArray ?: emptyList()
        val items = elements.map { element ->
            WireJson.decodeOrNull(element) ?: throw HttpError(200, "unparseable migration-source item")
        }
        return MigrationSourcePage(
            page = envelope["page"]?.jsonPrimitive?.int ?: page,
            perPage = envelope["perPage"]?.jsonPrimitive?.int ?: perPage,
            totalItems = envelope["totalItems"]?.jsonPrimitive?.int ?: items.size,
            totalPages = envelope["totalPages"]?.jsonPrimitive?.int ?: 1,
            items = items,
        )
    }

    override suspend fun uploadMigrationBatch(req: MigrateBatchRequest) {
        val body = lenient.encodeToString(MigrateBatchRequest.serializer(), req).toRequestBody(jsonType)
        execute(request("/api/gsd/e2ee/migrate-batch").post(body).build(), useBatchTimeout = true)
    }

    override suspend fun finalizeMigration(): FinalizeMigrationResponse {
        val raw = execute(
            request("/api/gsd/e2ee/finalize-migration").post(ByteArray(0).toRequestBody(null)).build(),
            useBatchTimeout = true,
        )
        return lenient.decodeFromString(FinalizeMigrationResponse.serializer(), raw)
    }

    override suspend fun abortMigration() {
        execute(
            request("/api/gsd/e2ee/abort-migration").post(ByteArray(0).toRequestBody(null)).build(),
            useBatchTimeout = true,
        )
    }

    override suspend fun startRotation(req: RotationStartRequest): RotationStartResponse {
        val body = lenient.encodeToString(RotationStartRequest.serializer(), req).toRequestBody(jsonType)
        val raw = execute(request("/api/gsd/e2ee/rotation/start").post(body).build())
        return lenient.decodeFromString(RotationStartResponse.serializer(), raw)
    }

    override suspend fun fetchRotationSource(perPage: Int): RotationSourceResponse {
        val raw = execute(
            request("/api/gsd/e2ee/rotation/source?perPage=$perPage").get().build(),
            useBatchTimeout = true,
        )
        return lenient.decodeFromString(RotationSourceResponse.serializer(), raw)
    }

    override suspend fun uploadRotationBatch(req: RotationBatchRequest) {
        val body = lenient.encodeToString(RotationBatchRequest.serializer(), req).toRequestBody(jsonType)
        execute(request("/api/gsd/e2ee/rotation/batch").post(body).build(), useBatchTimeout = true)
    }

    override suspend fun finalizeRotation(req: RotationFinalizeRequest): VaultRecord {
        val body = lenient.encodeToString(RotationFinalizeRequest.serializer(), req).toRequestBody(jsonType)
        val raw = execute(request("/api/gsd/e2ee/rotation/finalize").post(body).build(), useBatchTimeout = true)
        return lenient.decodeFromString(VaultMutationResponse.serializer(), raw).vault
    }

    override suspend fun abortRotation(req: RotationAbortRequest): VaultRecord {
        val body = lenient.encodeToString(RotationAbortRequest.serializer(), req).toRequestBody(jsonType)
        val raw = execute(request("/api/gsd/e2ee/rotation/abort").post(body).build(), useBatchTimeout = true)
        return lenient.decodeFromString(VaultMutationResponse.serializer(), raw).vault
    }

    override suspend fun revokeOtherSessions(): SessionRevokeOthersResponse {
        val raw = execute(request("/api/gsd/sessions/revoke-others").post(ByteArray(0).toRequestBody(null)).build())
        return lenient.decodeFromString(SessionRevokeOthersResponse.serializer(), raw)
    }

    override suspend fun listEncryptedTasks(page: Int, updatedCursor: String): EncryptedTaskListPage {
        val filter = URLEncoder.encode("updated >= \"$updatedCursor\"", "UTF-8")
        val raw = execute(
            request("/api/collections/encrypted_tasks/records?page=$page&perPage=200&sort=updated,id&filter=$filter")
                .get().build(),
        )
        val envelope = Json.parseToJsonElement(raw).jsonObject
        val elements = envelope["items"]?.jsonArray ?: emptyList()
        val decoded = elements.map { element ->
            val rec = try {
                lenient.decodeFromJsonElement(EncryptedTaskRecord.serializer(), element)
            } catch (_: Exception) {
                throw RemoteListingIncomplete("undecodable encrypted_tasks record")
            }
            rec to (element.jsonObject["updated"]?.jsonPrimitive?.content ?: rec.updated)
        }
        return EncryptedTaskListPage(
            page = envelope["page"]?.jsonPrimitive?.int ?: page,
            totalPages = envelope["totalPages"]?.jsonPrimitive?.int ?: 1,
            totalItems = envelope["totalItems"]?.jsonPrimitive?.int ?: decoded.size,
            items = decoded.map { it.first },
            updatedStamps = decoded.map { it.second },
        )
    }

    override suspend fun createEncryptedTask(body: EncryptedTaskWriteBody): EncryptedTaskRecord {
        val encoded = lenient.encodeToString(EncryptedTaskWriteBody.serializer(), body).toRequestBody(jsonType)
        val raw = execute(request("/api/collections/encrypted_tasks/records").post(encoded).build())
        return lenient.decodeFromString(EncryptedTaskRecord.serializer(), raw)
    }

    override suspend fun updateEncryptedTaskGuarded(
        recordId: String,
        expectedVersion: String,
        body: EncryptedTaskWriteBody,
    ) {
        val data = Json.parseToJsonElement(lenient.encodeToString(EncryptedTaskWriteBody.serializer(), body)).jsonObject
        val payload = buildJsonObject {
            put("expected_version", expectedVersion)
            put("data", data)
        }
        execute(request(guardedEncryptedPath(recordId)).patch(payload.toString().toRequestBody(jsonType)).build())
    }

    override suspend fun deleteEncryptedTaskGuarded(recordId: String, expectedVersion: String) {
        val payload = buildJsonObject { put("expected_version", expectedVersion) }
        execute(request(guardedEncryptedPath(recordId)).delete(payload.toString().toRequestBody(jsonType)).build())
    }

    override suspend fun eraseAllEncryptedTasks() {
        execute(request("/api/gsd/encrypted-tasks").delete().build(), useBatchTimeout = true)
    }

    private fun guardedEncryptedPath(recordId: String) =
        "/api/gsd/encrypted-tasks/${URLEncoder.encode(recordId, "UTF-8").replace("+", "%20")}"

    private companion object {
        val NON_WRITABLE_KEYS = setOf("id", "created", "updated")
    }
}
