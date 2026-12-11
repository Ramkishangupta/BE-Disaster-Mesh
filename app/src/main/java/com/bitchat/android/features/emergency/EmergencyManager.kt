package com.bitchat.android.features.emergency

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.bitchat.android.geohash.SystemLocationProvider
import com.bitchat.android.mesh.BluetoothMeshService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages disaster SOS beacons, active distress states, telemetry gathering,
 * crash-safe persistence, periodic mesh re-broadcasting, physical torch/whistle alerts,
 * triage priority sorting, and responder acknowledgments.
 */
class EmergencyManager private constructor() {

    companion object {
        private const val TAG = "EmergencyManager"
        private const val REBROADCAST_INTERVAL_MS = 20_000L
        val shared by lazy { EmergencyManager() }

        // Morse code pattern for S-O-S: ... --- ...
        private val SOS_VIBRATION_PATTERN = longArrayOf(
            0,
            150, 100, 150, 100, 150, // S (...)
            200,
            400, 100, 400, 100, 400, // O (---)
            200,
            150, 100, 150, 100, 150  // S (...)
        )

        // Two solid pulses when responder arrives/acknowledges
        private val ACK_VIBRATION_PATTERN = longArrayOf(0, 300, 150, 500)
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var periodicBroadcastJob: Job? = null
    @Volatile
    private var initialized = false

    private val _activeBeacons = MutableStateFlow<List<EmergencyBeacon>>(emptyList())
    val activeBeacons: StateFlow<List<EmergencyBeacon>> = _activeBeacons.asStateFlow()

    private val _myActiveSos = MutableStateFlow<EmergencyBeacon?>(null)
    val myActiveSos: StateFlow<EmergencyBeacon?> = _myActiveSos.asStateFlow()

    private val _responders = MutableStateFlow<Map<String, List<EmergencyAck>>>(emptyMap())
    val responders: StateFlow<Map<String, List<EmergencyAck>>> = _responders.asStateFlow()

    private val _respondedBeaconIds = MutableStateFlow<Set<String>>(emptySet())
    val respondedBeaconIds: StateFlow<Set<String>> = _respondedBeaconIds.asStateFlow()

    // Track highest monotonic sequence number seen per sender+beacon to eliminate stale replays
    private val highestSeqByBeacon = ConcurrentHashMap<String, Int>()
    private val alertedBeaconIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * Restore persisted SOS & triage records on app startup.
     */
    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        val restored = EmergencyPersistence.loadState(context)
        _myActiveSos.value = restored.myActiveSos
        _responders.value = restored.responders
        _respondedBeaconIds.value = restored.respondedBeaconIds
        _activeBeacons.value = restored.activeBeacons

        restored.activeBeacons.forEach { b ->
            highestSeqByBeacon["${b.senderPeerID}:${b.id}"] = b.sequenceNumber
            alertedBeaconIds.add(b.id)
        }
        Log.i(
            TAG,
            "Restored emergency state: myActiveSos=${restored.myActiveSos != null}, activeBeacons=${restored.activeBeacons.size}"
        )
    }

    /**
     * If an active SOS survived an app kill/restart, automatically resume mesh broadcasting
     * and SOS Power Override once BluetoothMeshService is available.
     */
    fun resumeActiveSosIfNeeded(context: Context, meshService: BluetoothMeshService?) {
        initialize(context)
        val active = _myActiveSos.value ?: return
        if (!active.active || meshService == null) return
        if (periodicBroadcastJob?.isActive == true) return

        Log.w(TAG, "🔄 Resuming persisted active SOS broadcast: ${active.id} (seq=${active.sequenceNumber})")
        meshService.setSosEmergencyActive(true)
        meshService.broadcastEmergencyBeacon(active)
        startPeriodicRebroadcast(context.applicationContext, meshService)
    }

