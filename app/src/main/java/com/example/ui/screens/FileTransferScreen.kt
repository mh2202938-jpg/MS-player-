package com.example.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.example.data.DownloadedVideoEntity
import com.example.data.TransferHistoryEntity
import com.example.data.VideoRecordEntity
import com.example.i18n.LocalAppStrings
import com.example.music.AudioTrack
import com.example.transfer.ActiveTransferSession
import com.example.transfer.DiscoveredMsPeer
import com.example.transfer.MsFileTransferManager
import com.example.transfer.QrCodeUtils
import com.example.transfer.QrFrameAnalyzer
import com.example.transfer.RadioHardwareStatus
import com.example.transfer.TransferDirection
import com.example.transfer.TransferItemDescriptor
import com.example.transfer.TransferProtocol
import com.example.transfer.TransferStage
import com.example.transfer.TransferTransport
import com.example.transfer.TransferUiState
import com.example.ui.components.EmptyStateCard
import com.example.ui.components.MsPrimaryGradient
import com.example.ui.components.formatFileSize
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.CyberCyan
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.NeonViolet
import com.example.ui.theme.SyncEmerald
import java.util.Locale
import java.util.concurrent.Executors

/**
 * High-Speed Offline File Transfer Screen — Exclusively MS Player-to-MS Player.
 * - Supports Wi-Fi Direct, Local Wi-Fi (NSD), Mobile Hotspot, and Bluetooth (Fallback).
 * - Camera is used strictly for scanning receiver MS Player pairing QR codes (never as a data-transfer channel).
 * - Real measured MB/s speed, progress %, ETA, Pause/Resume, Cancel, receiver approval gate,
 *   and SHA-256 + file size verification.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileTransferScreen(
    transferState: TransferUiState,
    transferManager: MsFileTransferManager,
    transferHistory: List<TransferHistoryEntity>,
    localVideos: List<VideoRecordEntity>,
    audioTracks: List<AudioTrack>,
    downloadedVideos: List<DownloadedVideoEntity>,
    onBack: (() -> Unit)? = null,
    onOpenGlobalSearch: () -> Unit,
    onClearHistory: () -> Unit
) {
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var activeTab by remember { mutableIntStateOf(0) } // 0 = Send, 1 = Receive, 2 = History
    val selectedFiles = remember { mutableStateListOf<TransferItemDescriptor>() }
    var showFilePickerSheet by remember { mutableStateOf(false) }
    var showQrScannerOverlay by remember { mutableStateOf(false) }
    var showManualConnectDialog by remember { mutableStateOf(false) }
    var peerAwaitingToken by remember { mutableStateOf<DiscoveredMsPeer?>(null) }
    var tokenInput by remember { mutableStateOf("") }
    var manualHost by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf(TransferProtocol.DEFAULT_TCP_PORT.toString()) }
    var manualToken by remember { mutableStateOf("") }
    var qrErrorMsg by remember { mutableStateOf<String?>(null) }
    var radioStatus by remember { mutableStateOf(transferManager.readRadioHardwareStatus()) }

    // Refresh live Wi-Fi / Hotspot / Bluetooth status & local IP whenever returning from quick settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                radioStatus = transferManager.readRadioHardwareStatus()
                transferManager.refreshLocalNetworkInfo()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun openWifiQuickPanel() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
    }

    fun openHotspotSettings() {
        val tetherIntent = Intent().apply {
            setClassName("com.android.settings", "com.android.settings.TetherSettings")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(tetherIntent) }
            .onFailure {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
    }

    fun openBluetoothSettings() {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    // On-demand permission launchers (requested only when user triggers that specific transport/action!)
    var pendingPostPermissionAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val multiPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingPostPermissionAction
        pendingPostPermissionAction = null
        radioStatus = transferManager.readRadioHardwareStatus()
        // Always proceed — local Wi-Fi/Hotspot TCP still works even if optional Nearby permission was skipped
        action?.invoke()
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showQrScannerOverlay = true
        } else {
            qrErrorMsg = "Camera permission is needed only to scan the receiver's MS Player QR code."
        }
    }

    fun runWithTransportPermissions(transport: TransferTransport, block: () -> Unit) {
        val needed = buildList {
            when (transport) {
                TransferTransport.WIFI_DIRECT -> {
                    if (!transferManager.hasWifiDirectPermission()) {
                        addAll(transferManager.requiredWifiDirectPermissions())
                    }
                }
                TransferTransport.BLUETOOTH -> {
                    if (!transferManager.hasBluetoothPermission()) {
                        addAll(transferManager.requiredBluetoothPermissions())
                    }
                }
                TransferTransport.LOCAL_WIFI, TransferTransport.HOTSPOT -> {
                    // Zero extra runtime permissions needed for ultra-fast Local Wi-Fi / Hotspot TCP!
                }
            }
        }
        if (needed.isEmpty()) {
            block()
        } else {
            pendingPostPermissionAction = block
            runCatching { multiPermLauncher.launch(needed.toTypedArray()) }
                .onFailure { block() }
        }
    }

    fun launchQrScanner() {
        qrErrorMsg = null
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            showQrScannerOverlay = true
        } else {
            runCatching { cameraPermLauncher.launch(Manifest.permission.CAMERA) }
        }
    }

    // Live CameraX QR Scanner Full Overlay
    if (showQrScannerOverlay) {
        BackHandler { showQrScannerOverlay = false }
        QrPairingScannerOverlay(
            onClose = { showQrScannerOverlay = false },
            onQrDetected = { rawQr ->
                showQrScannerOverlay = false
                if (selectedFiles.isEmpty()) {
                    qrErrorMsg = "Select at least one file first, then scan the receiver's QR code."
                } else {
                    val result = transferManager.sendFilesToPairedQr(rawQr, selectedFiles.toList())
                    result.onFailure { err ->
                        qrErrorMsg = err.message ?: "Invalid MS Player QR code."
                    }
                }
            }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(10.dp))

        // Top Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (onBack != null) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("transfer_back_btn")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(NeonViolet.copy(alpha = 0.22f))
                            .border(1.dp, MsPrimaryGradient, RoundedCornerShape(11.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Filled.SwapHoriz, contentDescription = null, tint = CyberCyan)
                    }
                }
                Column {
                    Text(
                        text = "File Transfer",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "SHAREit-Style Ultra-Fast Offline Transfer",
                        style = MaterialTheme.typography.labelSmall,
                        color = CyberCyan
                    )
                }
            }

            IconButton(
                onClick = onOpenGlobalSearch,
                modifier = Modifier.testTag("transfer_global_search_btn")
            ) {
                Icon(Icons.Outlined.Search, contentDescription = strings.globalSearchTitle, tint = CyberCyan)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Send / Receive / History Tabs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = activeTab == 0,
                onClick = { activeTab = 0 },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("Send") },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier.testTag("transfer_tab_send")
            )
            FilterChip(
                selected = activeTab == 1,
                onClick = { activeTab = 1 },
                leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("Receive") },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier.testTag("transfer_tab_receive")
            )
            FilterChip(
                selected = activeTab == 2,
                onClick = { activeTab = 2 },
                leadingIcon = { Icon(Icons.Filled.History, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("History (${transferHistory.size})") },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier.testTag("transfer_tab_history")
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Active Transfer Session Card (visible across Send & Receive while active/completed)
        if (transferState.activeSession.stage != TransferStage.IDLE) {
            ActiveTransferProgressCard(
                session = transferState.activeSession,
                onPauseResume = { transferManager.togglePauseResumeTransfer() },
                onCancel = { transferManager.cancelActiveTransfer() },
                onDismiss = { transferManager.resetCompletedSession() }
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        val notice = qrErrorMsg ?: transferState.diagnosticNotice
        if (notice != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = AlertCrimson.copy(alpha = 0.16f),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, AlertCrimson.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(notice, style = MaterialTheme.typography.bodySmall, color = Color.White, modifier = Modifier.weight(1f))
                    IconButton(onClick = {
                        qrErrorMsg = null
                        transferManager.clearDiagnosticNotice()
                    }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Dismiss", tint = Color.White, modifier = Modifier.size(16.dp))
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        when (activeTab) {
            0 -> {
                // SEND TAB
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // SHAREit-Style Connection Channel + 1-Tap Wi-Fi / Hotspot / Bluetooth Controls
                    item {
                        ShareItConnectionModeCard(
                            selectedTransport = transferState.selectedTransport,
                            radioStatus = radioStatus,
                            onSelectTransport = { transport ->
                                transferManager.selectTransport(transport)
                            },
                            onOpenWifi = { openWifiQuickPanel() },
                            onOpenHotspot = { openHotspotSettings() },
                            onOpenBluetooth = { openBluetoothSettings() }
                        )
                    }

                    // Step 1: Select Files
                    item {
                        val totalSize = selectedFiles.sumOf { it.sizeBytes }
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("1. Select Media Files", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                        Text(
                                            text = if (selectedFiles.isEmpty()) {
                                                "Choose videos, music, or downloaded files to send"
                                            } else {
                                                "${selectedFiles.size} file(s) selected • ${formatFileSize(totalSize)}"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = CyberCyan
                                        )
                                    }
                                    Button(
                                        onClick = { showFilePickerSheet = true },
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = NeonViolet),
                                        modifier = Modifier.testTag("transfer_pick_files_btn")
                                    ) {
                                        Icon(Icons.Outlined.AddCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Select")
                                    }
                                }

                                if (selectedFiles.isNotEmpty()) {
                                    selectedFiles.take(4).forEach { file ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "• ${file.fileName}",
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                text = formatFileSize(file.sizeBytes),
                                                fontFamily = MonoFontFamily,
                                                fontSize = 11.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            IconButton(
                                                onClick = { selectedFiles.remove(file) },
                                                modifier = Modifier.size(28.dp)
                                            ) {
                                                Icon(Icons.Filled.Close, contentDescription = "Remove", modifier = Modifier.size(15.dp))
                                            }
                                        }
                                    }
                                    if (selectedFiles.size > 4) {
                                        Text(
                                            text = "+ ${selectedFiles.size - 4} more file(s)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = CyberCyan
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Step 2: Pair & Connect to Receiver MS Player
                    item {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text("2. Connect to Receiver (MS Player Only)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            if (selectedFiles.isEmpty()) {
                                                qrErrorMsg = "Select at least one file before scanning the receiver QR code."
                                            } else {
                                                launchQrScanner()
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = NeonViolet),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("transfer_scan_qr_btn")
                                    ) {
                                        Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Scan QR", fontWeight = FontWeight.Bold)
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            if (transferState.isDiscoveringPeers) {
                                                transferManager.stopPeerDiscovery()
                                            } else {
                                                runWithTransportPermissions(transferState.selectedTransport) {
                                                    transferManager.startPeerDiscovery()
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("transfer_discover_peers_btn")
                                    ) {
                                        if (transferState.isDiscoveringPeers) {
                                            CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = CyberCyan)
                                        } else {
                                            Icon(Icons.Filled.Radar, contentDescription = null, tint = CyberCyan, modifier = Modifier.size(18.dp))
                                        }
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(if (transferState.isDiscoveringPeers) "Scanning..." else "Find Nearby")
                                    }
                                }

                                TextButton(
                                    onClick = { showManualConnectDialog = true },
                                    modifier = Modifier.align(Alignment.End)
                                ) {
                                    Text("Enter IP & Pairing Code Manually", color = CyberCyan, fontSize = 12.sp)
                                }

                                if (transferState.discoveredPeers.isNotEmpty()) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                    Text(
                                        text = "Nearby MS Player Devices (${transferState.discoveredPeers.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = CyberCyan
                                    )
                                    transferState.discoveredPeers.forEach { peer ->
                                        val needsP2pLinkFirst =
                                            peer.transport == TransferTransport.WIFI_DIRECT &&
                                                peer.hostAddress.isBlank() &&
                                                !peer.wifiP2pDeviceAddress.isNullOrBlank()
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainer,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .border(1.dp, NeonViolet.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                                                .clip(RoundedCornerShape(14.dp))
                                                .clickable {
                                                    if (needsP2pLinkFirst) {
                                                        transferManager.connectWifiDirectPeer(
                                                            deviceAddress = peer.wifiP2pDeviceAddress!!,
                                                            deviceName = peer.deviceName
                                                        )
                                                    } else if (selectedFiles.isEmpty()) {
                                                        qrErrorMsg = "Select at least one file first."
                                                    } else if (!peer.pairingToken.isNullOrBlank()) {
                                                        transferManager.sendFilesToPeer(peer, selectedFiles.toList(), peer.pairingToken)
                                                    } else {
                                                        peerAwaitingToken = peer
                                                        tokenInput = ""
                                                    }
                                                }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(12.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    imageVector = when (peer.transport) {
                                                        TransferTransport.BLUETOOTH -> Icons.Filled.Bluetooth
                                                        TransferTransport.HOTSPOT -> Icons.Filled.WifiTethering
                                                        TransferTransport.LOCAL_WIFI -> Icons.Filled.Router
                                                        TransferTransport.WIFI_DIRECT -> Icons.Filled.VerifiedUser
                                                    },
                                                    contentDescription = null,
                                                    tint = if (peer.transport == TransferTransport.BLUETOOTH) ElectricBlue else SyncEmerald
                                                )
                                                Spacer(modifier = Modifier.width(10.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(peer.deviceName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                                    Text(
                                                        text = "${peer.transport.displayName} • ${peer.hostAddress.ifBlank { peer.bluetoothAddress ?: "Tap to link Wi-Fi Direct" }}",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                Text(
                                                    text = if (needsP2pLinkFirst) "Connect" else "Send",
                                                    color = CyberCyan,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 13.sp
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                // RECEIVE TAB
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        ShareItConnectionModeCard(
                            selectedTransport = transferState.selectedTransport,
                            radioStatus = radioStatus,
                            onSelectTransport = { transport ->
                                transferManager.selectTransport(transport)
                            },
                            onOpenWifi = { openWifiQuickPanel() },
                            onOpenHotspot = { openHotspotSettings() },
                            onOpenBluetooth = { openBluetoothSettings() }
                        )
                    }

                    item {
                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.2.dp, MsPrimaryGradient, RoundedCornerShape(22.dp))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = if (transferState.isReceivingServerActive) "Ready to Receive Files" else "Start Receiving Session",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "Show this QR code to another MS Player device. Files are verified with SHA-256 and saved to Movies/MS Player Received.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )

                                if (transferState.isReceivingServerActive) {
                                    val qrBmp = remember(transferState.pairingQrContent) {
                                        QrCodeUtils.generateQrBitmap(transferState.pairingQrContent, 480)
                                    }
                                    if (qrBmp != null) {
                                        Surface(
                                            shape = RoundedCornerShape(18.dp),
                                            color = Color.White,
                                            modifier = Modifier.padding(4.dp)
                                        ) {
                                            Image(
                                                bitmap = qrBmp.asImageBitmap(),
                                                contentDescription = "MS Player Receiver QR Code",
                                                modifier = Modifier
                                                    .size(210.dp)
                                                    .padding(12.dp)
                                            )
                                        }
                                    }

                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Text("PAIRING CODE", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Text(
                                                text = transferState.pairingToken,
                                                fontFamily = MonoFontFamily,
                                                fontSize = 24.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                                letterSpacing = 4.sp,
                                                color = CyberCyan
                                            )
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.Center
                                            ) {
                                                Text(
                                                    text = "IP: ${transferState.localIpAddress.ifBlank { "Connect Wi-Fi / Hotspot" }} • Port: ${transferState.activePort}",
                                                    fontFamily = MonoFontFamily,
                                                    fontSize = 11.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                IconButton(
                                                    onClick = {
                                                        radioStatus = transferManager.readRadioHardwareStatus()
                                                        transferManager.refreshLocalNetworkInfo()
                                                    },
                                                    modifier = Modifier
                                                        .size(32.dp)
                                                        .testTag("transfer_refresh_ip_btn")
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Filled.Refresh,
                                                        contentDescription = "Refresh local IP and QR code",
                                                        tint = CyberCyan,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    OutlinedButton(
                                        onClick = { transferManager.stopReceivingMode() },
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("transfer_stop_receive_btn")
                                    ) {
                                        Text("Stop Receiving")
                                    }
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.QrCode2,
                                        contentDescription = null,
                                        tint = CyberCyan.copy(alpha = 0.7f),
                                        modifier = Modifier.size(64.dp)
                                    )
                                    Button(
                                        onClick = {
                                            runWithTransportPermissions(transferState.selectedTransport) {
                                                transferManager.startReceivingMode()
                                            }
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = NeonViolet, contentColor = Color.White),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .testTag("transfer_start_receive_btn")
                                    ) {
                                        Text("Start Receiver & Show QR Code", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            else -> {
                // HISTORY TAB
                if (transferHistory.isEmpty()) {
                    EmptyStateCard(
                        icon = Icons.Filled.History,
                        title = "No Transfer History",
                        body = "Sent and received MS Player files appear here with measured speed and SHA-256 verification status."
                    )
                } else {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = onClearHistory) {
                                Icon(Icons.Filled.DeleteSweep, contentDescription = null, tint = AlertCrimson, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Clear History", color = AlertCrimson)
                            }
                        }
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(transferHistory, key = { it.id }) { item ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(16.dp))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        val isSent = item.direction.equals("SENT", ignoreCase = true) || item.direction.equals("SEND", ignoreCase = true)
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (isSent) NeonViolet.copy(alpha = 0.22f)
                                                    else SyncEmerald.copy(alpha = 0.22f)
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (isSent) Icons.AutoMirrored.Filled.Send else Icons.Filled.Download,
                                                contentDescription = null,
                                                tint = if (isSent) CyberCyan else SyncEmerald,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(item.fileName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                text = "${item.direction} • ${item.peerName} • ${formatFileSize(item.fileSizeBytes)} • ${
                                                    String.format(Locale.US, "%.2f MB/s", item.averageSpeedMbps)
                                                }",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (item.verifiedSha256) {
                                            Icon(Icons.Filled.CheckCircle, contentDescription = "SHA-256 Verified", tint = SyncEmerald, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Incoming Transfer Request Approval Gate (Receiver must approve before transfer starts!)
    val incoming = transferState.incomingRequest
    if (incoming != null) {
        AlertDialog(
            onDismissRequest = { transferManager.respondToIncomingRequest(false) },
            title = { Text("Incoming MS Player Transfer", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${incoming.senderDeviceName} wants to send ${incoming.files.size} file(s) (${formatFileSize(incoming.totalBytes)}) via ${incoming.transport.displayName}.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    incoming.files.take(4).forEach { f ->
                        Text(
                            text = "• ${f.fileName} (${formatFileSize(f.sizeBytes)})",
                            style = MaterialTheme.typography.bodySmall,
                            color = CyberCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (incoming.files.size > 4) {
                        Text("+ ${incoming.files.size - 4} more file(s)", style = MaterialTheme.typography.labelSmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { transferManager.respondToIncomingRequest(true) },
                    colors = ButtonDefaults.buttonColors(containerColor = SyncEmerald, contentColor = Color.Black)
                ) {
                    Text("Accept", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { transferManager.respondToIncomingRequest(false) }) {
                    Text("Decline", color = AlertCrimson)
                }
            }
        )
    }

    // Pairing Token Dialog when connecting to an NSD-discovered peer
    val awaitingPeer = peerAwaitingToken
    if (awaitingPeer != null) {
        AlertDialog(
            onDismissRequest = { peerAwaitingToken = null },
            title = { Text("Pair with ${awaitingPeer.deviceName}", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it.uppercase(Locale.US).take(8) },
                    label = { Text("6-Char Pairing Code") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val p = awaitingPeer
                        peerAwaitingToken = null
                        transferManager.sendFilesToPeer(p, selectedFiles.toList(), tokenInput)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = NeonViolet)
                ) {
                    Text("Connect & Send")
                }
            },
            dismissButton = {
                TextButton(onClick = { peerAwaitingToken = null }) {
                    Text(strings.cancel)
                }
            }
        )
    }

    // Manual IP + Port + Token Connect Dialog (great for Mobile Hotspot!)
    if (showManualConnectDialog) {
        AlertDialog(
            onDismissRequest = { showManualConnectDialog = false },
            title = { Text("Connect by Local IP", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = manualHost,
                        onValueChange = { manualHost = it.trim() },
                        label = { Text("Receiver IP (e.g. 192.168.43.1)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = manualPort,
                        onValueChange = { manualPort = it.filter { ch -> ch.isDigit() }.take(5) },
                        label = { Text("Port") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = manualToken,
                        onValueChange = { manualToken = it.uppercase(Locale.US).take(8) },
                        label = { Text("6-Char Pairing Code") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val port = manualPort.toIntOrNull() ?: TransferProtocol.DEFAULT_TCP_PORT
                        val peer = DiscoveredMsPeer(
                            id = "manual_${manualHost}_$port",
                            deviceName = "MS Player ($manualHost)",
                            hostAddress = manualHost,
                            port = port,
                            transport = transferState.selectedTransport,
                            pairingToken = manualToken
                        )
                        showManualConnectDialog = false
                        transferManager.sendFilesToPeer(peer, selectedFiles.toList(), manualToken)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = NeonViolet)
                ) {
                    Text("Send")
                }
            },
            dismissButton = {
                TextButton(onClick = { showManualConnectDialog = false }) {
                    Text(strings.cancel)
                }
            }
        )
    }

    // Multi-Media File Picker Bottom Sheet (Videos, Music, Downloads)
    if (showFilePickerSheet) {
        var pickerCategory by remember { mutableIntStateOf(0) } // 0 = Videos, 1 = Music, 2 = Downloads
        ModalBottomSheet(
            onDismissRequest = { showFilePickerSheet = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Select Files (${selectedFiles.size})", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Button(
                        onClick = { showFilePickerSheet = false },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = NeonViolet)
                    ) {
                        Text("Done")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = pickerCategory == 0, onClick = { pickerCategory = 0 }, label = { Text("Videos (${localVideos.size})") })
                    FilterChip(selected = pickerCategory == 1, onClick = { pickerCategory = 1 }, label = { Text("Music (${audioTracks.size})") })
                    FilterChip(selected = pickerCategory == 2, onClick = { pickerCategory = 2 }, label = { Text("Downloads (${downloadedVideos.size})") })
                }

                val candidates: List<TransferItemDescriptor> = remember(pickerCategory, localVideos, audioTracks, downloadedVideos) {
                    when (pickerCategory) {
                        0 -> localVideos.map { TransferItemDescriptor(it.uri, it.title, it.sizeBytes, it.mimeType.ifBlank { "video/mp4" }) }
                        1 -> audioTracks.map { TransferItemDescriptor(it.uri, it.title, it.sizeBytes, it.mimeType.ifBlank { "audio/mpeg" }) }
                        else -> downloadedVideos.map { TransferItemDescriptor(it.localUri, it.title, it.sizeBytes, it.mimeType.ifBlank { "video/mp4" }) }
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 20.dp)
                ) {
                    items(candidates, key = { it.uri }) { item ->
                        val isSelected = selectedFiles.any { it.uri == item.uri }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) NeonViolet.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    if (isSelected) selectedFiles.removeAll { it.uri == item.uri }
                                    else selectedFiles.add(item)
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (isSelected) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
                                    contentDescription = null,
                                    tint = if (isSelected) CyberCyan else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.fileName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(formatFileSize(item.sizeBytes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
private fun ShareItConnectionModeCard(
    selectedTransport: TransferTransport,
    radioStatus: RadioHardwareStatus,
    onSelectTransport: (TransferTransport) -> Unit,
    onOpenWifi: () -> Unit,
    onOpenHotspot: () -> Unit,
    onOpenBluetooth: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "High-Speed Transfer Mode",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (selectedTransport.isHighSpeed) "MAX SPEED" else "FALLBACK",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selectedTransport.isHighSpeed) SyncEmerald else CyberCyan,
                    fontWeight = FontWeight.Bold
                )
            }

            // 4-Channel SHAREit-Style Mode Selector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val modes = listOf(
                    Triple(TransferTransport.WIFI_DIRECT, "Wi-Fi Direct", Icons.Filled.Wifi),
                    Triple(TransferTransport.LOCAL_WIFI, "Wi-Fi", Icons.Filled.Router),
                    Triple(TransferTransport.HOTSPOT, "Hotspot", Icons.Filled.WifiTethering),
                    Triple(TransferTransport.BLUETOOTH, "Bluetooth", Icons.Filled.Bluetooth)
                )
                modes.forEach { (transport, label, icon) ->
                    val selected = selectedTransport == transport
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectTransport(transport) },
                        leadingIcon = {
                            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text(label, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = NeonViolet,
                            selectedLabelColor = Color.White,
                            selectedLeadingIconColor = Color.White
                        ),
                        modifier = Modifier.testTag("transfer_mode_${transport.code}")
                    )
                }
            }

            Text(
                text = selectedTransport.speedNote,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // 1-Tap Radio Quick Controls (Wi-Fi / Hotspot / Bluetooth)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                RadioQuickTogglePill(
                    label = "Wi-Fi",
                    icon = Icons.Filled.Wifi,
                    isActive = radioStatus.wifiEnabled,
                    onClick = onOpenWifi,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("transfer_quick_wifi_btn")
                )
                RadioQuickTogglePill(
                    label = "Hotspot",
                    icon = Icons.Filled.WifiTethering,
                    isActive = radioStatus.hotspotLikelyActive,
                    onClick = onOpenHotspot,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("transfer_quick_hotspot_btn")
                )
                RadioQuickTogglePill(
                    label = "Bluetooth",
                    icon = Icons.Filled.Bluetooth,
                    isActive = radioStatus.bluetoothEnabled,
                    onClick = onOpenBluetooth,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("transfer_quick_bluetooth_btn")
                )
            }
        }
    }
}

@Composable
private fun RadioQuickTogglePill(
    label: String,
    icon: ImageVector,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isActive) SyncEmerald.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier
            .height(48.dp)
            .border(
                width = 1.dp,
                color = if (isActive) SyncEmerald.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                shape = RoundedCornerShape(12.dp)
            )
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (isActive) SyncEmerald else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f))
            )
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isActive) SyncEmerald else CyberCyan,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (isActive) Color.White else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ActiveTransferProgressCard(
    session: ActiveTransferSession,
    onPauseResume: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.2.dp, MsPrimaryGradient, RoundedCornerShape(18.dp))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(Color(0xFF191138), Color(0xFF0E1B33), Color(0xFF0A0A14))
                    )
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${if (session.direction == TransferDirection.SEND) "Sending to" else "Receiving from"} ${session.peerName}",
                        style = MaterialTheme.typography.titleSmall,
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = session.statusMessage.ifBlank { session.currentFileName },
                        style = MaterialTheme.typography.bodySmall,
                        color = CyberCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (session.stage == TransferStage.TRANSFERRING || session.stage == TransferStage.PAUSED) {
                    IconButton(onClick = onPauseResume) {
                        Icon(
                            imageVector = if (session.stage == TransferStage.PAUSED) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                            contentDescription = "Pause or resume",
                            tint = CyberCyan
                        )
                    }
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel transfer", tint = AlertCrimson)
                    }
                } else if (session.stage == TransferStage.WAITING_FOR_APPROVAL) {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel", tint = AlertCrimson)
                    }
                } else {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "Dismiss", tint = Color.White)
                    }
                }
            }

            LinearProgressIndicator(
                progress = { session.progressFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = if (session.stage == TransferStage.COMPLETED) SyncEmerald else CyberCyan,
                trackColor = Color.White.copy(alpha = 0.18f)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${session.progressPercent}% • File ${session.currentFileIndex}/${session.totalFiles.coerceAtLeast(1)}",
                    fontFamily = MonoFontFamily,
                    fontSize = 11.sp,
                    color = Color.White
                )
                Text(
                    text = "${TransferProtocol.formatSpeedMbps(session.speedBytesPerSec)} • ETA ${TransferProtocol.formatEta(session.etaSeconds)}",
                    fontFamily = MonoFontFamily,
                    fontSize = 11.sp,
                    color = CyberCyan
                )
            }

            if (session.stage == TransferStage.COMPLETED && session.verifiedCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(Icons.Filled.VerifiedUser, contentDescription = null, tint = SyncEmerald, modifier = Modifier.size(16.dp))
                    Text(
                        text = "${session.verifiedCount} file(s) passed SHA-256 & size integrity verification",
                        style = MaterialTheme.typography.labelSmall,
                        color = SyncEmerald
                    )
                }
            }
        }
    }
}

@Composable
private fun QrPairingScannerOverlay(
    onClose: () -> Unit,
    onQrDetected: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose { analysisExecutor.shutdown() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    runCatching {
                        val cameraProvider = cameraProviderFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.setSurfaceProvider(previewView.surfaceProvider)
                        }
                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                            .also { imageAnalysis ->
                                imageAnalysis.setAnalyzer(
                                    analysisExecutor,
                                    QrFrameAnalyzer { qrText ->
                                        ContextCompat.getMainExecutor(ctx).execute {
                                            onQrDetected(qrText)
                                        }
                                    }
                                )
                            }
                        cameraProvider.unbindAll()
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                    }
                }, ContextCompat.getMainExecutor(ctx))
                previewView
            },
            modifier = Modifier.fillMaxSize()
        )

        // Framing Box
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(250.dp)
                .border(2.5.dp, CyberCyan, RoundedCornerShape(22.dp))
        )

        Surface(
            color = Color.Black.copy(alpha = 0.72f),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 44.dp, start = 20.dp, end = 20.dp)
        ) {
            Text(
                text = "Point camera at the receiver's MS Player QR code to pair & start high-speed transfer.",
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
        }

        IconButton(
            onClick = onClose,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(16.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.65f))
        ) {
            Icon(Icons.Filled.Close, contentDescription = "Close scanner", tint = Color.White)
        }
    }
}
