package com.bitchat.android.features.emergency

import com.bitchat.android.protocol.BinaryProtocol
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import org.junit.Assert.*
import org.junit.Test

class EmergencyBeaconTest {

    private val samplePeerID = "1122334455667788"
    private val responderPeerID = "8877665544332211"

    @Test
    fun `test emergency beacon with full telemetry and pubkey round trips`() {
        val samplePubKey = ByteArray(32) { (it + 1).toByte() }
        val beacon = EmergencyBeacon(
            id = "EMERGENCY-UUID-1234",
            senderPeerID = samplePeerID,
            senderNickname = "VictimAlice",
            severity = EmergencySeverity.CRITICAL_MEDICAL,
            latitude = 12.971598,
            longitude = 77.594562,
            accuracyMeters = 8.5f,
            batteryPercent = 42,
            timestamp = 1700000000000L,
            note = "Severe bleeding, trapped in elevator",
            active = true,
            sequenceNumber = 4,
            fixAgeSeconds = 18,
            signerPublicKey = samplePubKey
        )

        val encoded = beacon.encode()
        assertTrue("Encoded payload should not be empty", encoded.isNotEmpty())

        val decoded = EmergencyBeacon.decode(encoded, samplePeerID)
        assertNotNull("Decoded beacon should not be null", decoded)
        assertEquals(beacon.id, decoded!!.id)
        assertEquals(beacon.senderPeerID, decoded.senderPeerID)
        assertEquals(beacon.senderNickname, decoded.senderNickname)
        assertEquals(beacon.severity, decoded.severity)
        assertEquals(beacon.latitude!!, decoded.latitude!!, 0.00001)
        assertEquals(beacon.longitude!!, decoded.longitude!!, 0.00001)
        assertEquals(beacon.accuracyMeters!!, decoded.accuracyMeters!!, 0.01f)
        assertEquals(beacon.batteryPercent, decoded.batteryPercent)
        assertEquals(beacon.timestamp, decoded.timestamp)
        assertEquals(beacon.note, decoded.note)
        assertTrue("Beacon should be active", decoded.active)
        assertEquals(4, decoded.sequenceNumber)
        assertEquals(18, decoded.fixAgeSeconds)
        assertArrayEquals(samplePubKey, decoded.signerPublicKey)
    }

    @Test
    fun `test emergency beacon without location round trips`() {
        val beacon = EmergencyBeacon(
            id = "EMERGENCY-UUID-5678",
            senderPeerID = samplePeerID,
            senderNickname = "TrappedBob",
            severity = EmergencySeverity.TRAPPED_SEARCH_RESCUE,
            latitude = null,
            longitude = null,
            accuracyMeters = null,
            batteryPercent = 15,
            timestamp = 1700000001000L,
            note = "Basement collapsed, no GPS signal",
            active = true
        )

        val encoded = beacon.encode()
        val decoded = EmergencyBeacon.decode(encoded, samplePeerID)

        assertNotNull(decoded)
        assertNull("Latitude should be null", decoded!!.latitude)
        assertNull("Longitude should be null", decoded.longitude)
        assertNull("Accuracy should be null", decoded.accuracyMeters)
        assertEquals(15, decoded.batteryPercent)
        assertEquals(EmergencySeverity.TRAPPED_SEARCH_RESCUE, decoded.severity)
        assertEquals("Basement collapsed, no GPS signal", decoded.note)
        assertEquals(1, decoded.sequenceNumber)
        assertEquals(-1, decoded.fixAgeSeconds)
        assertNull(decoded.signerPublicKey)
    }

    @Test
    fun `test emergency beacon cancellation flag`() {
        val beacon = EmergencyBeacon(
            id = "EMERGENCY-UUID-CANCEL",
            senderPeerID = samplePeerID,
            senderNickname = "SafeCharlie",
            severity = EmergencySeverity.SUPPLIES_WATER,
            latitude = 25.1234,
            longitude = 80.5678,
            batteryPercent = 88,
            timestamp = 1700000002000L,
            note = "Rescued, all safe",
            active = false,
            sequenceNumber = 7
        )

        val encoded = beacon.encode()
        val decoded = EmergencyBeacon.decode(encoded, samplePeerID)

        assertNotNull(decoded)
        assertFalse("Beacon active flag must be false", decoded!!.active)
        assertEquals(7, decoded.sequenceNumber)
    }

