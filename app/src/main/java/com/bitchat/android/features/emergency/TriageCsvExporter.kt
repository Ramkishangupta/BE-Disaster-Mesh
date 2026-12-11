package com.bitchat.android.features.emergency

import android.content.Context
import android.content.Intent
import android.location.Location
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/**
 * Generates RFC-4180 CSV triage incident reports for command-post handoff
 * and shares them via Android FileProvider without requiring internet.
 */
object TriageCsvExporter {

    private const val TAG = "TriageCsvExporter"

    fun buildCsv(
        beacons: List<EmergencyBeacon>,
        responders: Map<String, List<EmergencyAck>>,
        myLocation: Location? = null
    ): String {
        val sorted = EmergencyBeacon.sortByTriagePriority(beacons, responders)
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val sb = StringBuilder()
        sb.appendLine("BeaconID,VictimNickname,PeerID,Severity,Status,Responders,BatteryPct,Latitude,Longitude,AccuracyM,FixAgeSec,DistanceM,TimestampUTC,Note")

        for (b in sorted) {
            val acks = responders[b.id].orEmpty()
            val status = if (acks.isNotEmpty()) "CLAIMED" else "UNCLAIMED"
            val responderNames = acks.joinToString("; ") { it.responderNickname }
            val distanceMeters = if (myLocation != null && b.latitude != null && b.longitude != null) {
                val res = FloatArray(1)
                Location.distanceBetween(myLocation.latitude, myLocation.longitude, b.latitude, b.longitude, res)
                res[0].toInt().toString()
            } else {
                ""
            }

            val row = listOf(
                b.id,
                b.senderNickname,
                b.senderPeerID,
                b.severity.title,
                status,
                responderNames,
                if (b.batteryPercent >= 0) b.batteryPercent.toString() else "",
                b.latitude?.let { String.format(Locale.US, "%.6f", it) } ?: "",
                b.longitude?.let { String.format(Locale.US, "%.6f", it) } ?: "",
                b.accuracyMeters?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                if (b.fixAgeSeconds >= 0) b.fixAgeSeconds.toString() else "",
                distanceMeters,
                isoFormat.format(Date(b.timestamp)),
                b.note
            ).joinToString(",") { escapeCsvField(it) }

            sb.appendLine(row)
        }
        return sb.toString()
    }

    internal fun escapeCsvField(raw: String): String {
        val needsQuotes = raw.contains(',') || raw.contains('"') || raw.contains('\n') || raw.contains('\r')
        if (!needsQuotes) return raw
        return "\"" + raw.replace("\"", "\"\"") + "\""
    }

    fun exportAndShare(
        context: Context,
        beacons: List<EmergencyBeacon>,
        responders: Map<String, List<EmergencyAck>>,
        myLocation: Location? = null
    ): Boolean {
        return try {
            val csvContent = buildCsv(beacons, responders, myLocation)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            val exportFile = File(context.cacheDir, "triage_report_$stamp.csv")
            exportFile.writeText(csvContent, Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                exportFile
            )

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Disaster Triage Report ($stamp)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, "Export Triage Report (CSV)").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to export triage CSV: ${e.message}", e)
            false
        }
    }
}

