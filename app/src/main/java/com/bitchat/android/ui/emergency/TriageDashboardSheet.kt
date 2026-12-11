package com.bitchat.android.ui.emergency

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bitchat.android.core.ui.component.sheet.BitchatBottomSheet
import com.bitchat.android.core.ui.component.sheet.BitchatSheetTitle
import com.bitchat.android.core.ui.component.sheet.BitchatSheetTopBar
import com.bitchat.android.features.emergency.*
import com.bitchat.android.geohash.SystemLocationProvider
import com.bitchat.android.ui.ChatViewModel
import java.text.SimpleDateFormat
import java.util.*

private enum class TriageFilter(val label: String) {
    ALL("All"),
    UNCLAIMED("Unclaimed"),
    URGENT("Critical / Trapped"),
    CLAIMED("Claimed")
}

/**
 * Dedicated Responder Triage Queue Sheet sorted deterministically by:
 * Severity -> Unclaimed First -> Lowest Battery -> Longest Wait Time,
 * with filter chips, offline map coordinate launch, and 1-tap CSV handoff.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TriageDashboardSheet(
    isPresented: Boolean,
    onDismiss: () -> Unit,
    viewModel: ChatViewModel
) {
    if (!isPresented) return

    val emergencyManager = viewModel.emergencyManager
    val activeBeacons by emergencyManager.activeBeacons.collectAsStateWithLifecycle()
    val responders by emergencyManager.responders.collectAsStateWithLifecycle()
    val respondedBeaconIds by emergencyManager.respondedBeaconIds.collectAsStateWithLifecycle()
    val peerRssiMap by viewModel.peerRSSI.collectAsStateWithLifecycle()

    val context = LocalContext.current
    var myLocation by remember { mutableStateOf<android.location.Location?>(null) }
    var selectedFilter by remember { mutableStateOf(TriageFilter.ALL) }

    LaunchedEffect(Unit) {
        SystemLocationProvider(context).getLastKnownLocation { loc ->
            myLocation = loc
        }
    }

    val sortedBeacons = remember(activeBeacons, responders) {
        EmergencyBeacon.sortByTriagePriority(activeBeacons, responders)
    }

    val filteredBeacons = remember(sortedBeacons, responders, selectedFilter) {
        when (selectedFilter) {
            TriageFilter.ALL -> sortedBeacons
            TriageFilter.UNCLAIMED -> sortedBeacons.filter { responders[it.id].isNullOrEmpty() }
            TriageFilter.URGENT -> sortedBeacons.filter {
                it.severity == EmergencySeverity.CRITICAL_MEDICAL ||
                    it.severity == EmergencySeverity.TRAPPED_SEARCH_RESCUE
            }
            TriageFilter.CLAIMED -> sortedBeacons.filter { !responders[it.id].isNullOrEmpty() }
        }
    }

    val totalCount = sortedBeacons.size
    val urgentCount = sortedBeacons.count {
        it.severity == EmergencySeverity.CRITICAL_MEDICAL ||
            it.severity == EmergencySeverity.TRAPPED_SEARCH_RESCUE
    }
    val unclaimedCount = sortedBeacons.count { responders[it.id].isNullOrEmpty() }
    val claimedCount = totalCount - unclaimedCount

    BitchatBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .background(MaterialTheme.colorScheme.background)
        ) {
            BitchatSheetTopBar(
                onClose = onDismiss,
                title = { BitchatSheetTitle(text = "Triage Queue ($totalCount)") },
                actions = {
                    TextButton(
                        onClick = {
                            if (sortedBeacons.isEmpty()) {
                                Toast.makeText(context, "No active triage records to export", Toast.LENGTH_SHORT).show()
                            } else {
                                val ok = TriageCsvExporter.exportAndShare(context, sortedBeacons, responders, myLocation)
                                if (!ok) {
                                    Toast.makeText(context, "Failed to share CSV report", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Share,
                            contentDescription = "Export CSV",
                            tint = Color(0xFF33B5E5),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Export CSV",
                            color = Color(0xFF33B5E5),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            )

            // Summary Telemetry Strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TriageStatChip("TOTAL", totalCount.toString(), Color(0xFF33B5E5), Modifier.weight(1f))
                TriageStatChip("URGENT", urgentCount.toString(), Color(0xFFFF4444), Modifier.weight(1f))
                TriageStatChip("UNCLAIMED", unclaimedCount.toString(), Color(0xFFFFBB33), Modifier.weight(1f))
                TriageStatChip("CLAIMED", claimedCount.toString(), Color(0xFF00C851), Modifier.weight(1f))
            }

            // Filter Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TriageFilter.entries.forEach { filter ->
                    val selected = selectedFilter == filter
                    FilterChip(
                        selected = selected,
                        onClick = { selectedFilter = filter },
                        label = {
                            Text(
                                text = filter.label,
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    )
                }
            }

            if (filteredBeacons.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = Color(0xFF00C851),
                            modifier = Modifier.size(44.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = if (totalCount == 0) "No active distress alerts in mesh" else "No victims match this filter",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Incoming offline BLE SOS beacons automatically appear here sorted by severity, unclaimed status, and remaining battery.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(vertical = 8.dp)
                ) {
                    items(filteredBeacons, key = { it.id }) { beacon ->
                        val ackList = responders[beacon.id].orEmpty()
                        val hasResponded = respondedBeaconIds.contains(beacon.id)
                        val rssi = peerRssiMap[beacon.senderPeerID]
                        val distanceMeters = remember(myLocation, beacon.latitude, beacon.longitude) {
                            emergencyManager.calculateDistanceMeters(
                                myLocation?.latitude,
                                myLocation?.longitude,
                                beacon.latitude,
                                beacon.longitude
                            )
                        }
                        val distanceStr = emergencyManager.formatDistance(distanceMeters, rssi)

                        TriageVictimDetailCard(
                            beacon = beacon,
                            distanceStr = distanceStr,
                            rssi = rssi,
                            ackList = ackList,
                            hasResponded = hasResponded,
                            onOpenMaps = {
                                if (beacon.latitude != null && beacon.longitude != null) {
                                    val label = Uri.encode("SOS: ${beacon.senderNickname}")
                                    val geoUri = Uri.parse("geo:${beacon.latitude},${beacon.longitude}?q=${beacon.latitude},${beacon.longitude}($label)")
                                    try {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, geoUri))
                                    } catch (_: Exception) {
                                        Toast.makeText(context, "No map app installed", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onRespond = { viewModel.respondToSos(beacon) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TriageStatChip(
    label: String,
    value: String,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        color = tint.copy(alpha = 0.12f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.4f))
    ) {
        Column(
            modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(text = value, color = tint, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Text(text = label, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), fontSize = 9.sp)
        }
    }
}

@Composable
private fun TriageVictimDetailCard(
    beacon: EmergencyBeacon,
    distanceStr: String,
    rssi: Int?,
    ackList: List<EmergencyAck>,
    hasResponded: Boolean,
    onOpenMaps: () -> Unit,
    onRespond: () -> Unit
) {
    val accent = when (beacon.severity) {
        EmergencySeverity.CRITICAL_MEDICAL -> Color(0xFFFF4444)
        EmergencySeverity.TRAPPED_SEARCH_RESCUE -> Color(0xFFFF8800)
        EmergencySeverity.HAZARD_WARNING -> Color(0xFFFFBB33)
        EmergencySeverity.SUPPLIES_WATER -> Color(0xFF33B5E5)
    }
    val timeStr = remember(beacon.timestamp) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(beacon.timestamp))
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.5.dp, accent, RoundedCornerShape(10.dp)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = accent, shape = RoundedCornerShape(4.dp)) {
                        Text(
                            text = " ${beacon.severity.title.uppercase()} ",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "@${beacon.senderNickname}",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    if (beacon.signerPublicKey != null) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Filled.VerifiedUser,
                            contentDescription = "Signed",
                            tint = Color(0xFF00C851),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                Text(
                    text = "$timeStr • #${beacon.sequenceNumber}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "📍 $distanceStr",
                    color = if (RssiProximity.fromRssi(rssi) == RssiProximity.IMMEDIATE) Color(0xFF00E676) else Color(0xFF33B5E5),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                if (beacon.isLocationStaleOrEstimated()) {
                    Text(
                        text = "Est./Stale GPS",
                        color = Color(0xFFFFBB33),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (beacon.batteryPercent >= 0) {
                    Text(
                        text = "⚡ ${beacon.batteryPercent}%",
                        color = if (beacon.batteryPercent <= 20) Color(0xFFFF4444) else Color(0xFF00C851),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (beacon.latitude != null && beacon.longitude != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Coords: ${String.format(Locale.US, "%.5f", beacon.latitude)}, ${String.format(Locale.US, "%.5f", beacon.longitude)}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                )
            }

            if (beacon.note.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "\"${beacon.note}\"",
                    fontSize = 12.sp,
                    fontStyle = FontStyle.Italic
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            val claimStatus = when {
                ackList.size == 1 -> "✓ Claimed by @${ackList.first().responderNickname}"
                ackList.size > 1 -> "✓ Claimed by @${ackList.first().responderNickname} (+${ackList.size - 1})"
                else -> "Unclaimed • Needs responder"
            }
            Text(
                text = claimStatus,
                color = if (ackList.isNotEmpty()) Color(0xFF00C851) else Color(0xFFFFBB33),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (beacon.latitude != null && beacon.longitude != null) {
                    OutlinedButton(
                        onClick = onOpenMaps,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(6.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Filled.Map, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Open Maps", fontSize = 11.sp)
                    }
                }

                if (hasResponded) {
                    OutlinedButton(
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(6.dp),
                        border = BorderStroke(1.dp, Color(0xFF00C851))
                    ) {
                        Icon(Icons.Filled.Check, contentDescription = null, tint = Color(0xFF00C851), modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Responded", color = Color(0xFF00C851), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        onClick = onRespond,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF4444)),
                        shape = RoundedCornerShape(6.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Filled.Handshake, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("I am Responding", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

