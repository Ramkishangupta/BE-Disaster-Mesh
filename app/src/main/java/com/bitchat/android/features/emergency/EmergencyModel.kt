package com.bitchat.android.features.emergency

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Triage severity categories for emergency disaster mesh beacons.
 */
enum class EmergencySeverity(val code: Byte, val title: String, val description: String, val rank: Int) {
    CRITICAL_MEDICAL(0x01.toByte(), "Critical Medical", "Severe trauma, injury, or medical crisis requiring immediate care", 0),
    TRAPPED_SEARCH_RESCUE(0x02.toByte(), "Trapped / Rescue", "Trapped under debris, in vehicle, flood, or structure", 1),
    HAZARD_WARNING(0x03.toByte(), "Hazard / Danger", "Fire, gas leak, hazardous material, or imminent danger", 2),
    SUPPLIES_WATER(0x04.toByte(), "Supplies / Safe", "Safe but stranded, need food, clean water, or shelter", 3);

    companion object {
        fun fromCode(code: Byte): EmergencySeverity {
            return entries.firstOrNull { it.code == code } ?: CRITICAL_MEDICAL
        }
    }
}

/**
 * Physical BLE proximity classification when GPS is unavailable or indoor.
 */
enum class RssiProximity(val label: String) {
    IMMEDIATE("Immediate (<5m)"),
    NEAR("Near (5-20m)"),
    FAR("Far (>20m)"),
    UNKNOWN("Out of direct range");

    companion object {
        fun fromRssi(rssi: Int?): RssiProximity {
            if (rssi == null || rssi == 0) return UNKNOWN
            return when {
                rssi >= -60 -> IMMEDIATE
                rssi >= -80 -> NEAR
                else -> FAR
            }
        }
    }
}

/**
 * Offline Disaster SOS Beacon payload transmitted across multi-hop Bluetooth LE mesh.
 */