    @Test
    fun `test gps staleness and low accuracy detection`() {
        val freshGps = EmergencyBeacon(
            id = "GPS-1",
            senderPeerID = samplePeerID,
            senderNickname = "Alice",
            severity = EmergencySeverity.CRITICAL_MEDICAL,
            latitude = 12.97,
            longitude = 77.59,
            accuracyMeters = 12.0f,
            fixAgeSeconds = 45
        )
        assertFalse(freshGps.isLocationStaleOrEstimated())

        val coarseGps = freshGps.copy(accuracyMeters = 85.0f)
        assertTrue(coarseGps.isLocationStaleOrEstimated())

        val staleGps = freshGps.copy(fixAgeSeconds = 600)
        assertTrue(staleGps.isLocationStaleOrEstimated())

        val noGps = freshGps.copy(latitude = null, longitude = null, fixAgeSeconds = 600)
        assertFalse(noGps.isLocationStaleOrEstimated())
    }

    @Test
    fun `test deterministic triage sorting prioritizes severity unclaimed and dying battery`() {
        val bSupplies = EmergencyBeacon(
            id = "B1", senderPeerID = "p1", senderNickname = "SuppliesLow",
            severity = EmergencySeverity.SUPPLIES_WATER, batteryPercent = 5, timestamp = 100L
        )
        val bCriticalClaimed = EmergencyBeacon(
            id = "B2", senderPeerID = "p2", senderNickname = "CritClaimed",
            severity = EmergencySeverity.CRITICAL_MEDICAL, batteryPercent = 10, timestamp = 200L
        )
        val bCriticalHighBatt = EmergencyBeacon(
            id = "B3", senderPeerID = "p3", senderNickname = "CritHighBatt",
            severity = EmergencySeverity.CRITICAL_MEDICAL, batteryPercent = 80, timestamp = 50L
        )
        val bCriticalDying = EmergencyBeacon(
            id = "B4", senderPeerID = "p4", senderNickname = "CritDying",
            severity = EmergencySeverity.CRITICAL_MEDICAL, batteryPercent = 7, timestamp = 300L
        )

        val responders = mapOf(
            "B2" to listOf(
                EmergencyAck(
                    beaconId = "B2",
                    responderPeerID = responderPeerID,
                    responderNickname = "Medic",
                    targetVictimPeerID = "p2"
                )
            )
        )

        val sorted = EmergencyBeacon.sortByTriagePriority(
            listOf(bSupplies, bCriticalClaimed, bCriticalHighBatt, bCriticalDying),
            responders
        )

        // Expected order:
        // 1. B4 (Critical, unclaimed, 7% battery)
        // 2. B3 (Critical, unclaimed, 80% battery)
        // 3. B2 (Critical, claimed -> pushed after unclaimed Criticals)
        // 4. B1 (Supplies)
        assertEquals(listOf("B4", "B3", "B2", "B1"), sorted.map { it.id })
    }

    @Test
    fun `test rssi proximity thresholds`() {
        assertEquals(RssiProximity.IMMEDIATE, RssiProximity.fromRssi(-52))
        assertEquals(RssiProximity.IMMEDIATE, RssiProximity.fromRssi(-60))
        assertEquals(RssiProximity.NEAR, RssiProximity.fromRssi(-70))
        assertEquals(RssiProximity.NEAR, RssiProximity.fromRssi(-80))
        assertEquals(RssiProximity.FAR, RssiProximity.fromRssi(-91))
        assertEquals(RssiProximity.UNKNOWN, RssiProximity.fromRssi(null))
        assertEquals(RssiProximity.UNKNOWN, RssiProximity.fromRssi(0))
    }

