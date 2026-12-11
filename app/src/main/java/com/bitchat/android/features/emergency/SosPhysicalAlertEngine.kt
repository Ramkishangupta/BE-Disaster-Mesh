package com.bitchat.android.features.emergency

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.sin

/**
 * Hardware physical localization aids for dark/rubble disaster scenarios:
 * 1. Morse Code (... --- ...) LED Torch Strobe via CameraManager
 * 2. 3.5 kHz Audible Rescue Whistle burst via synthesized PCM AudioTrack
 */
object SosPhysicalAlertEngine {

    private const val TAG = "SosPhysicalAlertEngine"
    private const val WHISTLE_FREQUENCY_HZ = 3500.0
    private const val SAMPLE_RATE_HZ = 16000
    private const val WHISTLE_PAUSE_MS = 8000L

    private val engineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var torchJob: Job? = null
    private var whistleJob: Job? = null

    private val _isTorchActive = MutableStateFlow(false)
    val isTorchActive: StateFlow<Boolean> = _isTorchActive.asStateFlow()

    private val _isWhistleActive = MutableStateFlow(false)
    val isWhistleActive: StateFlow<Boolean> = _isWhistleActive.asStateFlow()

    fun isTorchSupported(context: Context): Boolean {
        return findFlashCameraId(context) != null
    }

    fun startTorchStrobe(context: Context) {
        stopTorchStrobe(context)
        val appContext = context.applicationContext
        val cameraId = findFlashCameraId(appContext) ?: run {
            Log.w(TAG, "No camera flash unit available for SOS strobe")
            return
        }
        val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return

        _isTorchActive.value = true
        val sosPulses = longArrayOf(
            // S: ...
            150L, 120L, 150L, 120L, 150L, 300L,
            // O: ---
            400L, 120L, 400L, 120L, 400L, 300L,
            // S: ...
            150L, 120L, 150L, 120L, 150L, 2500L
        )

        torchJob = engineScope.launch {
            try {
                while (isActive) {
                    var i = 0
                    while (i < sosPulses.size && isActive) {
                        val onMs = sosPulses[i]
                        val offMs = if (i + 1 < sosPulses.size) sosPulses[i + 1] else 300L
                        setTorchSafe(cameraManager, cameraId, true)
                        delay(onMs)
                        setTorchSafe(cameraManager, cameraId, false)
                        delay(offMs)
                        i += 2
                    }
                }
            } finally {
                setTorchSafe(cameraManager, cameraId, false)
                _isTorchActive.value = false
            }
        }
    }

    fun stopTorchStrobe(context: Context? = null) {
        torchJob?.cancel()
        torchJob = null
        _isTorchActive.value = false
        if (context != null) {
            val appContext = context.applicationContext
            val cameraId = findFlashCameraId(appContext)
            val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (cameraId != null && cameraManager != null) {
                setTorchSafe(cameraManager, cameraId, false)
            }
        }
    }

    fun startRescueWhistle() {
        stopRescueWhistle()
        _isWhistleActive.value = true
        val pcmSamples = generateDualChirpPcm()

        whistleJob = engineScope.launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    playPcmBurst(pcmSamples)
                    delay(WHISTLE_PAUSE_MS)
                }
            } finally {
                _isWhistleActive.value = false
            }
        }
    }

    fun stopRescueWhistle() {
        whistleJob?.cancel()
        whistleJob = null
        _isWhistleActive.value = false
    }

    fun stopAll(context: Context? = null) {
        stopTorchStrobe(context)
        stopRescueWhistle()
    }

    private fun findFlashCameraId(context: Context): String? {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return null
            cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error checking camera flash: ${e.message}")
            null
        }
    }

    private fun setTorchSafe(cm: CameraManager, cameraId: String, enabled: Boolean) {
        try {
            cm.setTorchMode(cameraId, enabled)
        } catch (e: Exception) {
            Log.w(TAG, "Torch toggle failed ($enabled): ${e.message}")
        }
    }

    /**
     * Generates a 3.5 kHz dual-chirp rescue whistle (2 x 220ms tones with 100ms pause)
     * using tapered amplitude edges to prevent speaker clicks.
     */
    private fun generateDualChirpPcm(): ShortArray {
        val toneSamples = (SAMPLE_RATE_HZ * 0.22).toInt()
        val gapSamples = (SAMPLE_RATE_HZ * 0.10).toInt()
        val total = toneSamples * 2 + gapSamples
        val pcm = ShortArray(total)
        val fadeSamples = (SAMPLE_RATE_HZ * 0.015).toInt().coerceAtLeast(1)

        fun fillTone(offset: Int) {
            for (i in 0 until toneSamples) {
                val env = when {
                    i < fadeSamples -> i.toDouble() / fadeSamples
                    i > toneSamples - fadeSamples -> (toneSamples - i).toDouble() / fadeSamples
                    else -> 1.0
                }
                val sample = sin(2.0 * PI * WHISTLE_FREQUENCY_HZ * i / SAMPLE_RATE_HZ) * env
                pcm[offset + i] = (sample * Short.MAX_VALUE * 0.85).toInt().toShort()
            }
        }

        fillTone(0)
        fillTone(toneSamples + gapSamples)
        return pcm
    }

    private fun playPcmBurst(samples: ShortArray) {
        var track: AudioTrack? = null
        try {
            val bufferBytes = samples.size * 2
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(bufferBytes)

            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE_HZ)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(minBuf)
                .build()

            track.write(samples, 0, samples.size)
            track.play()
            val durationMs = (samples.size * 1000L) / SAMPLE_RATE_HZ + 80L
            Thread.sleep(durationMs)
        } catch (_: InterruptedException) {
            // Expected on cancellation
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play rescue whistle: ${e.message}")
        } finally {
            try {
                track?.stop()
            } catch (_: Exception) {}
            try {
                track?.release()
            } catch (_: Exception) {}
        }
    }
}

