package com.cratesync.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cratesync.model.DriveFolderMapping
import com.cratesync.model.SyncDeviceProfile
import com.cratesync.platform.AuthUserProfile
import com.cratesync.ui.theme.CrateColors
import com.cratesync.ui.theme.CrateType
import com.cratesync.ui.theme.StudioPanel

@Composable
fun DriveTransferScreen(
    user: AuthUserProfile?,
    currentDevice: SyncDeviceProfile,
    knownDevices: List<SyncDeviceProfile>,
    folderMappings: List<DriveFolderMapping>,
    trackCount: Int,
    onSignInDrive: () -> Unit,
    onSignOut: () -> Unit,
    onOpenDriveBrowser: () -> Unit,
    onPushManifest: () -> Unit,
    onRemoveMapping: (DriveFolderMapping) -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isCompact = maxWidth < 600.dp || (user != null && maxWidth < 850.dp)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(if (isCompact) 12.dp else 20.dp)
                .then(if (isCompact) Modifier.verticalScroll(rememberScrollState()) else Modifier),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            StudioPanel(modifier = Modifier.fillMaxWidth()) {
                if (isCompact) {
                    CompactDriveConnectionPanel(
                        user = user,
                        currentDevice = currentDevice,
                        knownDeviceCount = knownDevices.size,
                        trackCount = trackCount,
                        onSignInDrive = onSignInDrive,
                        onSignOut = onSignOut,
                        onOpenDriveBrowser = onOpenDriveBrowser,
                        onPushManifest = onPushManifest,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Google Drive Multi-Device Source of Truth", style = CrateType.SectionTitle)
                            Text(
                                if (user != null) "Signed in as ${user.email}"
                                else "Connect Google Drive (drive.readonly + drive.file) to sync cratesync-source-of-truth.json and audio folders.",
                                fontSize = 12.sp,
                                color = CrateColors.TextSecondary,
                            )
                            if (user != null) {
                                TextButton(onClick = onSignInDrive) { Text("Reconnect Google Drive") }
                            }
                            Text("This device: ${currentDevice.name} (${currentDevice.platform}) · ${knownDevices.size} synced devices", style = CrateType.TabularMono)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (user == null) {
                                Button(onClick = onSignInDrive, colors = ButtonDefaults.buttonColors(containerColor = CrateColors.Accent)) {
                                    Text("Sign in with Google")
                                }
                            } else {
                                OutlinedButton(onClick = onOpenDriveBrowser) { Text("Browse Drive Folders") }
                                Button(onClick = onPushManifest, colors = ButtonDefaults.buttonColors(containerColor = CrateColors.Accent)) {
                                    Text("Merge & Push ($trackCount)")
                                }
                                TextButton(onClick = onSignOut) { Text("Sign Out", color = CrateColors.TextSecondary) }
                            }
                        }
                    }
                }
            }

            StudioPanel(modifier = if (isCompact) Modifier.fillMaxWidth() else Modifier.weight(1f).fillMaxWidth()) {
                if (isCompact) {
                    CompactDriveMappingsPanel(
                        currentDevice = currentDevice,
                        folderMappings = folderMappings,
                        onOpenDriveBrowser = onOpenDriveBrowser,
                        onRemoveMapping = onRemoveMapping,
                    )
                } else {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column {
                                Text("Per-Device Drive Folder Mappings (${folderMappings.size})", style = CrateType.SectionTitle)
                                Text("Map each Google Drive music folder to a local path on Android, iOS, Desktop, or Web with 365-day deletion tombstones.", fontSize = 12.sp, color = CrateColors.TextSecondary)
                            }
                            OutlinedButton(onClick = onOpenDriveBrowser) { Text("Add Folder Mapping") }
                        }
                        if (folderMappings.isEmpty()) {
                            Text("No folder mappings configured yet.", fontSize = 12.sp, color = CrateColors.TextMuted)
                        } else {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(folderMappings, key = { it.driveFolderId }) { mapping ->
                                    val own = mapping.deviceBindings[currentDevice.id]
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column {
                                            Text(mapping.driveFolderName, color = CrateColors.TextPrimary, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                                            Text(
                                                "Local: ${own?.localFolderPath?.ifBlank { "Offline Cache Only" } ?: "Unbound on this device"} · ${own?.syncDirection?.name ?: "—"} · ${mapping.deviceBindings.size} devices",
                                                style = CrateType.TabularMono,
                                            )
                                        }
                                        TextButton(onClick = { onRemoveMapping(mapping) }) {
                                            Text("Remove", color = CrateColors.CrimsonError, fontSize = 12.sp)
                                        }
                                    }
                                    HorizontalDivider(color = CrateColors.BorderHairline)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactDriveConnectionPanel(
    user: AuthUserProfile?,
    currentDevice: SyncDeviceProfile,
    knownDeviceCount: Int,
    trackCount: Int,
    onSignInDrive: () -> Unit,
    onSignOut: () -> Unit,
    onOpenDriveBrowser: () -> Unit,
    onPushManifest: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Google Drive Sync", style = CrateType.SectionTitle)
        Text(
            if (user != null) "Signed in as ${user.email}"
            else "Connect Google Drive to sync your library and music folders.",
            fontSize = 12.sp,
            color = CrateColors.TextSecondary,
        )
        Text(
            "${currentDevice.name} · Devices: $knownDeviceCount",
            style = CrateType.TabularMono,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (user == null) {
                Button(
                    onClick = onSignInDrive,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = CrateColors.Accent),
                ) {
                    Text("Sign in with Google")
                }
            } else {
                OutlinedButton(onClick = onOpenDriveBrowser, modifier = Modifier.fillMaxWidth()) {
                    Text("Browse Folders")
                }
                Button(
                    onClick = onPushManifest,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = CrateColors.Accent),
                ) {
                    Text("Merge & Push ($trackCount)")
                }
                TextButton(onClick = onSignInDrive) { Text("Reconnect Google Drive") }
                TextButton(onClick = onSignOut) { Text("Sign Out", color = CrateColors.TextSecondary) }
            }
        }
    }
}

@Composable
private fun CompactDriveMappingsPanel(
    currentDevice: SyncDeviceProfile,
    folderMappings: List<DriveFolderMapping>,
    onOpenDriveBrowser: () -> Unit,
    onRemoveMapping: (DriveFolderMapping) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Drive Folder Mappings (${folderMappings.size})", style = CrateType.SectionTitle)
        Text(
            "Map Drive music folders to a local path on this device.",
            fontSize = 12.sp,
            color = CrateColors.TextSecondary,
        )
        OutlinedButton(onClick = onOpenDriveBrowser, modifier = Modifier.fillMaxWidth()) {
            Text("Add Folder")
        }
        if (folderMappings.isEmpty()) {
            Text("No folder mappings configured yet.", fontSize = 12.sp, color = CrateColors.TextMuted)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                folderMappings.forEach { mapping ->
                    val own = mapping.deviceBindings[currentDevice.id]
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(mapping.driveFolderName, color = CrateColors.TextPrimary, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                        Text(
                            "Local: ${own?.localFolderPath?.ifBlank { "Offline Cache Only" } ?: "Unbound on this device"} · ${own?.syncDirection?.name ?: "—"} · ${mapping.deviceBindings.size} devices",
                            style = CrateType.TabularMono,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(
                            onClick = { onRemoveMapping(mapping) },
                            modifier = Modifier.align(Alignment.End),
                        ) {
                            Text("Remove", color = CrateColors.CrimsonError, fontSize = 12.sp)
                        }
                    }
                    HorizontalDivider(color = CrateColors.BorderHairline)
                }
            }
        }
    }
}