    /**
     * Broadcast an emergency distress beacon across the Bluetooth LE mesh.
     * Activates SOS Power Override, optional physical alerts (Morse Torch / 3.5 kHz Whistle),
     * and refreshes telemetry periodically every 20s.
     */
    fun broadcastSos(
        context: Context,
        meshService: BluetoothMeshService?,
        myNickname: String,
        severity: EmergencySeverity,
        note: String,
        enableTorchStrobe: Boolean = false,
        enableRescueWhistle: Boolean = false,
        onComplete: (EmergencyBeacon) -> Unit = {}
    ) {
        initialize(context)
        val appContext = context.applicationContext
        val myPeerID = meshService?.myPeerID ?: "unknown"
        val batteryPct = getBatteryPercentage(appContext)
        val locationProvider = SystemLocationProvider(appContext)

        // Enable SOS power override immediately so dying phones don't shrink RF range
        meshService?.setSosEmergencyActive(true)

        if (enableTorchStrobe) {
            SosPhysicalAlertEngine.startTorchStrobe(appContext)
        } else {
            SosPhysicalAlertEngine.stopTorchStrobe(appContext)
        }
        if (enableRescueWhistle) {
            SosPhysicalAlertEngine.startRescueWhistle()
        } else {
            SosPhysicalAlertEngine.stopRescueWhistle()
        }

        locationProvider.getLastKnownLocation { location ->
            val now = System.currentTimeMillis()
            val fixAgeSec = computeFixAgeSeconds(location, now)
            val beacon = EmergencyBeacon(
                senderPeerID = myPeerID,
                senderNickname = myNickname,
                severity = severity,
                latitude = location?.latitude,
                longitude = location?.longitude,
                accuracyMeters = location?.accuracy,
                batteryPercent = batteryPct,
                timestamp = now,
                note = note.trim(),
                active = true,
                sequenceNumber = 1,
                fixAgeSeconds = fixAgeSec
            )

            _myActiveSos.value = beacon
            persistState(appContext)
            Log.i(TAG, "🚨 Broadcasting SOS Beacon #1: severity=${severity.title}, battery=$batteryPct%, loc=${location?.latitude},${location?.longitude}, age=${fixAgeSec}s")

            meshService?.broadcastEmergencyBeacon(beacon)
            startPeriodicRebroadcast(appContext, meshService)

            // Trigger immediate local SOS Morse vibration pattern
            triggerVibration(appContext, SOS_VIBRATION_PATTERN)
            onComplete(beacon)
        }
    }

    private fun startPeriodicRebroadcast(appContext: Context, meshService: BluetoothMeshService?) {
        val locationProvider = SystemLocationProvider(appContext)
        periodicBroadcastJob?.cancel()
        periodicBroadcastJob = scope.launch {
            while (isActive && _myActiveSos.value?.active == true) {
                delay(REBROADCAST_INTERVAL_MS)
                val currentSos = _myActiveSos.value ?: break
                if (!currentSos.active) break

                locationProvider.getLastKnownLocation { refreshedLoc ->
                    val activeNow = _myActiveSos.value ?: return@getLastKnownLocation
                    if (!activeNow.active) return@getLastKnownLocation

                    val cycleNow = System.currentTimeMillis()
                    val updatedBeacon = activeNow.copy(
                        latitude = refreshedLoc?.latitude ?: activeNow.latitude,
                        longitude = refreshedLoc?.longitude ?: activeNow.longitude,
                        accuracyMeters = refreshedLoc?.accuracy ?: activeNow.accuracyMeters,
                        batteryPercent = getBatteryPercentage(appContext),
                        timestamp = cycleNow,
                        sequenceNumber = activeNow.sequenceNumber + 1,
                        fixAgeSeconds = computeFixAgeSeconds(refreshedLoc, cycleNow)
                    )
                    _myActiveSos.value = updatedBeacon
                    persistState(appContext)
                    Log.d(TAG, "Re-broadcasting SOS beacon seq=${updatedBeacon.sequenceNumber}, batt=${updatedBeacon.batteryPercent}%")
                    meshService?.broadcastEmergencyBeacon(updatedBeacon)
                }
            }
        }
    }

    /**
     * Cancel an active emergency distress broadcast (mark "I am Safe") and stop physical alerts.
     */
    fun cancelSos(context: Context, meshService: BluetoothMeshService?, myNickname: String) {
        val appContext = context.applicationContext
        val current = _myActiveSos.value
        periodicBroadcastJob?.cancel()
        periodicBroadcastJob = null
        SosPhysicalAlertEngine.stopAll(appContext)
        meshService?.setSosEmergencyActive(false)

        if (current == null) {
            persistState(appContext)
            return
        }

        val cancelBeacon = current.copy(
            active = false,
            timestamp = System.currentTimeMillis(),
            sequenceNumber = current.sequenceNumber + 1,
            note = "Distress resolved - I am safe"
        )

        _myActiveSos.value = null
        persistState(appContext)
        meshService?.broadcastEmergencyBeacon(cancelBeacon)
        Log.i(TAG, "✅ Emergency beacon cancelled: ${cancelBeacon.id} (seq=${cancelBeacon.sequenceNumber})")
    }