    @Test
    fun `test all severity categories map correctly`() {
        val severities = listOf(
            EmergencySeverity.CRITICAL_MEDICAL,
            EmergencySeverity.TRAPPED_SEARCH_RESCUE,
            EmergencySeverity.HAZARD_WARNING,
            EmergencySeverity.SUPPLIES_WATER
        )

        for (sev in severities) {
            val fromCode = EmergencySeverity.fromCode(sev.code)
            assertEquals("Severity code mapping failed for $sev", sev, fromCode)
        }
    }

    @Test
    fun `test emergency responder ack with target victim and pubkey round trips`() {
        val responderKey = ByteArray(32) { 0x5A }
        val ack = EmergencyAck(
            beaconId = "EMERGENCY-UUID-1234",
            responderPeerID = responderPeerID,
            responderNickname = "RescueMedicDan",
            responderLatitude = 12.972000,
            responderLongitude = 77.595000,
            timestamp = 1700000050000L,
            message = "En route with medical kit, 2 minutes out",
            targetVictimPeerID = samplePeerID,
            signerPublicKey = responderKey
        )

        val encoded = ack.encode()
        val decoded = EmergencyAck.decode(encoded, responderPeerID)

        assertNotNull(decoded)
        assertEquals(ack.beaconId, decoded!!.beaconId)
        assertEquals(ack.responderPeerID, decoded.responderPeerID)
        assertEquals(ack.responderNickname, decoded.responderNickname)
        assertEquals(ack.responderLatitude!!, decoded.responderLatitude!!, 0.00001)
        assertEquals(ack.responderLongitude!!, decoded.responderLongitude!!, 0.00001)
        assertEquals(ack.message, decoded.message)
        assertEquals(samplePeerID, decoded.targetVictimPeerID)
        assertArrayEquals(responderKey, decoded.signerPublicKey)
    }

    @Test
    fun `test emergency packet integration with binary protocol`() {
        val beacon = EmergencyBeacon(
            id = "EMERGENCY-UUID-PROTO",
            senderPeerID = samplePeerID,
            senderNickname = "Alice",
            severity = EmergencySeverity.HAZARD_WARNING,
            note = "Gas leak in block B",
            active = true,
            sequenceNumber = 3,
            fixAgeSeconds = 12
        )

        val payload = beacon.encode()
        val packet = BitchatPacket(
            version = 1u,
            type = MessageType.EMERGENCY_BEACON.value,
            senderID = ByteArray(8) { 0x11 },
            recipientID = SpecialRecipients.BROADCAST,
            timestamp = 1700000000000uL,
            payload = payload,
            ttl = 7u
        )

        val encodedPacket = BinaryProtocol.encode(packet)
        assertNotNull("BinaryProtocol should encode emergency packet", encodedPacket)

        val decodedPacket = BinaryProtocol.decode(encodedPacket!!)
        assertNotNull("BinaryProtocol should decode emergency packet", decodedPacket)
        assertEquals(MessageType.EMERGENCY_BEACON.value, decodedPacket!!.type)
        assertEquals(7u.toUByte(), decodedPacket.ttl)

        // Verify payload inside decoded packet unpacks to EmergencyBeacon
        val decodedBeacon = EmergencyBeacon.decode(decodedPacket.payload, samplePeerID)
        assertNotNull(decodedBeacon)
        assertEquals(EmergencySeverity.HAZARD_WARNING, decodedBeacon!!.severity)
        assertEquals("Gas leak in block B", decodedBeacon.note)
        assertEquals(3, decodedBeacon.sequenceNumber)
        assertEquals(12, decodedBeacon.fixAgeSeconds)
    }