data class EmergencyBeacon(
    val id: String = UUID.randomUUID().toString().uppercase(),
    val senderPeerID: String,
    val senderNickname: String,
    val severity: EmergencySeverity,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracyMeters: Float? = null,
    val batteryPercent: Int = -1,
    val timestamp: Long = System.currentTimeMillis(),
    val note: String = "",
    val active: Boolean = true,
    val sequenceNumber: Int = 1,
    val fixAgeSeconds: Int = -1,
    val signerPublicKey: ByteArray? = null
) {
    /**
     * Returns true if GPS coordinates are absent, low-precision (>50m), or stale (>5 minutes old).
     */
    fun isLocationStaleOrEstimated(): Boolean {
        if (latitude == null || longitude == null) return false
        if (accuracyMeters != null && accuracyMeters > 50f) return true
        if (fixAgeSeconds > 300) return true
        return false
    }

    fun encode(): ByteArray {
        val idBytes = id.toByteArray(Charsets.UTF_8).take(64).toByteArray()
        val nickBytes = senderNickname.toByteArray(Charsets.UTF_8).take(64).toByteArray()
        val noteBytes = note.toByteArray(Charsets.UTF_8).take(512).toByteArray()

        val hasLocation = latitude != null && longitude != null
        val hasV2Telemetry = true
        val hasPubKey = signerPublicKey != null && signerPublicKey.isNotEmpty()

        var flags: Byte = 0
        if (hasLocation) flags = (flags.toInt() or 0x01).toByte()
        if (active) flags = (flags.toInt() or 0x02).toByte()
        if (accuracyMeters != null) flags = (flags.toInt() or 0x04).toByte()
        if (hasV2Telemetry) flags = (flags.toInt() or 0x08).toByte()
        if (hasPubKey) flags = (flags.toInt() or 0x10).toByte()

        val pubKeyLen = if (hasPubKey) minOf(signerPublicKey!!.size, 64) else 0
        val capacity = 1 + 1 + 1 + 8 + 1 + idBytes.size + 1 + nickBytes.size + 2 + noteBytes.size +
                (if (hasLocation) 16 else 0) +
                (if (accuracyMeters != null) 4 else 0) +
                4 + // sequenceNumber (2B) + fixAgeSeconds (2B)
                (if (hasPubKey) 1 + pubKeyLen else 0)

        val buffer = ByteBuffer.allocate(capacity).apply { order(ByteOrder.BIG_ENDIAN) }

        buffer.put(flags)
        buffer.put(severity.code)
        buffer.put(batteryPercent.coerceIn(-1, 100).toByte())
        buffer.putLong(timestamp)

        buffer.put(idBytes.size.toByte())
        buffer.put(idBytes)

        buffer.put(nickBytes.size.toByte())
        buffer.put(nickBytes)

        buffer.putShort(noteBytes.size.toShort())
        buffer.put(noteBytes)

        if (hasLocation) {
            buffer.putDouble(latitude!!)
            buffer.putDouble(longitude!!)
        }
        if (accuracyMeters != null) {
            buffer.putFloat(accuracyMeters)
        }

        // V2 Telemetry (sequence counter + GPS fix age)
        buffer.putShort(sequenceNumber.coerceIn(0, 65535).toShort())
        buffer.putShort(fixAgeSeconds.coerceIn(-1, 32767).toShort())

        // Embedded Ed25519 public key for offline stranger verification
        if (hasPubKey) {
            buffer.put(pubKeyLen.toByte())
            buffer.put(signerPublicKey!!, 0, pubKeyLen)
        }

        return buffer.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmergencyBeacon) return false
        return id == other.id &&
            senderPeerID == other.senderPeerID &&
            senderNickname == other.senderNickname &&
            severity == other.severity &&
            latitude == other.latitude &&
            longitude == other.longitude &&
            accuracyMeters == other.accuracyMeters &&
            batteryPercent == other.batteryPercent &&
            timestamp == other.timestamp &&
            note == other.note &&
            active == other.active &&
            sequenceNumber == other.sequenceNumber &&
            fixAgeSeconds == other.fixAgeSeconds &&
            (signerPublicKey contentEquals other.signerPublicKey)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + senderPeerID.hashCode()
        result = 31 * result + severity.hashCode()
        result = 31 * result + timestamp.hashCode()
        result = 31 * result + sequenceNumber
        result = 31 * result + (signerPublicKey?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        /**
         * Deterministic triage priority sort:
         * 1. Severity rank (Critical Medical > Trapped > Hazard > Supplies)
         * 2. Unclaimed beacons first (no responder ACK yet)
         * 3. Lowest remaining battery percentage first (unknown treated last)
         * 4. Longest waiting victim first (oldest timestamp)
         */
        fun sortByTriagePriority(
            beacons: List<EmergencyBeacon>,
            respondersByBeacon: Map<String, List<EmergencyAck>>
        ): List<EmergencyBeacon> {
            return beacons.sortedWith(
                compareBy<EmergencyBeacon> { it.severity.rank }
                    .thenBy { if ((respondersByBeacon[it.id]?.isNotEmpty()) == true) 1 else 0 }
                    .thenBy { if (it.batteryPercent in 0..100) it.batteryPercent else 101 }
                    .thenBy { it.timestamp }
            )
        }

        fun decode(bytes: ByteArray, senderPeerID: String): EmergencyBeacon? {
            return try {
                if (bytes.size < 13) return null
                val buffer = ByteBuffer.wrap(bytes).apply { order(ByteOrder.BIG_ENDIAN) }

                val flags = buffer.get()
                val hasLocation = (flags.toInt() and 0x01) != 0
                val active = (flags.toInt() and 0x02) != 0
                val hasAccuracy = (flags.toInt() and 0x04) != 0
                val hasV2Telemetry = (flags.toInt() and 0x08) != 0
                val hasPubKey = (flags.toInt() and 0x10) != 0

                val severity = EmergencySeverity.fromCode(buffer.get())
                val batteryPercent = buffer.get().toInt()
                val timestamp = buffer.getLong()

                val idLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < idLen) return null
                val idBytes = ByteArray(idLen)
                buffer.get(idBytes)
                val id = String(idBytes, Charsets.UTF_8)

                val nickLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < nickLen) return null
                val nickBytes = ByteArray(nickLen)
                buffer.get(nickBytes)
                val senderNickname = String(nickBytes, Charsets.UTF_8)

                val noteLen = buffer.getShort().toInt() and 0xFFFF
                if (buffer.remaining() < noteLen) return null
                val noteBytes = ByteArray(noteLen)
                buffer.get(noteBytes)
                val note = String(noteBytes, Charsets.UTF_8)

                var lat: Double? = null
                var lon: Double? = null
                if (hasLocation && buffer.remaining() >= 16) {
                    lat = buffer.getDouble()
                    lon = buffer.getDouble()
                }

                var accuracy: Float? = null
                if (hasAccuracy && buffer.remaining() >= 4) {
                    accuracy = buffer.getFloat()
                }

                var seqNum = 1
                var fixAge = -1
                if (hasV2Telemetry && buffer.remaining() >= 4) {
                    seqNum = buffer.getShort().toInt() and 0xFFFF
                    fixAge = buffer.getShort().toInt()
                }

                var pubKey: ByteArray? = null
                if (hasPubKey && buffer.remaining() >= 1) {
                    val keyLen = buffer.get().toInt() and 0xFF
                    if (keyLen > 0 && buffer.remaining() >= keyLen) {
                        pubKey = ByteArray(keyLen)
                        buffer.get(pubKey)
                    }
                }

                EmergencyBeacon(
                    id = id,
                    senderPeerID = senderPeerID,
                    senderNickname = senderNickname,
                    severity = severity,
                    latitude = lat,
                    longitude = lon,
                    accuracyMeters = accuracy,
                    batteryPercent = batteryPercent,
                    timestamp = timestamp,
                    note = note,
                    active = active,
                    sequenceNumber = seqNum,
                    fixAgeSeconds = fixAge,
                    signerPublicKey = pubKey
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}

/**
 * Responder acknowledgment packet confirming that help/relief is on the way.
 * Broadcast mesh-wide with [targetVictimPeerID] so other responders see claimed status.
 */
data class EmergencyAck(
    val beaconId: String,
    val responderPeerID: String,
    val responderNickname: String,
    val responderLatitude: Double? = null,
    val responderLongitude: Double? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val message: String = "Help is on the way!",
    val targetVictimPeerID: String = "",
    val signerPublicKey: ByteArray? = null
) {
    fun encode(): ByteArray {
        val beaconIdBytes = beaconId.toByteArray(Charsets.UTF_8).take(64).toByteArray()
        val nickBytes = responderNickname.toByteArray(Charsets.UTF_8).take(64).toByteArray()
        val msgBytes = message.toByteArray(Charsets.UTF_8).take(256).toByteArray()
        val targetBytes = targetVictimPeerID.toByteArray(Charsets.UTF_8).take(64).toByteArray()

        val hasLocation = responderLatitude != null && responderLongitude != null
        val hasTargetVictim = targetBytes.isNotEmpty()
        val hasPubKey = signerPublicKey != null && signerPublicKey.isNotEmpty()

        var flags: Byte = 0
        if (hasLocation) flags = (flags.toInt() or 0x01).toByte()
        if (hasTargetVictim) flags = (flags.toInt() or 0x02).toByte()
        if (hasPubKey) flags = (flags.toInt() or 0x04).toByte()

        val pubKeyLen = if (hasPubKey) minOf(signerPublicKey!!.size, 64) else 0
        val capacity = 1 + 8 + 1 + beaconIdBytes.size + 1 + nickBytes.size + 2 + msgBytes.size +
                (if (hasLocation) 16 else 0) +
                (if (hasTargetVictim) 1 + targetBytes.size else 0) +
                (if (hasPubKey) 1 + pubKeyLen else 0)

        val buffer = ByteBuffer.allocate(capacity).apply { order(ByteOrder.BIG_ENDIAN) }

        buffer.put(flags)
        buffer.putLong(timestamp)

        buffer.put(beaconIdBytes.size.toByte())
        buffer.put(beaconIdBytes)

        buffer.put(nickBytes.size.toByte())
        buffer.put(nickBytes)

        buffer.putShort(msgBytes.size.toShort())
        buffer.put(msgBytes)

        if (hasLocation) {
            buffer.putDouble(responderLatitude!!)
            buffer.putDouble(responderLongitude!!)
        }

        if (hasTargetVictim) {
            buffer.put(targetBytes.size.toByte())
            buffer.put(targetBytes)
        }

        if (hasPubKey) {
            buffer.put(pubKeyLen.toByte())
            buffer.put(signerPublicKey!!, 0, pubKeyLen)
        }

        return buffer.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmergencyAck) return false
        return beaconId == other.beaconId &&
            responderPeerID == other.responderPeerID &&
            responderNickname == other.responderNickname &&
            responderLatitude == other.responderLatitude &&
            responderLongitude == other.responderLongitude &&
            timestamp == other.timestamp &&
            message == other.message &&
            targetVictimPeerID == other.targetVictimPeerID &&
            (signerPublicKey contentEquals other.signerPublicKey)
    }

    override fun hashCode(): Int {
        var result = beaconId.hashCode()
        result = 31 * result + responderPeerID.hashCode()
        result = 31 * result + timestamp.hashCode()
        result = 31 * result + targetVictimPeerID.hashCode()
        result = 31 * result + (signerPublicKey?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        fun decode(bytes: ByteArray, responderPeerID: String): EmergencyAck? {
            return try {
                if (bytes.size < 11) return null
                val buffer = ByteBuffer.wrap(bytes).apply { order(ByteOrder.BIG_ENDIAN) }

                val flags = buffer.get()
                val hasLocation = (flags.toInt() and 0x01) != 0
                val hasTargetVictim = (flags.toInt() and 0x02) != 0
                val hasPubKey = (flags.toInt() and 0x04) != 0
                val timestamp = buffer.getLong()

                val beaconIdLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < beaconIdLen) return null
                val beaconIdBytes = ByteArray(beaconIdLen)
                buffer.get(beaconIdBytes)
                val beaconId = String(beaconIdBytes, Charsets.UTF_8)

                val nickLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < nickLen) return null
                val nickBytes = ByteArray(nickLen)
                buffer.get(nickBytes)
                val responderNickname = String(nickBytes, Charsets.UTF_8)

                val msgLen = buffer.getShort().toInt() and 0xFFFF
                if (buffer.remaining() < msgLen) return null
                val msgBytes = ByteArray(msgLen)
                buffer.get(msgBytes)
                val message = String(msgBytes, Charsets.UTF_8)

                var lat: Double? = null
                var lon: Double? = null
                if (hasLocation && buffer.remaining() >= 16) {
                    lat = buffer.getDouble()
                    lon = buffer.getDouble()
                }

                var targetVictim = ""
                if (hasTargetVictim && buffer.remaining() >= 1) {
                    val tLen = buffer.get().toInt() and 0xFF
                    if (buffer.remaining() >= tLen) {
                        val tBytes = ByteArray(tLen)
                        buffer.get(tBytes)
                        targetVictim = String(tBytes, Charsets.UTF_8)
                    }
                }

                var pubKey: ByteArray? = null
                if (hasPubKey && buffer.remaining() >= 1) {
                    val keyLen = buffer.get().toInt() and 0xFF
                    if (keyLen > 0 && buffer.remaining() >= keyLen) {
                        pubKey = ByteArray(keyLen)
                        buffer.get(pubKey)
                    }
                }

                EmergencyAck(
                    beaconId = beaconId,
                    responderPeerID = responderPeerID,
                    responderNickname = responderNickname,
                    responderLatitude = lat,
                    responderLongitude = lon,
                    timestamp = timestamp,
                    message = message,
                    targetVictimPeerID = targetVictim,
                    signerPublicKey = pubKey
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