    /**
     * Clear all emergency data (used on panic wipe).
     */
    fun clearAllData(context: Context) {
        periodicBroadcastJob?.cancel()
        periodicBroadcastJob = null
        SosPhysicalAlertEngine.stopAll(context)
        _myActiveSos.value = null
        _activeBeacons.value = emptyList()
        _responders.value = emptyMap()
        _respondedBeaconIds.value = emptySet()
        highestSeqByBeacon.clear()
        alertedBeaconIds.clear()
        EmergencyPersistence.clearState(context)
    }

    /**
     * Broadcast responder acknowledgment packet across mesh so both victim and peer responders see it.
     */
    fun respondToEmergency(
        context: Context,
        meshService: BluetoothMeshService?,
        beacon: EmergencyBeacon,
        myNickname: String,
        message: String = "Help is on the way!"
    ) {
        val appContext = context.applicationContext
        val myPeerID = meshService?.myPeerID ?: return
        val locationProvider = SystemLocationProvider(appContext)

        locationProvider.getLastKnownLocation { location ->
            val ack = EmergencyAck(
                beaconId = beacon.id,
                responderPeerID = myPeerID,
                responderNickname = myNickname,
                responderLatitude = location?.latitude,
                responderLongitude = location?.longitude,
                timestamp = System.currentTimeMillis(),
                message = message,
                targetVictimPeerID = beacon.senderPeerID
            )

            meshService.sendEmergencyAck(ack, beacon.senderPeerID)

            // Track locally in both responded set and responder list for immediate UI update
            val updated = _respondedBeaconIds.value.toMutableSet()
            updated.add(beacon.id)
            _respondedBeaconIds.value = updated

            val map = _responders.value.toMutableMap()
            val list = map[beacon.id]?.toMutableList() ?: mutableListOf()
            if (list.none { it.responderPeerID == myPeerID }) {
                list.add(ack)
                map[beacon.id] = list
                _responders.value = map
                _activeBeacons.value = EmergencyBeacon.sortByTriagePriority(_activeBeacons.value, map)
            }
            persistState(appContext)

            Log.i(TAG, "🤝 Responded to beacon ${beacon.id} sent by ${beacon.senderNickname}")
        }
    }

    /**
     * Ingest an incoming emergency beacon from the mesh network.
     * Returns true ONLY if this is a brand-new active emergency requiring heads-up notification & vibration,
     * and false for periodic telemetry updates / stale replays / resolutions.
     */
    fun handleIncomingBeacon(context: Context, beacon: EmergencyBeacon, myPeerID: String): Boolean {
        initialize(context)
        if (beacon.senderPeerID == myPeerID) return false

        val dedupKey = "${beacon.senderPeerID}:${beacon.id}"
        val prevSeq = highestSeqByBeacon[dedupKey] ?: 0

        // Reject out-of-order / duplicate sequence numbers (unless it's a cancellation transitioning active->false)
        if (beacon.active && beacon.sequenceNumber <= prevSeq) {
            return false
        }
        highestSeqByBeacon[dedupKey] = maxOf(prevSeq, beacon.sequenceNumber)

        if (!beacon.active) {
            _activeBeacons.value = _activeBeacons.value.filter { it.id != beacon.id }
            alertedBeaconIds.remove(beacon.id)
            persistState(context)
            Log.i(TAG, "🟢 Emergency resolved for ${beacon.senderNickname}")
            return false
        }

        // Upsert beacon and re-sort deterministically by triage priority
        val currentList = _activeBeacons.value.filter { it.id != beacon.id }.toMutableList()
        currentList.add(beacon)
        _activeBeacons.value = EmergencyBeacon.sortByTriagePriority(currentList, _responders.value)
        persistState(context)

        val isFirstSighting = alertedBeaconIds.add(beacon.id)
        if (isFirstSighting) {
            Log.w(TAG, "🚨 NEW DISTRESS ALERT: ${beacon.severity.title} from ${beacon.senderNickname} (${beacon.batteryPercent}% batt, seq=${beacon.sequenceNumber})")
            triggerVibration(context, SOS_VIBRATION_PATTERN)
        } else {
            Log.d(TAG, "🔄 Updated distress beacon ${beacon.id} (seq=${beacon.sequenceNumber}, batt=${beacon.batteryPercent}%)")
        }
        return isFirstSighting
    }

