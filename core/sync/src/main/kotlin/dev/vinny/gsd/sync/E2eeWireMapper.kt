package dev.vinny.gsd.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

@Serializable
private data class EncryptedTimeEntry(
    val id: String = "",
    val startedAt: String = "",
    val endedAt: String? = null,
    val notes: String? = null,
    val minutes: Int? = null,
) {
    fun toWireTimeEntry(): WireTimeEntry {
        if (minutes != null) return WireTimeEntry(id = id, startedAt = startedAt, minutes = minutes)
        val start = PbDates.parse(startedAt)
        val end = PbDates.parse(endedAt)
        if (start != null && end != null) {
            val mins = ((end.toEpochMilli() - start.toEpochMilli()) / 60_000L).toInt().coerceAtLeast(0)
            return WireTimeEntry(id = id, startedAt = startedAt, minutes = mins)
        }
        return WireTimeEntry(id = id, startedAt = startedAt, minutes = 0)
    }
}

/**
 * Canonical `GSD-E2EE-v1` encrypted task JSON payload (`v: 1`).
 */
@Serializable
private data class EncryptedTaskPayloadV1(
    val v: Int = E2eeConstants.PAYLOAD_VERSION,
    val title: String = "",
    val description: String = "",
    val urgent: Boolean = false,
    val important: Boolean = false,
    val quadrant: String = "",
    @SerialName("due_date") val dueDate: String = "",
    val completed: Boolean = false,
    @SerialName("completed_at") val completedAt: String = "",
    val recurrence: String = "none",
    val tags: List<String> = emptyList(),
    val subtasks: List<WireSubtask> = emptyList(),
    val dependencies: List<String> = emptyList(),
    @SerialName("notification_enabled") val notificationEnabled: Boolean = true,
    @SerialName("notification_sent") val notificationSent: Boolean = false,
    @SerialName("notify_before") val notifyBefore: Int? = null,
    @SerialName("last_notification_at") val lastNotificationAt: String = "",
    @SerialName("estimated_minutes") val estimatedMinutes: Int? = null,
    @SerialName("time_spent") val timeSpent: Int = 0,
    @SerialName("time_entries") val timeEntries: List<EncryptedTimeEntry> = emptyList(),
    @SerialName("snoozed_until") val snoozedUntil: String = "",
    @SerialName("saved_at") val savedAt: String? = "",
    @SerialName("focus_date") val focusDate: String? = "",
    @SerialName("focus_rank") val focusRank: JsonPrimitive? = null,
    @SerialName("client_created_at") val clientCreatedAt: String = "",
)

object E2eeWireMapper {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    /**
     * Encrypt a [WireTask] into an [EncryptedTaskWriteBody].
     * IMPORTANT: callers MUST apply any `+1ms` [RemoteStamp.guardedVersion] bump to `wire.clientUpdatedAt`
     * BEFORE calling this function so the AAD's `client_updated_at` matches the wire column.
     */
    fun encrypt(
        wire: WireTask,
        dek: ByteArray,
        keyVersion: Int,
        recordSalt: ByteArray? = null,
        iv: ByteArray? = null,
    ): EncryptedTaskWriteBody {
        val payload = EncryptedTaskPayloadV1(
            v = E2eeConstants.PAYLOAD_VERSION,
            title = wire.title,
            description = wire.description,
            urgent = wire.urgent,
            important = wire.important,
            quadrant = wire.quadrant,
            dueDate = wire.dueDate,
            completed = wire.completed,
            completedAt = wire.completedAt,
            recurrence = wire.recurrence,
            tags = wire.tags,
            subtasks = wire.subtasks,
            dependencies = wire.dependencies,
            notificationEnabled = wire.notificationEnabled,
            notificationSent = wire.notificationSent,
            notifyBefore = wire.notifyBefore,
            lastNotificationAt = wire.lastNotificationAt,
            estimatedMinutes = wire.estimatedMinutes,
            timeSpent = wire.timeSpent,
            timeEntries = wire.timeEntries.map {
                EncryptedTimeEntry(id = it.id, startedAt = it.startedAt, minutes = it.minutes)
            },
            snoozedUntil = wire.snoozedUntil,
            savedAt = wire.savedAt ?: "",
            focusDate = wire.focusDate ?: "",
            focusRank = wire.focusRank ?: JsonPrimitive(0),
            clientCreatedAt = wire.clientCreatedAt,
        )
        val payloadBytes = json.encodeToString(EncryptedTaskPayloadV1.serializer(), payload).toByteArray(Charsets.UTF_8)
        val meta = TaskAadMeta(
            owner = wire.owner,
            taskId = wire.taskId,
            clientUpdatedAt = wire.clientUpdatedAt,
            encVersion = E2eeConstants.ENVELOPE_VERSION,
            keyVersion = keyVersion,
        )
        val ct = E2eeCrypto.encryptTaskPayload(dek = dek, meta = meta, payloadJson = payloadBytes, recordSalt = recordSalt, iv = iv)
        return EncryptedTaskWriteBody(
            owner = wire.owner,
            taskId = wire.taskId,
            clientUpdatedAt = wire.clientUpdatedAt,
            deviceId = wire.deviceId,
            encVersion = E2eeConstants.ENVELOPE_VERSION,
            keyVersion = keyVersion,
            ciphertext = ct,
        )
    }

    /**
     * Decrypt an [EncryptedTaskRecord] back into a [WireTask].
     * Uses the raw wire `client_updated_at` in AAD before any clock-skew clamping occurs.
     */
    fun decrypt(record: EncryptedTaskRecord, dek: ByteArray): WireTask {
        val meta = TaskAadMeta(
            owner = record.owner,
            taskId = record.taskId,
            clientUpdatedAt = record.clientUpdatedAt,
            encVersion = record.encVersion,
            keyVersion = record.keyVersion,
        )
        val plainBytes = E2eeCrypto.decryptTaskPayload(dek = dek, meta = meta, ciphertext = record.ciphertext)
        val payload = try {
            json.decodeFromString(EncryptedTaskPayloadV1.serializer(), plainBytes.toString(Charsets.UTF_8))
        } catch (err: Exception) {
            throw E2eeDecryptFailedException("Malformed encrypted task JSON payload", err)
        }
        if (payload.v != E2eeConstants.PAYLOAD_VERSION) {
            throw E2eeDecryptFailedException("Unsupported encrypted task payload version: ${payload.v}")
        }
        return WireTask(
            id = record.id,
            taskId = record.taskId,
            owner = record.owner,
            title = payload.title,
            description = payload.description,
            urgent = payload.urgent,
            important = payload.important,
            quadrant = payload.quadrant,
            dueDate = payload.dueDate,
            completedAt = payload.completedAt,
            lastNotificationAt = payload.lastNotificationAt,
            snoozedUntil = payload.snoozedUntil,
            savedAt = payload.savedAt,
            focusDate = payload.focusDate,
            focusRank = payload.focusRank,
            completed = payload.completed,
            recurrence = payload.recurrence,
            tags = payload.tags,
            subtasks = payload.subtasks,
            dependencies = payload.dependencies,
            notificationEnabled = payload.notificationEnabled,
            notificationSent = payload.notificationSent,
            notifyBefore = payload.notifyBefore,
            estimatedMinutes = payload.estimatedMinutes,
            timeSpent = payload.timeSpent,
            timeEntries = payload.timeEntries.map { it.toWireTimeEntry() },
            clientUpdatedAt = record.clientUpdatedAt,
            clientCreatedAt = payload.clientCreatedAt.ifEmpty { record.created },
            deviceId = record.deviceId,
            created = record.created,
            updated = record.updated,
        )
    }
}
