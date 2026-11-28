package com.example.transfer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.example.data.TransferHistoryEntity
import com.example.transfer.TransferProtocol.toHexLower
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class RadioHardwareStatus(
    val wifiEnabled: Boolean = false,
    val bluetoothEnabled: Boolean = false,
    val hotspotLikelyActive: Boolean = false
)

data class TransferUiState(
    val selectedTransport: TransferTransport = TransferTransport.WIFI_DIRECT,
    val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "MS Player" },
    val isReceivingServerActive: Boolean = false,
    val isDiscoveringPeers: Boolean = false,
    val localIpAddress: String = "",
    val activePort: Int = TransferProtocol.DEFAULT_TCP_PORT,
    val pairingToken: String = TransferProtocol.generatePairingToken(),
    val pairingQrContent: String = "",
    val discoveredPeers: List<DiscoveredMsPeer> = emptyList(),
    val incomingRequest: IncomingTransferRequest? = null,
    val activeSession: ActiveTransferSession = ActiveTransferSession(),
    val diagnosticNotice: String? = null
)

/**
 * Production High-Speed MS Player-to-MS Player File Transfer Engine.
 *
 * Transports:
 * - High-Speed TCP (256 KB chunks, 512 KB socket buffers, TCP_NODELAY) over:
 *   1. Wi-Fi Direct (WifiP2pManager peer-to-peer — zero internet needed)
 *   2. Local Wi-Fi Network (NSD `_msplayer._tcp.` auto-discovery — zero internet needed)
 *   3. Mobile Hotspot (direct local IPv4 / QR pairing — zero internet needed)
 * - Fallback Bluetooth RFCOMM (dedicated MS Player UUID — explicitly marked slower fallback)
 *
 * Security & Integrity:
 * - Exclusive MS_PLAYER_TRANSFER_V1 protocol handshake + session token verification.
 * - Explicit receiver approval before transferring any file bytes.
 * - Exact file size AND SHA-256 checksum verification before committing to MediaStore.
 * - Strict incoming filename sanitization against path traversal.
 */
