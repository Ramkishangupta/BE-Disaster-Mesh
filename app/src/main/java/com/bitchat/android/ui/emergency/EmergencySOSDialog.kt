package com.bitchat.android.ui.emergency

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bitchat.android.features.emergency.EmergencySeverity
import com.bitchat.android.features.emergency.SosPhysicalAlertEngine
import com.bitchat.android.geohash.SystemLocationProvider
import com.bitchat.android.ui.ChatViewModel

/**
 * Emergency SOS Dialog for broadcasting offline disaster beacons, toggling physical
 * localization aids (Morse Torch Strobe / 3.5 kHz Rescue Whistle), or jumping to the
 * Triage Queue dashboard.
 */
@Composable
fun EmergencySOSDialog(
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
    onOpenTriageDashboard: () -> Unit = {}
) {
    val emergencyManager = viewModel.emergencyManager
    val myActiveSos by emergencyManager.myActiveSos.collectAsStateWithLifecycle()
    val activeBeacons by emergencyManager.activeBeacons.collectAsStateWithLifecycle()
    val responders by emergencyManager.responders.collectAsStateWithLifecycle()
    val isTorchActive by SosPhysicalAlertEngine.isTorchActive.collectAsStateWithLifecycle()
    val isWhistleActive by SosPhysicalAlertEngine.isWhistleActive.collectAsStateWithLifecycle()

    val context = LocalContext.current
    var selectedSeverity by remember { mutableStateOf(EmergencySeverity.CRITICAL_MEDICAL) }
    var noteText by remember { mutableStateOf("") }
    var locationInfo by remember { mutableStateOf<android.location.Location?>(null) }
    val batteryPct = remember { emergencyManager.getBatteryPercentage(context) }
    val torchSupported = remember { SosPhysicalAlertEngine.isTorchSupported(context) }

    // Battery guard: physical LED/audio switches default OFF (<15% always warns manually)
    var enableTorch by remember { mutableStateOf(false) }
    var enableWhistle by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val locationProvider = SystemLocationProvider(context)
        locationProvider.getLastKnownLocation { loc ->
            locationInfo = loc
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = "SOS",
                            tint = Color(0xFFFF4444),
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Disaster Mesh SOS",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close",
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                // Telemetry summary chip row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.BatteryChargingFull,
                                contentDescription = null,
                                tint = if (batteryPct in 0..20) Color(0xFFFF4444) else Color(0xFF00C851),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (batteryPct >= 0) "$batteryPct% Battery" else "Battery N/A",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.LocationOn,
                                contentDescription = null,
                                tint = if (locationInfo != null) Color(0xFF33B5E5) else Color.Gray,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (locationInfo != null) "GPS Ready" else "No GPS Fix",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                if (myActiveSos != null) {
                    // USER HAS AN ACTIVE SOS BROADCASTING
                    val currentSos = myActiveSos!!
                    val ackList = responders[currentSos.id] ?: emptyList()

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(2.dp, Color(0xFFFF4444), RoundedCornerShape(10.dp)),
                        colors = CardDefaults.cardColors(containerColor = Color(0x22FF4444)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp)
                        ) {
                            Text(
                                text = "🚨 DISTRESS BEACON ACTIVE (#${currentSos.sequenceNumber})",
                                color = Color(0xFFFF4444),
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Triage: ${currentSos.severity.title}",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                            if (currentSos.note.isNotEmpty()) {
                                Text(
                                    text = "\"${currentSos.note}\"",
                                    fontSize = 12.sp,
                                    color = Color.LightGray
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = if (ackList.isEmpty()) {
                                    "Pinging mesh network (High-TX)... No responders yet."
                                } else {
                                    "✓ ${ackList.size} responder(s) acknowledged:\n" +
                                            ackList.joinToString("\n") { "• @${it.responderNickname} (${it.message})" }
                                },
                                fontSize = 12.sp,
                                color = if (ackList.isEmpty()) Color(0xFFFFBB33) else Color(0xFF00C851),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Live Physical Alert Controls while SOS is active
                    if (torchSupported) {
                        PhysicalAlertToggleRow(
                            title = "🔦 Flashlight SOS Strobe (... --- ...)",
                            subtitle = "Visual localization in darkness/smoke",
                            checked = isTorchActive,
                            onCheckedChange = { on ->
                                if (on) SosPhysicalAlertEngine.startTorchStrobe(context)
                                else SosPhysicalAlertEngine.stopTorchStrobe(context)
                            }
                        )
                    }
                    PhysicalAlertToggleRow(
                        title = "🔊 Audible Rescue Whistle (3.5 kHz)",
                        subtitle = "Dual-chirp tone every 8s for nearby teams",
                        checked = isWhistleActive,
                        onCheckedChange = { on ->
                            if (on) SosPhysicalAlertEngine.startRescueWhistle()
                            else SosPhysicalAlertEngine.stopRescueWhistle()
                        }
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    Button(
                        onClick = {
                            viewModel.cancelSos()
                            onDismiss()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00C851)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = "I AM SAFE / CANCEL SOS",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }

                } else {
                    // USER CAN TRIGGER A NEW SOS
                    Text(
                        text = "Select Emergency Type:",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    EmergencySeverity.entries.forEach { severity ->
                        val isSelected = selectedSeverity == severity
                        val cardColor = when (severity) {
                            EmergencySeverity.CRITICAL_MEDICAL -> Color(0xFFFF4444)
                            EmergencySeverity.TRAPPED_SEARCH_RESCUE -> Color(0xFFFF8800)
                            EmergencySeverity.HAZARD_WARNING -> Color(0xFFFFBB33)
                            EmergencySeverity.SUPPLIES_WATER -> Color(0xFF33B5E5)
                        }

                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp)
                                .clickable { selectedSeverity = severity }
                                .border(
                                    width = if (isSelected) 2.dp else 1.dp,
                                    color = if (isSelected) cardColor else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                                    shape = RoundedCornerShape(8.dp)
                                ),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) cardColor.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surface
                            ),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { selectedSeverity = severity },
                                    colors = RadioButtonDefaults.colors(selectedColor = cardColor)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Column {
                                    Text(
                                        text = severity.title,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = if (isSelected) cardColor else MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = severity.description,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Optional Note TextField
                    OutlinedTextField(
                        value = noteText,
                        onValueChange = { noteText = it },
                        label = { Text("Details / Note (optional)") },
                        placeholder = { Text("e.g. 2 people, 2nd floor, leg fracture") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 2,
                        textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
                        shape = RoundedCornerShape(8.dp)
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    // Physical Localization Aids (Optional, default OFF to protect battery)
                    if (batteryPct in 0..14) {
                        Text(
                            text = "⚠️ Low battery ($batteryPct%): LED strobe uses extra power (kept OFF by default)",
                            color = Color(0xFFFFBB33),
                            fontSize = 10.sp,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }

                    if (torchSupported) {
                        PhysicalAlertToggleRow(
                            title = "🔦 Flashlight SOS Strobe (... --- ...)",
                            subtitle = "Blinks camera LED in Morse code",
                            checked = enableTorch,
                            onCheckedChange = { enableTorch = it }
                        )
                    }
                    PhysicalAlertToggleRow(
                        title = "🔊 Audible Rescue Whistle (3.5 kHz)",
                        subtitle = "Plays rescue chirp every 8 seconds",
                        checked = enableWhistle,
                        onCheckedChange = { enableWhistle = it }
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    // Broadcast Button
                    Button(
                        onClick = {
                            viewModel.broadcastSos(
                                severity = selectedSeverity,
                                note = noteText,
                                enableTorchStrobe = enableTorch,
                                enableRescueWhistle = enableWhistle
                            )
                            onDismiss()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF4444)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = Color.White
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "BROADCAST DISTRESS SOS",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Quick shortcut to Dedicated Triage Dashboard
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onOpenTriageDashboard()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
                ) {
                    Icon(
                        imageVector = Icons.Filled.ListAlt,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Open Triage Queue (${activeBeacons.size})",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun PhysicalAlertToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}