    /**
     * Ingest incoming broadcast responder acknowledgment (updates responder de-confliction & victim feedback).
     */
    fun handleIncomingAck(context: Context, ack: EmergencyAck, myPeerID: String = "") {
        initialize(context)
        val map = _responders.value.toMutableMap()
        val list = map[ack.beaconId]?.toMutableList() ?: mutableListOf()
        if (list.none { it.responderPeerID == ack.responderPeerID }) {
            list.add(ack)
            map[ack.beaconId] = list
            _responders.value = map

            // Re-sort active triage queue so claimed victims move below unclaimed ones of same severity
            _activeBeacons.value = EmergencyBeacon.sortByTriagePriority(_activeBeacons.value, map)
            persistState(context)

            Log.i(TAG, "✅ Responder ${ack.responderNickname} claimed beacon ${ack.beaconId}")

            // Trigger positive haptic confirmation ONLY if this ACK belongs to our active SOS
            val isForMySos = (_myActiveSos.value?.id == ack.beaconId) ||
                (myPeerID.isNotEmpty() && ack.targetVictimPeerID == myPeerID)
            if (isForMySos) {
                triggerVibration(context, ACK_VIBRATION_PATTERN)
            }
        }
    }

    private fun persistState(context: Context) {
        EmergencyPersistence.saveState(
            context = context,
            myActiveSos = _myActiveSos.value,
            activeBeacons = _activeBeacons.value,
            responders = _responders.value,
            respondedBeaconIds = _respondedBeaconIds.value
        )
    }

    private fun computeFixAgeSeconds(location: Location?, nowMs: Long): Int {
        if (location == null || location.time <= 0L) return -1
        return ((nowMs - location.time) / 1000L).toInt().coerceIn(0, 32767)
    }

    /**
     * Calculate approximate distance in meters between two GPS coordinates.
     */
    fun calculateDistanceMeters(
        fromLat: Double?,
        fromLon: Double?,
        toLat: Double?,
        toLon: Double?
    ): Float? {
        if (fromLat == null || fromLon == null || toLat == null || toLon == null) return null
        return try {
            val results = FloatArray(1)
            Location.distanceBetween(fromLat, fromLon, toLat, toLon, results)
            results[0]
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Human-readable distance formatting with indoor BLE RSSI fallback.
     */
    fun formatDistance(meters: Float?, rssi: Int? = null): String {
        if (meters != null) {
            return if (meters < 1000) {
                "~${meters.toInt()} m away"
            } else {
                "~${String.format("%.1f", meters / 1000f)} km away"
            }
        }
        val prox = RssiProximity.fromRssi(rssi)
        return if (prox != RssiProximity.UNKNOWN && rssi != null) {
            "BLE: ${prox.label} (${rssi} dBm)"
        } else {
            "No GPS fix (Multi-hop)"
        }
    }

    /**
     * Read current device battery percentage (0-100%).
     */
    fun getBatteryPercentage(context: Context): Int {
        return try {
            val batteryStatus: Intent? = IntentFilter(Intent.ACTION_BATTERY_CHANGED).let { filter ->
                context.registerReceiver(null, filter)
            }
            val level: Int = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale: Int = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) {
                ((level / scale.toFloat()) * 100).toInt()
            } else {
                -1
            }
        } catch (e: Exception) {
            -1
        }
    }

    /**
     * Trigger haptic vibration pattern.
     */
    private fun triggerVibration(context: Context, pattern: LongArray) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vibratorManager?.defaultVibrator?.vibrate(
                    VibrationEffect.createWaveform(pattern, -1)
                )
            } else {
                @Suppress("DEPRECATION")
                val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(pattern, -1)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to vibrate: ${e.message}")
        }
    }
}