class MsFileTransferManager(
    private val context: Context,
    private val onRecordHistory: suspend (TransferHistoryEntity) -> Unit,
    private val onReceivedFileCommitted: suspend () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(TransferUiState())
    val state: StateFlow<TransferUiState> = _state.asStateFlow()

    private val pauseFlag = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)

    private var serverSocket: ServerSocket? = null
    private var btServerSocket: BluetoothServerSocket? = null
    private var activeClientSocket: Socket? = null
    private var activeBtSocket: BluetoothSocket? = null
    private var receiverJob: Job? = null
    private var btReceiverJob: Job? = null
    private var senderJob: Job? = null
    private var pendingApprovalDeferred: CompletableDeferred<Boolean>? = null

    private var nsdManager: NsdManager? = null
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null

    private var wifiP2pManager: WifiP2pManager? = null
    private var wifiP2pChannel: WifiP2pManager.Channel? = null
    private var wifiP2pReceiver: BroadcastReceiver? = null
    private var pendingP2pDeviceName: String? = null

    private val stagingDir: File
        get() = File(context.cacheDir, "ms_transfer_staging").apply { mkdirs() }

    fun selectTransport(transport: TransferTransport) {
        _state.update { it.copy(selectedTransport = transport, diagnosticNotice = null) }
        if (_state.value.isReceivingServerActive) {
            refreshPairingPayload()
            if (transport == TransferTransport.BLUETOOTH && hasBluetoothPermission() && btReceiverJob?.isActive != true) {
                startBluetoothReceiverLoop(_state.value.pairingToken)
            }
        }
        if (_state.value.isDiscoveringPeers && transport == TransferTransport.BLUETOOTH && hasBluetoothPermission()) {
            loadPairedBluetoothPeers(showNoticeIfDisabled = true)
        }
    }

    fun readRadioHardwareStatus(): RadioHardwareStatus {
        val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiOn = runCatching { wifiMgr?.isWifiEnabled == true }.getOrDefault(false)
        val btOn = runCatching { getBluetoothAdapterSafely()?.isEnabled == true }.getOrDefault(false)
        val hotspotOn = detectHotspotLikelyActive()
        return RadioHardwareStatus(
            wifiEnabled = wifiOn,
            bluetoothEnabled = btOn,
            hotspotLikelyActive = hotspotOn
        )
    }

    fun refreshLocalNetworkInfo() {
        if (_state.value.isReceivingServerActive) {
            refreshPairingPayload()
        } else {
            val ip = resolveBestLocalIpv4()
            _state.update { it.copy(localIpAddress = ip) }
        }
    }

    fun clearDiagnosticNotice() {
        _state.update { it.copy(diagnosticNotice = null) }
    }

    fun resetCompletedSession() {
        _state.update {
            it.copy(
                activeSession = ActiveTransferSession(transport = it.selectedTransport),
                diagnosticNotice = null
            )
        }
    }

    // --- Permission Checks (Android version aware, never requests unneeded permissions!) ---

    fun requiredWifiDirectPermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun hasWifiDirectPermission(): Boolean {
        return requiredWifiDirectPermissions().all { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun requiredBluetoothPermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            emptyList()
        }
    }

    fun hasBluetoothPermission(): Boolean {
        return requiredBluetoothPermissions().all { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    // --- RECEIVE MODE ---

    fun startReceivingMode() {
        stopReceivingMode()
        cancelFlag.set(false)
        pauseFlag.set(false)

        val token = TransferProtocol.generatePairingToken()
        val transport = _state.value.selectedTransport

        receiverJob = scope.launch {
            try {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = TransferProtocol.SOCKET_BUFFER_BYTES
                    bind(InetSocketAddress(0))
                }
                serverSocket = srv
                val boundPort = srv.localPort
                val localIp = resolveBestLocalIpv4()

                val payload = PairingPayload(
                    deviceName = _state.value.deviceName,
                    hostAddress = localIp,
                    port = boundPort,
                    pairingToken = token,
                    transport = transport,
                    bluetoothAddress = getBluetoothAdapterSafely()?.let { "BT_READY" }
                )

                _state.update {
                    it.copy(
                        isReceivingServerActive = true,
                        localIpAddress = localIp,
                        activePort = boundPort,
                        pairingToken = token,
                        pairingQrContent = TransferProtocol.encodePairingUri(payload),
                        diagnosticNotice = null
                    )
                }

                // Register NSD service on Local Wi-Fi / Hotspot so nearby MS Player senders auto-discover!
                registerNsdService(boundPort, token)

                // Automatically enable Wi-Fi Direct group/discovery in background whenever permitted (SHAREit style)
                if (hasWifiDirectPermission()) {
                    startWifiDirectReceiverGroup()
                }

                // Automatically enable Bluetooth RFCOMM receiver loop whenever permitted & enabled
                if (hasBluetoothPermission()) {
                    val btAdapter = getBluetoothAdapterSafely()
                    if (btAdapter != null && btAdapter.isEnabled) {
                        startBluetoothReceiverLoop(token)
                    } else if (transport == TransferTransport.BLUETOOTH) {
                        _state.update {
                            it.copy(diagnosticNotice = "Turn ON Bluetooth to receive files over Bluetooth.")
                        }
                    }
                } else if (transport == TransferTransport.BLUETOOTH) {
                    _state.update {
                        it.copy(diagnosticNotice = "Allow Nearby Bluetooth permission to receive over Bluetooth.")
                    }
                }

                while (isActive && !srv.isClosed) {
                    val client = runCatching { srv.accept() }.getOrNull() ?: break
                    runCatching { client.setPerformancePreferences(0, 1, 2) }
                    client.tcpNoDelay = true
                    client.receiveBufferSize = TransferProtocol.SOCKET_BUFFER_BYTES
                    client.sendBufferSize = TransferProtocol.SOCKET_BUFFER_BYTES
                    activeClientSocket = client
                    handleIncomingStream(
                        input = client.getInputStream(),
                        output = client.getOutputStream(),
                        expectedToken = token,
                        transport = _state.value.selectedTransport
                    )
                    runCatching { client.close() }
                    activeClientSocket = null
                }
            } catch (e: Exception) {
                if (isActive) {
                    _state.update {
                        it.copy(
                            isReceivingServerActive = false,
                            diagnosticNotice = "Receiver stopped: ${e.message ?: "Network error"}"
                        )
                    }
                }
            }
        }
    }

    fun stopReceivingMode() {
        pendingApprovalDeferred?.complete(false)
        pendingApprovalDeferred = null
        unregisterNsdService()
        stopWifiDirect()
        receiverJob?.cancel()
        receiverJob = null
        btReceiverJob?.cancel()
        btReceiverJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { btServerSocket?.close() }
        btServerSocket = null
        runCatching { activeClientSocket?.close() }
        activeClientSocket = null
        runCatching { activeBtSocket?.close() }
        activeBtSocket = null
        _state.update {
            it.copy(
                isReceivingServerActive = false,
                incomingRequest = null
            )
        }
    }

    fun respondToIncomingRequest(accept: Boolean) {
        val deferred = pendingApprovalDeferred
        _state.update { it.copy(incomingRequest = null) }
        deferred?.complete(accept)
    }

    // --- SEND MODE: DISCOVERY & PAIRING ---

    fun startPeerDiscovery() {
        stopPeerDiscovery()
        _state.update {
            it.copy(
                isDiscoveringPeers = true,
                discoveredPeers = emptyList(),
                diagnosticNotice = null
            )
        }

        // Always run NSD discovery on local Wi-Fi / Hotspot AND Wi-Fi Direct seamlessly (SHAREit style)
        startNsdDiscovery()

        if (hasWifiDirectPermission()) {
            startWifiDirectPeerDiscovery()
        }

        // Also surface paired Bluetooth devices when permitted (or warn if Bluetooth mode is selected)
        val btSelected = _state.value.selectedTransport == TransferTransport.BLUETOOTH
        if (hasBluetoothPermission()) {
            loadPairedBluetoothPeers(showNoticeIfDisabled = btSelected)
        } else if (btSelected) {
            _state.update {
                it.copy(diagnosticNotice = "Allow Bluetooth permission to see paired devices.")
            }
        }
    }

    fun stopPeerDiscovery() {
        stopNsdDiscovery()
        if (!_state.value.isReceivingServerActive) {
            stopWifiDirect()
        }
        _state.update { it.copy(isDiscoveringPeers = false) }
    }

    fun sendFilesToPairedQr(qrRaw: String, files: List<TransferItemDescriptor>): Result<Unit> {
        val payload = TransferProtocol.parsePairingUri(qrRaw)
            ?: return Result.failure(IllegalArgumentException("This QR code is not a valid MS Player pairing code."))
        val peer = DiscoveredMsPeer(
            id = "qr_${payload.hostAddress}_${payload.port}",
            deviceName = payload.deviceName,
            hostAddress = payload.hostAddress,
            port = payload.port,
            transport = payload.transport,
            pairingToken = payload.pairingToken,
            bluetoothAddress = payload.bluetoothAddress
        )
        sendFilesToPeer(peer, files, payload.pairingToken)
        return Result.success(Unit)
    }

    fun sendFilesToPeer(
        peer: DiscoveredMsPeer,
        files: List<TransferItemDescriptor>,
        pairingToken: String
    ) {
        if (files.isEmpty()) {
            _state.update { it.copy(diagnosticNotice = "Select at least one file to send.") }
            return
        }
        if (pairingToken.isBlank()) {
            _state.update { it.copy(diagnosticNotice = "Enter or scan the receiver's 6-character MS Player pairing code.") }
            return
        }

        senderJob?.cancel()
        pauseFlag.set(false)
        cancelFlag.set(false)

        val totalBytes = files.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        _state.update {
            it.copy(
                diagnosticNotice = null,
                activeSession = ActiveTransferSession(
                    direction = TransferDirection.SEND,
                    transport = peer.transport,
                    peerName = peer.deviceName,
                    stage = TransferStage.WAITING_FOR_APPROVAL,
                    currentFileName = files.first().fileName,
                    currentFileIndex = 1,
                    totalFiles = files.size,
                    totalBytes = totalBytes,
                    statusMessage = "Connecting to ${peer.deviceName} & awaiting receiver approval..."
                )
            )
        }

        senderJob = scope.launch {
            if (peer.transport == TransferTransport.BLUETOOTH && !peer.bluetoothAddress.isNullOrBlank()) {
                executeBluetoothSend(peer, files, pairingToken)
            } else {
                executeTcpSend(peer, files, pairingToken)
            }
        }
    }

    fun togglePauseResumeTransfer() {
        val cur = _state.value.activeSession
        if (cur.stage == TransferStage.TRANSFERRING) {
            pauseFlag.set(true)
            _state.update {
                it.copy(
                    activeSession = it.activeSession.copy(
                        stage = TransferStage.PAUSED,
                        speedBytesPerSec = 0L,
                        statusMessage = "Transfer paused"
                    )
                )
            }
        } else if (cur.stage == TransferStage.PAUSED) {
            pauseFlag.set(false)
            _state.update {
                it.copy(
                    activeSession = it.activeSession.copy(
                        stage = TransferStage.TRANSFERRING,
                        statusMessage = "Resuming transfer..."
                    )
                )
            }
        }
    }

    fun cancelActiveTransfer() {
        cancelFlag.set(true)
        pauseFlag.set(false)
        senderJob?.cancel()
        runCatching { activeClientSocket?.close() }
        runCatching { activeBtSocket?.close() }
        _state.update {
            it.copy(
                activeSession = it.activeSession.copy(
                    stage = TransferStage.CANCELLED,
                    speedBytesPerSec = 0L,
                    statusMessage = "Transfer cancelled"
                )
            )
        }
    }

    fun shutdown() {
        cancelActiveTransfer()
        stopPeerDiscovery()
        stopReceivingMode()
    }

    // --- CORE HIGH-SPEED WIRE PROTOCOL (SEND) ---

    private suspend fun executeTcpSend(
        peer: DiscoveredMsPeer,
        files: List<TransferItemDescriptor>,
        pairingToken: String
    ) {
        var socket: Socket? = null
        try {
            if (peer.hostAddress.isBlank()) {
                throw IllegalStateException("Receiver IP address is unavailable. Ensure both phones are on the same Wi-Fi, Hotspot, or Wi-Fi Direct group.")
            }
            socket = Socket().apply {
                runCatching { setPerformancePreferences(0, 1, 2) }
                tcpNoDelay = true
                sendBufferSize = TransferProtocol.SOCKET_BUFFER_BYTES
                receiveBufferSize = TransferProtocol.SOCKET_BUFFER_BYTES
                connect(InetSocketAddress(peer.hostAddress, peer.port), 12_000)
                soTimeout = 30_000
            }
            activeClientSocket = socket
            runSendProtocolOverStreams(
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                peer = peer,
                files = files,
                pairingToken = pairingToken
            )
        } catch (e: Exception) {
            if (!cancelFlag.get()) {
                _state.update {
                    it.copy(
                        activeSession = it.activeSession.copy(
                            stage = TransferStage.FAILED,
                            speedBytesPerSec = 0L,
                            statusMessage = e.message ?: "Connection failed"
                        )
                    )
                }
            }
        } finally {
            runCatching { socket?.close() }
            activeClientSocket = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun executeBluetoothSend(
        peer: DiscoveredMsPeer,
        files: List<TransferItemDescriptor>,
        pairingToken: String
    ) {
        var btSocket: BluetoothSocket? = null
        try {
            val adapter = getBluetoothAdapterSafely()
                ?: throw IllegalStateException("Bluetooth is not available on this device.")
            val device = adapter.getRemoteDevice(peer.bluetoothAddress)
            btSocket = device.createRfcommSocketToServiceRecord(UUID.fromString(TransferProtocol.BLUETOOTH_UUID_STRING))
            adapter.cancelDiscovery()
            btSocket.connect()
            activeBtSocket = btSocket
            runSendProtocolOverStreams(
                input = btSocket.inputStream,
                output = btSocket.outputStream,
                peer = peer,
                files = files,
                pairingToken = pairingToken
            )
        } catch (e: Exception) {
            if (!cancelFlag.get()) {
                _state.update {
                    it.copy(
                        activeSession = it.activeSession.copy(
                            stage = TransferStage.FAILED,
                            speedBytesPerSec = 0L,
                            statusMessage = "Bluetooth transfer failed: ${e.message ?: "Check pairing"}"
                        )
                    )
                }
            }
        } finally {
            runCatching { btSocket?.close() }
            activeBtSocket = null
        }
    }

    private suspend fun runSendProtocolOverStreams(
        input: InputStream,
        output: OutputStream,
        peer: DiscoveredMsPeer,
        files: List<TransferItemDescriptor>,
        pairingToken: String
    ) {
        val dis = DataInputStream(BufferedInputStream(input, 32 * 1024))
        val dos = DataOutputStream(BufferedOutputStream(output, TransferProtocol.IO_BUFFER_BYTES))

        val totalBatchBytes = files.sumOf { it.sizeBytes.coerceAtLeast(0L) }

        // 1. MS Player Exclusive Handshake (HELLO)
        dos.writeByte(TransferProtocol.FRAME_HELLO)
        dos.writeUTF(TransferProtocol.APP_PROTOCOL_MAGIC)
        dos.writeUTF(_state.value.deviceName.take(48))
        dos.writeUTF(pairingToken.trim().uppercase())
        dos.writeUTF(peer.transport.code)
        dos.writeInt(files.size)
        dos.writeLong(totalBatchBytes)
        for (f in files) {
            dos.writeUTF(f.fileName.take(120))
            dos.writeLong(f.sizeBytes)
            dos.writeUTF(f.mimeType.take(64))
        }
        dos.flush()

        // 2. Wait for Receiver Approval
        val frameType = dis.readByte().toInt()
        if (frameType != TransferProtocol.FRAME_APPROVAL) {
            throw IllegalStateException("Receiver is not running a compatible MS Player session.")
        }
        val approved = dis.readBoolean()
        val reason = dis.readUTF()
        if (!approved) {
            _state.update {
                it.copy(
                    activeSession = it.activeSession.copy(
                        stage = TransferStage.REJECTED,
                        statusMessage = reason.ifBlank { "${peer.deviceName} declined the transfer." }
                    )
                )
            }
            return
        }

        // 3. Stream files in 256 KB frames with live MB/s measurement + SHA-256 verification
        var batchTransferred = 0L
        var verifiedCount = 0
        val sessionStartMs = System.currentTimeMillis()
        val ioBuf = ByteArray(TransferProtocol.IO_BUFFER_BYTES)

        for ((index, fileItem) in files.withIndex()) {
            if (cancelFlag.get()) {
                dos.writeByte(TransferProtocol.FRAME_CANCEL)
                dos.flush()
                return
            }

            _state.update {
                it.copy(
                    activeSession = it.activeSession.copy(
                        stage = TransferStage.TRANSFERRING,
                        currentFileName = fileItem.fileName,
                        currentFileIndex = index + 1,
                        statusMessage = "Sending ${fileItem.fileName}..."
                    )
                )
            }

            dos.writeByte(TransferProtocol.FRAME_FILE_HEADER)
            dos.writeUTF(fileItem.fileName.take(120))
            dos.writeLong(fileItem.sizeBytes)
            dos.writeUTF(fileItem.mimeType.take(64))
            dos.flush()

            val digest = MessageDigest.getInstance("SHA-256")
            var fileSent = 0L
            var windowBytes = 0L
            var windowStartMs = System.currentTimeMillis()

            val uri = Uri.parse(fileItem.uri)
            val stream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot read ${fileItem.fileName}")

            BufferedInputStream(stream, TransferProtocol.IO_BUFFER_BYTES).use { fileIn ->
                while (true) {
                    if (cancelFlag.get()) {
                        dos.writeByte(TransferProtocol.FRAME_CANCEL)
                        dos.flush()
                        return
                    }
                    while (pauseFlag.get() && !cancelFlag.get()) {
                        delay(150L)
                    }
                    val read = fileIn.read(ioBuf)
                    if (read <= 0) break

                    digest.update(ioBuf, 0, read)
                    dos.writeByte(TransferProtocol.FRAME_FILE_DATA)
                    dos.writeInt(read)
                    dos.write(ioBuf, 0, read)

                    fileSent += read
                    batchTransferred += read
                    windowBytes += read

                    val now = System.currentTimeMillis()
                    val elapsed = now - windowStartMs
                    if (elapsed >= 300L) {
                        val speed = (windowBytes * 1000L) / elapsed.coerceAtLeast(1L)
                        val eta = TransferProtocol.computeEtaSeconds(totalBatchBytes - batchTransferred, speed)
                        _state.update {
                            it.copy(
                                activeSession = it.activeSession.copy(
                                    transferredBytes = batchTransferred,
                                    speedBytesPerSec = speed,
                                    etaSeconds = eta
                                )
                            )
                        }
                        windowBytes = 0L
                        windowStartMs = now
                    }
                }
            }

            // Send SHA-256 & exact byte count for receiver verification
            val shaHex = digest.digest().toHexLower()
            _state.update {
                it.copy(
                    activeSession = it.activeSession.copy(
                        stage = TransferStage.VERIFYING,
                        statusMessage = "Verifying SHA-256 checksum for ${fileItem.fileName}..."
                    )
                )
            }
            dos.writeByte(TransferProtocol.FRAME_FILE_DIGEST)
            dos.writeLong(fileSent)
            dos.writeUTF(shaHex)
            dos.flush()

            // Wait for Receiver ACK
            val ackType = dis.readByte().toInt()
            val verifiedOk = ackType == TransferProtocol.FRAME_FILE_ACK && dis.readBoolean()
            val ackMsg = if (ackType == TransferProtocol.FRAME_FILE_ACK) dis.readUTF() else "Unexpected response"
            if (!verifiedOk) {
                throw IllegalStateException("Integrity verification failed on receiver: $ackMsg")
            }
            verifiedCount++

            val totalElapsedSec = ((System.currentTimeMillis() - sessionStartMs).coerceAtLeast(1L)) / 1000f
            val avgMbps = (fileSent.toFloat() / (1024f * 1024f)) / totalElapsedSec.coerceAtLeast(0.1f)
            onRecordHistory(
                TransferHistoryEntity(
                    id = "tx_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                    direction = "SENT",
                    fileName = fileItem.fileName,
                    fileSizeBytes = fileSent,
                    peerName = peer.deviceName,
                    transportLabel = peer.transport.displayName,
                    averageSpeedMbps = avgMbps,
                    verifiedSha256 = true,
                    status = "COMPLETED",
                    savedUri = fileItem.uri
                )
            )
        }

        dos.writeByte(TransferProtocol.FRAME_SESSION_DONE)
        dos.flush()

        _state.update {
            it.copy(
                activeSession = it.activeSession.copy(
                    stage = TransferStage.COMPLETED,
                    transferredBytes = totalBatchBytes,
                    speedBytesPerSec = 0L,
                    etaSeconds = 0L,
                    verifiedCount = verifiedCount,
                    statusMessage = "Sent & verified $verifiedCount file(s) to ${peer.deviceName}"
                )
            )
        }
    }

    // --- CORE HIGH-SPEED WIRE PROTOCOL (RECEIVE) ---

    private suspend fun handleIncomingStream(
        input: InputStream,
        output: OutputStream,
        expectedToken: String,
        transport: TransferTransport
    ) {
        val dis = DataInputStream(BufferedInputStream(input, TransferProtocol.IO_BUFFER_BYTES))
        val dos = DataOutputStream(BufferedOutputStream(output, 32 * 1024))
        var currentTempFile: File? = null

        try {
            val helloFrame = dis.readByte().toInt()
            if (helloFrame != TransferProtocol.FRAME_HELLO) return

            val magic = dis.readUTF()
            if (magic != TransferProtocol.APP_PROTOCOL_MAGIC) {
                dos.writeByte(TransferProtocol.FRAME_APPROVAL)
                dos.writeBoolean(false)
                dos.writeUTF("MS Player-to-MS Player protocol required.")
                dos.flush()
                return
            }

            val senderName = dis.readUTF().take(48).ifBlank { "MS Player Device" }
            val providedToken = dis.readUTF()
            val senderTransport = TransferTransport.fromCode(dis.readUTF())
            val fileCount = dis.readInt()
            val totalBatchBytes = dis.readLong()

            if (!TransferProtocol.verifyPairingToken(expectedToken, providedToken)) {
                dos.writeByte(TransferProtocol.FRAME_APPROVAL)
                dos.writeBoolean(false)
                dos.writeUTF("Invalid pairing code. Re-scan QR or verify 6-character code.")
                dos.flush()
                return
            }

            if (fileCount !in 1..TransferProtocol.MAX_FILES_PER_BATCH) {
                dos.writeByte(TransferProtocol.FRAME_APPROVAL)
                dos.writeBoolean(false)
                dos.writeUTF("Invalid file batch size.")
                dos.flush()
                return
            }

            val manifest = ArrayList<TransferItemDescriptor>(fileCount)
            repeat(fileCount) {
                val rawName = dis.readUTF()
                val size = dis.readLong().coerceAtLeast(0L)
                val mime = dis.readUTF().take(64).ifBlank { "application/octet-stream" }
                manifest.add(
                    TransferItemDescriptor(
                        uri = "",
                        fileName = TransferProtocol.sanitizeIncomingFileName(rawName),
                        sizeBytes = size,
                        mimeType = mime
                    )
                )
            }

            // Require explicit Receiver Approval!
            val approvalDeferred = CompletableDeferred<Boolean>()
            pendingApprovalDeferred = approvalDeferred
            _state.update {
                it.copy(
                    incomingRequest = IncomingTransferRequest(
                        senderDeviceName = senderName,
                        transport = senderTransport,
                        files = manifest,
                        totalBytes = totalBatchBytes
                    )
                )
            }

            val approved = approvalDeferred.await()
            pendingApprovalDeferred = null

            dos.writeByte(TransferProtocol.FRAME_APPROVAL)
            dos.writeBoolean(approved)
            dos.writeUTF(if (approved) "OK" else "Receiver declined transfer")
            dos.flush()

            if (!approved) return

            pauseFlag.set(false)
            cancelFlag.set(false)

            var batchReceived = 0L
            var verifiedCount = 0
            val sessionStartMs = System.currentTimeMillis()
            val ioBuf = ByteArray(TransferProtocol.IO_BUFFER_BYTES)

            _state.update {
                it.copy(
                    activeSession = ActiveTransferSession(
                        direction = TransferDirection.RECEIVE,
                        transport = transport,
                        peerName = senderName,
                        stage = TransferStage.TRANSFERRING,
                        totalFiles = fileCount,
                        totalBytes = totalBatchBytes,
                        statusMessage = "Receiving from $senderName..."
                    )
                )
            }

            for (fileIdx in 0 until fileCount) {
                val headerFrame = dis.readByte().toInt()
                if (headerFrame == TransferProtocol.FRAME_CANCEL) {
                    _state.update {
                        it.copy(
                            activeSession = it.activeSession.copy(
                                stage = TransferStage.CANCELLED,
                                speedBytesPerSec = 0L,
                                statusMessage = "Sender cancelled transfer"
                            )
                        )
                    }
                    return
                }
                if (headerFrame != TransferProtocol.FRAME_FILE_HEADER) {
                    throw IllegalStateException("Protocol error: expected file header")
                }

                val safeName = TransferProtocol.sanitizeIncomingFileName(dis.readUTF())
                val expectedSize = dis.readLong().coerceAtLeast(0L)
                val mimeType = dis.readUTF().take(64).ifBlank { "video/mp4" }

                _state.update {
                    it.copy(
                        activeSession = it.activeSession.copy(
                            stage = TransferStage.TRANSFERRING,
                            currentFileName = safeName,
                            currentFileIndex = fileIdx + 1,
                            statusMessage = "Receiving $safeName..."
                        )
                    )
                }

                val tempFile = File(stagingDir, "rx_${UUID.randomUUID()}.part")
                currentTempFile = tempFile
                val digest = MessageDigest.getInstance("SHA-256")
                var fileReceived = 0L
                var windowBytes = 0L
                var windowStartMs = System.currentTimeMillis()
                var expectedSenderSize = -1L
                var expectedSenderSha = ""

                BufferedOutputStream(FileOutputStream(tempFile), TransferProtocol.IO_BUFFER_BYTES).use { out ->
                    while (true) {
                        if (cancelFlag.get()) {
                            tempFile.delete()
                            return
                        }
                        val nextFrame = dis.readByte().toInt()
                        when (nextFrame) {
                            TransferProtocol.FRAME_FILE_DATA -> {
                                val chunkLen = dis.readInt()
                                require(chunkLen in 1..TransferProtocol.IO_BUFFER_BYTES) { "Invalid chunk length" }
                                dis.readFully(ioBuf, 0, chunkLen)
                                out.write(ioBuf, 0, chunkLen)
                                digest.update(ioBuf, 0, chunkLen)

                                fileReceived += chunkLen
                                batchReceived += chunkLen
                                windowBytes += chunkLen

                                val now = System.currentTimeMillis()
                                val elapsed = now - windowStartMs
                                if (elapsed >= 300L) {
                                    val speed = (windowBytes * 1000L) / elapsed.coerceAtLeast(1L)
                                    val eta = TransferProtocol.computeEtaSeconds(totalBatchBytes - batchReceived, speed)
                                    _state.update {
                                        it.copy(
                                            activeSession = it.activeSession.copy(
                                                transferredBytes = batchReceived,
                                                speedBytesPerSec = speed,
                                                etaSeconds = eta
                                            )
                                        )
                                    }
                                    windowBytes = 0L
                                    windowStartMs = now
                                }
                            }
                            TransferProtocol.FRAME_FILE_DIGEST -> {
                                expectedSenderSize = dis.readLong()
                                expectedSenderSha = dis.readUTF()
                                break
                            }
                            TransferProtocol.FRAME_CANCEL -> {
                                tempFile.delete()
                                _state.update {
                                    it.copy(
                                        activeSession = it.activeSession.copy(
                                            stage = TransferStage.CANCELLED,
                                            speedBytesPerSec = 0L,
                                            statusMessage = "Transfer cancelled by sender"
                                        )
                                    )
                                }
                                return
                            }
                            else -> throw IllegalStateException("Unexpected frame $nextFrame")
                        }
                    }
                    out.flush()
                }

                // Verify exact file size AND SHA-256 checksum!
                _state.update {
                    it.copy(
                        activeSession = it.activeSession.copy(
                            stage = TransferStage.VERIFYING,
                            statusMessage = "Verifying checksum for $safeName..."
                        )
                    )
                }
                val actualSha = digest.digest().toHexLower()
                val sizeMatches = fileReceived == expectedSenderSize && (expectedSize == 0L || fileReceived == expectedSize)
                val shaMatches = actualSha.equals(expectedSenderSha, ignoreCase = true)

                if (!sizeMatches || !shaMatches) {
                    tempFile.delete()
                    dos.writeByte(TransferProtocol.FRAME_FILE_ACK)
                    dos.writeBoolean(false)
                    dos.writeUTF("Size or SHA-256 mismatch")
                    dos.flush()
                    throw IllegalStateException("Checksum verification failed for $safeName")
                }

                val savedUri = commitReceivedFileToPublicStorage(tempFile, safeName, mimeType)
                tempFile.delete()
                currentTempFile = null
                verifiedCount++

                dos.writeByte(TransferProtocol.FRAME_FILE_ACK)
                dos.writeBoolean(true)
                dos.writeUTF("VERIFIED")
                dos.flush()

                val elapsedSec = ((System.currentTimeMillis() - sessionStartMs).coerceAtLeast(1L)) / 1000f
                val avgMbps = (fileReceived.toFloat() / (1024f * 1024f)) / elapsedSec.coerceAtLeast(0.1f)
                onRecordHistory(
                    TransferHistoryEntity(
                        id = "rx_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                        direction = "RECEIVED",
                        fileName = safeName,
                        fileSizeBytes = fileReceived,
                        peerName = senderName,
                        transportLabel = transport.displayName,
                        averageSpeedMbps = avgMbps,
                        verifiedSha256 = true,
                        status = "COMPLETED",
                        savedUri = savedUri
                    )
                )
                onReceivedFileCommitted()
            }

            runCatching { dis.readByte() } // FRAME_SESSION_DONE
            _state.update {
                it.copy(
                    activeSession = it.activeSession.copy(
                        stage = TransferStage.COMPLETED,
                        transferredBytes = totalBatchBytes,
                        speedBytesPerSec = 0L,
                        etaSeconds = 0L,
                        verifiedCount = verifiedCount,
                        statusMessage = "Received & verified $verifiedCount file(s) from $senderName"
                    )
                )
            }
        } catch (e: Exception) {
            currentTempFile?.delete()
            if (!cancelFlag.get()) {
                _state.update {
                    it.copy(
                        activeSession = it.activeSession.copy(
                            stage = TransferStage.FAILED,
                            speedBytesPerSec = 0L,
                            statusMessage = e.message ?: "Receive interrupted"
                        )
                    )
                }
            }
        }
    }

    private fun commitReceivedFileToPublicStorage(
        tempFile: File,
        safeName: String,
        mimeType: String
    ): String {
        val isAudio = mimeType.startsWith("audio/", ignoreCase = true)
        val subFolder = "MS Player Received"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isAudio) {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            val baseDir = if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            val relPath = "$baseDir/$subFolder"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Could not save received file to $relPath")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(tempFile).use { input -> input.copyTo(out, TransferProtocol.IO_BUFFER_BYTES) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val rootDir = Environment.getExternalStoragePublicDirectory(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            )
            val targetDir = File(rootDir, subFolder).apply { mkdirs() }
            val outFile = File(targetDir, safeName)
            FileInputStream(tempFile).use { input ->
                FileOutputStream(outFile).use { out -> input.copyTo(out, TransferProtocol.IO_BUFFER_BYTES) }
            }
            MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf(mimeType), null)
            return Uri.fromFile(outFile).toString()
        }
    }

    // --- NSD (Local Wi-Fi & Hotspot Auto-Discovery) ---

    private fun registerNsdService(port: Int, token: String) {
        unregisterNsdService()
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "MSPlayer-${_state.value.deviceName.take(18)}-$token"
            serviceType = TransferProtocol.NSD_SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        nsdRegistrationListener = listener
        runCatching { mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun unregisterNsdService() {
        val listener = nsdRegistrationListener ?: return
        runCatching { nsdManager?.unregisterService(listener) }
        nsdRegistrationListener = null
    }

    private fun startNsdDiscovery() {
        stopNsdDiscovery()
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceName.startsWith("MSPlayer-")) return
                if (service.serviceName.endsWith(_state.value.pairingToken)) return
                @Suppress("DEPRECATION")
                runCatching {
                    mgr.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = resolved.host?.hostAddress ?: return
                            val port = resolved.port
                            val parts = resolved.serviceName.removePrefix("MSPlayer-").split("-")
                            val name = parts.firstOrNull()?.ifBlank { "MS Player" } ?: "MS Player"
                            val peer = DiscoveredMsPeer(
                                id = "nsd_${host}_$port",
                                deviceName = name,
                                hostAddress = host,
                                port = port,
                                transport = _state.value.selectedTransport
                            )
                            addOrUpdateDiscoveredPeer(peer)
                        }
                    })
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopNsdDiscovery()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopNsdDiscovery()
            }
        }
        nsdDiscoveryListener = listener
        runCatching { mgr.discoverServices(TransferProtocol.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun stopNsdDiscovery() {
        val listener = nsdDiscoveryListener ?: return
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
        nsdDiscoveryListener = null
    }

    // --- Wi-Fi Direct (WifiP2pManager) ---

    @SuppressLint("MissingPermission")
    private fun startWifiDirectReceiverGroup() {
        val mgr = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return
        wifiP2pManager = mgr
        val channel = mgr.initialize(context, Looper.getMainLooper(), null) ?: return
        wifiP2pChannel = channel
        runCatching {
            mgr.createGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    refreshPairingPayload()
                }
                override fun onFailure(reason: Int) = Unit
            })
        }
    }

    @SuppressLint("MissingPermission")
    private fun startWifiDirectPeerDiscovery() {
        val mgr = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return
        wifiP2pManager = mgr
        val channel = mgr.initialize(context, Looper.getMainLooper(), null) ?: return
        wifiP2pChannel = channel

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        runCatching {
                            mgr.requestPeers(channel) { list ->
                                list.deviceList.forEach { dev: WifiP2pDevice ->
                                    addOrUpdateDiscoveredPeer(
                                        DiscoveredMsPeer(
                                            id = "p2p_${dev.deviceAddress}",
                                            deviceName = dev.deviceName.ifBlank { "Wi-Fi Direct Peer" },
                                            hostAddress = "",
                                            port = TransferProtocol.DEFAULT_TCP_PORT,
                                            transport = TransferTransport.WIFI_DIRECT,
                                            wifiP2pDeviceAddress = dev.deviceAddress
                                        )
                                    )
                                }
                            }
                        }
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        runCatching {
                            mgr.requestConnectionInfo(channel) { info ->
                                val ownerIp = info.groupOwnerAddress?.hostAddress
                                if (info.groupFormed && !ownerIp.isNullOrBlank()) {
                                    val label = pendingP2pDeviceName?.ifBlank { null } ?: "Wi-Fi Direct MS Player"
                                    addOrUpdateDiscoveredPeer(
                                        DiscoveredMsPeer(
                                            id = "p2p_group_$ownerIp",
                                            deviceName = label,
                                            hostAddress = ownerIp,
                                            port = _state.value.activePort,
                                            transport = TransferTransport.WIFI_DIRECT
                                        )
                                    )
                                    _state.update {
                                        it.copy(
                                            diagnosticNotice = "Wi-Fi Direct linked ($ownerIp). Tap $label or scan QR to send at max speed."
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        wifiP2pReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
        }
        runCatching {
            mgr.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = Unit
                override fun onFailure(reason: Int) {
                    if (_state.value.selectedTransport == TransferTransport.WIFI_DIRECT) {
                        _state.update { it.copy(diagnosticNotice = "Wi-Fi Direct scan unavailable (code $reason). Ensure Wi-Fi is turned ON.") }
                    }
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    fun connectWifiDirectPeer(deviceAddress: String, deviceName: String? = null) {
        val mgr = wifiP2pManager ?: return
        val channel = wifiP2pChannel ?: return
        pendingP2pDeviceName = deviceName
        val config = WifiP2pConfig().apply { this.deviceAddress = deviceAddress }
        runCatching {
            mgr.connect(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _state.update { it.copy(diagnosticNotice = "Wi-Fi Direct pairing requested with ${deviceName ?: "device"}. Accept on the other phone.") }
                }
                override fun onFailure(reason: Int) {
                    _state.update { it.copy(diagnosticNotice = "Wi-Fi Direct connection failed (code $reason).") }
                }
            })
        }
    }

    private fun stopWifiDirect() {
        wifiP2pReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        wifiP2pReceiver = null
        val mgr = wifiP2pManager
        val ch = wifiP2pChannel
        if (mgr != null && ch != null) {
            runCatching { mgr.stopPeerDiscovery(ch, null) }
            runCatching { mgr.removeGroup(ch, null) }
        }
    }

    // --- Bluetooth Fallback (RFCOMM) ---

    private fun getBluetoothAdapterSafely(): BluetoothAdapter? {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    @SuppressLint("MissingPermission")
    private fun startBluetoothReceiverLoop(token: String) {
        btReceiverJob?.cancel()
        val adapter = getBluetoothAdapterSafely() ?: return
        if (!adapter.isEnabled) return
        btReceiverJob = scope.launch {
            runCatching {
                val srv = adapter.listenUsingRfcommWithServiceRecord(
                    TransferProtocol.BLUETOOTH_SERVICE_NAME,
                    UUID.fromString(TransferProtocol.BLUETOOTH_UUID_STRING)
                )
                btServerSocket = srv
                while (isActive) {
                    val client = runCatching { srv.accept() }.getOrNull() ?: break
                    activeBtSocket = client
                    handleIncomingStream(
                        input = client.inputStream,
                        output = client.outputStream,
                        expectedToken = token,
                        transport = TransferTransport.BLUETOOTH
                    )
                    runCatching { client.close() }
                    activeBtSocket = null
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun loadPairedBluetoothPeers(showNoticeIfDisabled: Boolean = true) {
        val adapter = getBluetoothAdapterSafely() ?: return
        if (!adapter.isEnabled) {
            if (showNoticeIfDisabled) {
                _state.update { it.copy(diagnosticNotice = "Turn ON Bluetooth to discover paired devices.") }
            }
            return
        }
        runCatching {
            adapter.bondedDevices?.forEach { dev ->
                addOrUpdateDiscoveredPeer(
                    DiscoveredMsPeer(
                        id = "bt_${dev.address}",
                        deviceName = dev.name ?: "Bluetooth Device",
                        hostAddress = "",
                        port = TransferProtocol.DEFAULT_TCP_PORT,
                        transport = TransferTransport.BLUETOOTH,
                        bluetoothAddress = dev.address
                    )
                )
            }
        }
    }

    private fun addOrUpdateDiscoveredPeer(peer: DiscoveredMsPeer) {
        _state.update { st ->
            val updated = st.discoveredPeers.filterNot { it.id == peer.id } + peer
            st.copy(discoveredPeers = updated)
        }
    }

    private fun refreshPairingPayload() {
        val st = _state.value
        val ip = resolveBestLocalIpv4()
        val payload = PairingPayload(
            deviceName = st.deviceName,
            hostAddress = ip,
            port = st.activePort,
            pairingToken = st.pairingToken,
            transport = st.selectedTransport,
            bluetoothAddress = getBluetoothAdapterSafely()?.let { "BT_READY" }
        )
        _state.update {
            it.copy(
                localIpAddress = ip,
                pairingQrContent = TransferProtocol.encodePairingUri(payload)
            )
        }
    }

    private fun detectHotspotLikelyActive(): Boolean {
        var likely = false
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val n = nif.name.lowercase()
                val isApInterface = n.startsWith("ap") || n.startsWith("softap") || n.startsWith("swlan") || n.startsWith("wlan1")
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress.orEmpty()
                        if (isApInterface || ip.startsWith("192.168.43.") || ip.startsWith("192.168.137.") || ip.startsWith("192.168.49.")) {
                            likely = true
                            break
                        }
                    }
                }
                if (likely) break
            }
        }
        return likely
    }

    private fun resolveBestLocalIpv4(): String {
        val candidates = mutableListOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val n = nif.name.lowercase()
                        if (n.startsWith("p2p") || n.startsWith("ap") || n.startsWith("softap") || n.startsWith("swlan") || n.startsWith("wlan")) {
                            candidates.add(0, ip)
                        } else {
                            candidates.add(ip)
                        }
                    }
                }
            }
        }
        return candidates.firstOrNull().orEmpty()
    }
}