    @Test
    fun `test crash-safe emergency persistence serialization and 24h expiry pruning`() {
        val now = 1700000100000L
        val pubKey = ByteArray(32) { 0x3C }
        val mySos = EmergencyBeacon(
            id = "MY-SOS-1",
            senderPeerID = samplePeerID,
            senderNickname = "Me",
            severity = EmergencySeverity.TRAPPED_SEARCH_RESCUE,
            batteryPercent = 18,
            timestamp = now - 60_000L,
            sequenceNumber = 3,
            signerPublicKey = pubKey
        )
        val freshVictim = EmergencyBeacon(
            id = "VICTIM-FRESH",
            senderPeerID = "2233445566778899",
            senderNickname = "FreshBob",
            severity = EmergencySeverity.CRITICAL_MEDICAL,
            latitude = 18.5204,
            longitude = 73.8567,
            batteryPercent = 12,
            timestamp = now - 120_000L
        )
        val expiredVictim = EmergencyBeacon(
            id = "VICTIM-OLD",
            senderPeerID = "3344556677889900",
            senderNickname = "OldVictim",
            severity = EmergencySeverity.CRITICAL_MEDICAL,
            timestamp = now - EmergencyPersistence.EXPIRY_WINDOW_MS - 10_000L
        )
        val ack = EmergencyAck(
            beaconId = "VICTIM-FRESH",
            responderPeerID = responderPeerID,
            responderNickname = "MedicDan",
            targetVictimPeerID = "2233445566778899"
        )

        val json = EmergencyPersistence.serializeState(
            myActiveSos = mySos,
            activeBeacons = listOf(freshVictim, expiredVictim),
            responders = mapOf("VICTIM-FRESH" to listOf(ack), "VICTIM-OLD" to listOf(ack)),
            respondedBeaconIds = setOf("VICTIM-FRESH", "VICTIM-OLD")
        )

        val restored = EmergencyPersistence.deserializeState(json, nowMs = now)
        assertNotNull(restored.myActiveSos)
        assertEquals("MY-SOS-1", restored.myActiveSos!!.id)
        assertArrayEquals(pubKey, restored.myActiveSos!!.signerPublicKey)
        assertEquals(listOf("VICTIM-FRESH"), restored.activeBeacons.map { it.id })
        assertTrue(restored.responders.containsKey("VICTIM-FRESH"))
        assertFalse(restored.responders.containsKey("VICTIM-OLD"))
        assertEquals(setOf("VICTIM-FRESH"), restored.respondedBeaconIds)
    }

    @Test
    fun `test triage csv exporter escapes quotes commas and sorts by priority`() {
        val lowUrgency = EmergencyBeacon(
            id = "B-SUP",
            senderPeerID = "p1",
            senderNickname = "Charlie",
            severity = EmergencySeverity.SUPPLIES_WATER,
            batteryPercent = 55,
            timestamp = 1700000000000L,
            note = "Need water"
        )
        val critical = EmergencyBeacon(
            id = "B-CRIT",
            senderPeerID = "p2",
            senderNickname = "Alice",
            severity = EmergencySeverity.CRITICAL_MEDICAL,
            latitude = 12.971598,
            longitude = 77.594562,
            accuracyMeters = 10.0f,
            batteryPercent = 9,
            timestamp = 1700000005000L,
            note = "Floor 2, Room \"B\", severe trauma"
        )

        val csv = TriageCsvExporter.buildCsv(
            beacons = listOf(lowUrgency, critical),
            responders = mapOf(
                "B-SUP" to listOf(
                    EmergencyAck(
                        beaconId = "B-SUP",
                        responderPeerID = responderPeerID,
                        responderNickname = "MedicDan"
                    )
                )
            )
        )

        val lines = csv.trim().lines()
        assertEquals(3, lines.size)
        assertTrue(lines[0].startsWith("BeaconID,VictimNickname,PeerID,Severity,Status"))
        // Critical unclaimed comes first, note with commas and quotes properly RFC-4180 escaped
        assertTrue(lines[1].startsWith("B-CRIT,Alice,p2,Critical Medical,UNCLAIMED"))
        assertTrue(lines[1].contains("\"Floor 2, Room \"\"B\"\", severe trauma\""))
        assertTrue(lines[2].startsWith("B-SUP,Charlie,p1,Supplies / Safe,CLAIMED,MedicDan"))
    }
}
