package com.bitchat.android.features.emergency

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Crash-safe offline persistence for disaster SOS beacons and triage records.
 * Uses Gson JSON serialization so SOS state and casualty logs survive app kills and reboots.
 */
object EmergencyPersistence {

    private const val TAG = "EmergencyPersistence"
    private const val PREFS_NAME = "bitchat_emergency_state"
    private const val KEY_STATE_JSON = "emergency_snapshot_v1"
    const val EXPIRY_WINDOW_MS = 24L * 60L * 60L * 1000L // 24 hours

    private val gson = Gson()

    data class RestoredState(
        val myActiveSos: EmergencyBeacon? = null,
        val activeBeacons: List<EmergencyBeacon> = emptyList(),
        val responders: Map<String, List<EmergencyAck>> = emptyMap(),
        val respondedBeaconIds: Set<String> = emptySet()
    )

    private data class SnapshotDto(
        val myActiveSos: BeaconDto? = null,
        val activeBeacons: List<BeaconDto> = emptyList(),
        val responders: Map<String, List<AckDto>> = emptyMap(),
        val respondedBeaconIds: List<String> = emptyList()
    )

    private data class BeaconDto(
        val id: String,
        val senderPeerID: String,
        val senderNickname: String,
        val severityCode: Int,
        val latitude: Double? = null,
        val longitude: Double? = null,
        val accuracyMeters: Float? = null,
        val batteryPercent: Int = -1,
        val timestamp: Long = 0L,
        val note: String = "",
        val active: Boolean = true,
        val sequenceNumber: Int = 1,
        val fixAgeSeconds: Int = -1,
        val signerPublicKeyHex: String? = null
    )

    private data class AckDto(
        val beaconId: String,
        val responderPeerID: String,
        val responderNickname: String,
        val responderLatitude: Double? = null,
        val responderLongitude: Double? = null,
        val timestamp: Long = 0L,
        val message: String = "Help is on the way!",
        val targetVictimPeerID: String = "",
        val signerPublicKeyHex: String? = null
    )

    fun saveState(
        context: Context,
        myActiveSos: EmergencyBeacon?,
        activeBeacons: List<EmergencyBeacon>,
        responders: Map<String, List<EmergencyAck>>,
        respondedBeaconIds: Set<String>
    ) {
        try {
            val json = serializeState(myActiveSos, activeBeacons, responders, respondedBeaconIds)
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_STATE_JSON, json)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist emergency state: ${e.message}")
        }
    }

    fun loadState(context: Context, nowMs: Long = System.currentTimeMillis()): RestoredState {
        return try {
            val raw = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_STATE_JSON, null) ?: return RestoredState()
            deserializeState(raw, nowMs)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore emergency state: ${e.message}")
            RestoredState()
        }
    }

    fun clearState(context: Context) {
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_STATE_JSON)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear emergency state: ${e.message}")
        }
    }

    internal fun serializeState(
        myActiveSos: EmergencyBeacon?,
        activeBeacons: List<EmergencyBeacon>,
        responders: Map<String, List<EmergencyAck>>,
        respondedBeaconIds: Set<String>
    ): String {
        val dto = SnapshotDto(
            myActiveSos = myActiveSos?.toDto(),
            activeBeacons = activeBeacons.map { it.toDto() },
            responders = responders.mapValues { (_, list) -> list.map { it.toDto() } },
            respondedBeaconIds = respondedBeaconIds.toList()
        )
        return gson.toJson(dto)
    }

    internal fun deserializeState(jsonStr: String, nowMs: Long = System.currentTimeMillis()): RestoredState {
        return try {
            val type = object : TypeToken<SnapshotDto>() {}.type
            val dto: SnapshotDto = gson.fromJson(jsonStr, type) ?: return RestoredState()

            val mySos = dto.myActiveSos?.toModel()?.takeIf {
                it.active && (nowMs - it.timestamp <= EXPIRY_WINDOW_MS)
            }

            val beacons = dto.activeBeacons.mapNotNull { it.toModel() }.filter {
                it.active && (nowMs - it.timestamp <= EXPIRY_WINDOW_MS)
            }

            val validIds = beacons.map { it.id }.toMutableSet()
            if (mySos != null) validIds.add(mySos.id)

            val responders = dto.responders
                .filterKeys { it in validIds }
                .mapValues { (_, list) -> list.mapNotNull { it.toModel() } }
                .filterValues { it.isNotEmpty() }

            val respondedIds = dto.respondedBeaconIds.filter { it in validIds }.toSet()

            RestoredState(
                myActiveSos = mySos,
                activeBeacons = EmergencyBeacon.sortByTriagePriority(beacons, responders),
                responders = responders,
                respondedBeaconIds = respondedIds
            )
        } catch (_: Exception) {
            RestoredState()
        }
    }

    private fun EmergencyBeacon.toDto() = BeaconDto(
        id = id,
        senderPeerID = senderPeerID,
        senderNickname = senderNickname,
        severityCode = severity.code.toInt(),
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = accuracyMeters,
        batteryPercent = batteryPercent,
        timestamp = timestamp,
        note = note,
        active = active,
        sequenceNumber = sequenceNumber,
        fixAgeSeconds = fixAgeSeconds,
        signerPublicKeyHex = signerPublicKey?.toHex()
    )

    private fun BeaconDto.toModel(): EmergencyBeacon? {
        if (id.isBlank() || senderPeerID.isBlank()) return null
        return EmergencyBeacon(
            id = id,
            senderPeerID = senderPeerID,
            senderNickname = senderNickname,
            severity = EmergencySeverity.fromCode(severityCode.toByte()),
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = accuracyMeters,
            batteryPercent = batteryPercent,
            timestamp = timestamp,
            note = note,
            active = active,
            sequenceNumber = sequenceNumber,
            fixAgeSeconds = fixAgeSeconds,
            signerPublicKey = signerPublicKeyHex?.fromHex()
        )
    }

    private fun EmergencyAck.toDto() = AckDto(
        beaconId = beaconId,
        responderPeerID = responderPeerID,
        responderNickname = responderNickname,
        responderLatitude = responderLatitude,
        responderLongitude = responderLongitude,
        timestamp = timestamp,
        message = message,
        targetVictimPeerID = targetVictimPeerID,
        signerPublicKeyHex = signerPublicKey?.toHex()
    )

    private fun AckDto.toModel(): EmergencyAck? {
        if (beaconId.isBlank() || responderPeerID.isBlank()) return null
        return EmergencyAck(
            beaconId = beaconId,
            responderPeerID = responderPeerID,
            responderNickname = responderNickname,
            responderLatitude = responderLatitude,
            responderLongitude = responderLongitude,
            timestamp = timestamp,
            message = message,
            targetVictimPeerID = targetVictimPeerID,
            signerPublicKey = signerPublicKeyHex?.fromHex()
        )
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray? {
        if (length % 2 != 0 || isEmpty()) return null
        return try {
            ByteArray(length / 2) { i ->
                substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }
}
