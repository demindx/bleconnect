package org.bleconnect.app.session

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.Uri
import android.os.Build
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.Closeable
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.bleconnect.app.data.ClipboardAdapter
import org.bleconnect.app.data.ContentUriFileSource
import org.bleconnect.app.data.FindPhonePlayer
import org.bleconnect.app.protocol.BATTERY
import org.bleconnect.app.protocol.CLIPBOARD
import org.bleconnect.app.protocol.COMMANDS_SYNC
import org.bleconnect.app.protocol.COMMAND_RESULT
import org.bleconnect.app.protocol.COMMAND_RUN
import org.bleconnect.app.protocol.FILE_ACCEPT
import org.bleconnect.app.protocol.FILE_CANCEL
import org.bleconnect.app.protocol.FILE_CHUNK
import org.bleconnect.app.protocol.FILE_COMPLETE
import org.bleconnect.app.protocol.FILE_OFFER
import org.bleconnect.app.protocol.FILE_REJECT
import org.bleconnect.app.protocol.FILE_RESULT
import org.bleconnect.app.protocol.MAX_CLIPBOARD_BYTES
import org.bleconnect.app.protocol.NOTIFICATION
import org.bleconnect.app.protocol.NOTIFICATION_REMOVED
import org.bleconnect.app.protocol.PING
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.protocol.coerceErrorCode
import org.bleconnect.app.protocol.jsonInteger
import org.bleconnect.app.protocol.jsonString
import org.bleconnect.app.rfcomm.RfcommLink
import org.bleconnect.app.rfcomm.TransferController
import org.bleconnect.app.service.CommandTileHelper
import org.bleconnect.app.state.AppState
import org.bleconnect.app.state.BondedPeer
import org.bleconnect.app.state.CommandFeedback
import org.bleconnect.app.state.ConnectionStatus
import org.bleconnect.app.state.RemoteCommand
import org.bleconnect.app.transfer.ClipboardSendOutcome
import org.bleconnect.app.transfer.FileSink
import org.bleconnect.app.transfer.FileSinkFactory
import org.bleconnect.app.transfer.FileSource
import org.bleconnect.app.transfer.PacketLink
import org.bleconnect.app.transfer.TransferDirection
import org.bleconnect.app.transfer.TransferProgress
import org.bleconnect.app.transfer.TransferState
import org.bleconnect.app.transfer.evaluateClipboardSend
import org.bleconnect.app.transfer.sanitizeFileName
import org.bleconnect.app.transfer.validateFileNameForSend

private const val TAG = "session"
private const val APP_VERSION = "0.2.0"
private const val PREFS_NAME = "bleconnect_prefs"
private const val KEY_SELECTED_PEER = "selected_peer"
private const val KEY_REMOTE_COMMANDS = "remote_commands"
private const val KEY_NOTIFICATIONS_ENABLED = "notifications_enabled"
private const val KEY_MUTED_NOTIFICATION_PACKAGES = "muted_notification_packages"
private const val CHUNK_SIZE = 64 * 1024
private const val MAX_FILE_SIZE = 1024L * 1024L * 1024L
private const val HEARTBEAT_INTERVAL_MS = 30_000L
private const val HEARTBEAT_TIMEOUT_MS = 90_000L

/** Truncates [text] to at most [maxChars] UTF-16 code units without splitting a surrogate pair. */
internal fun truncateUtf16Safe(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    val cut = if (Character.isHighSurrogate(text[maxChars - 1])) maxChars - 1 else maxChars
    return text.substring(0, cut)
}

internal fun jsonBoolean(element: JsonElement?): Boolean? =
    if (element != null && element.isJsonPrimitive && element.asJsonPrimitive.isBoolean) {
        element.asBoolean
    } else {
        null
    }

/**
 * Pattern: Facade over unified RFCOMM v2 link
 * Where: session/SessionController.kt (this file)
 * Why: All control, clipboard, find-phone, and file-transfer traffic runs over
 *      one RFCOMM v2 socket owned by the foreground service. Keeping all state
 *      transitions and packet routing here keeps the Compose UI thin.
 * Rejected alternative: splitting BLE GATT and RFCOMM into two transports
 *     (caused BlueZ dual-mode/RPA reconnection failures).
 */
class SessionController(
    private val appContext: Context,
    private val appState: AppState,
    private val clipboard: ClipboardAdapter,
    private val findPhone: FindPhonePlayer,
    private val fileStore: FileSinkFactory,
    private val transfers: TransferController,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var activeLink: PacketLink? = null

    @Volatile
    private var lastSent: String? = null

    @Volatile
    private var lastReceived: String? = null

    @Volatile
    private var lastRemoteWriteMs: Long = 0L

    @Volatile
    private var lastBatteryLevel: Int = -1

    @Volatile
    private var lastBatteryCharging: Boolean = false

    fun wasRecentlyWrittenFromPc(windowMs: Long = 1_500L): Boolean =
        (System.currentTimeMillis() - lastRemoteWriteMs) < windowMs

    private var dispatcher = newDispatcher()
    private val receiveMutex = Mutex()
    private var activeReceive: ActiveReceive? = null
    private val sendInProgress = AtomicBoolean(false)

    @Volatile
    private var activeSendId: String? = null

    @Volatile
    private var outgoingReplies: Channel<Packet>? = null
    private val sendCancelRequested = AtomicBoolean(false)

    private class ActiveReceive(
        val transferId: String,
        val name: String,
        val size: Long,
        val expectedSha: String?,
        val sink: FileSink,
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
        var received: Long = 0L,
    )

    init {
        appState.setSelectedPeer(prefs.getString(KEY_SELECTED_PEER, null))
        val cachedCommands = loadCachedCommands()
        appState.setRemoteCommands(cachedCommands)
        CommandTileHelper.syncSlots(appContext, cachedCommands.size)
        appState.setNotificationsEnabled(prefs.getBoolean(KEY_NOTIFICATIONS_ENABLED, true))
        appState.setMutedNotificationPackages(
            prefs.getStringSet(KEY_MUTED_NOTIFICATION_PACKAGES, emptySet())?.toSet() ?: emptySet(),
        )
        refreshBondedPeers()
    }

    private fun loadCachedCommands(): List<RemoteCommand> {
        val raw = prefs.getString(KEY_REMOTE_COMMANDS, null) ?: return emptyList()
        return try {
            val arr = JsonParser.parseString(raw).asJsonArray
            arr.mapNotNull { el ->
                val obj = el.asJsonObject
                val id = jsonString(obj.get("id")) ?: return@mapNotNull null
                val name = jsonString(obj.get("name")) ?: return@mapNotNull null
                RemoteCommand(id, name)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveCachedCommands(commands: List<RemoteCommand>) {
        val arr = JsonArray()
        commands.forEach { cmd ->
            val obj = JsonObject().apply {
                addProperty("id", cmd.id)
                addProperty("name", cmd.name)
            }
            arr.add(obj)
        }
        prefs.edit().putString(KEY_REMOTE_COMMANDS, arr.toString()).apply()
    }

    fun updateBattery(level: Int, charging: Boolean) {
        val clamped = level.coerceIn(0, 100)
        val changed = clamped != lastBatteryLevel || charging != lastBatteryCharging
        lastBatteryLevel = clamped
        lastBatteryCharging = charging
        if (changed) {
            sendBatteryIfKnown()
        }
    }

    private fun sendBatteryIfKnown() {
        val level = lastBatteryLevel
        if (level < 0) return
        val charging = lastBatteryCharging
        val link = activeLink ?: return
        if (appState.connection.value != ConnectionStatus.CONNECTED) return
        scope.launch {
            runCatching {
                val body = JsonObject().apply {
                    addProperty("level", level)
                    addProperty("charging", charging)
                }
                link.send(Packet(BATTERY, body))
            }
        }
    }

    fun runRemoteCommand(commandId: String): Boolean {
        val link = activeLink ?: return false
        if (appState.connection.value != ConnectionStatus.CONNECTED) return false
        scope.launch {
            try {
                val body = JsonObject().apply { addProperty("command_id", commandId) }
                link.send(Packet(COMMAND_RUN, body))
                appState.log(TAG, "sent command_run: $commandId")
            } catch (err: Exception) {
                appState.setCommandResult(CommandFeedback(commandId, false, err.message ?: "send failed"))
                appState.log(TAG, "command_run send failed: ${err.message}")
            }
        }
        return true
    }

    fun refreshBondedPeers() {
        val manager = appContext.getSystemService(BluetoothManager::class.java)
        val bonded = try {
            manager?.adapter?.bondedDevices.orEmpty()
        } catch (_: SecurityException) {
            emptySet()
        }
        val list = bonded.map { dev ->
            val name = try {
                dev.name ?: dev.address
            } catch (_: SecurityException) {
                dev.address
            }
            BondedPeer(dev.address.uppercase(), name)
        }.sortedBy { it.name.lowercase() }
        appState.setBondedPeers(list)
        if (appState.selectedPeerAddress.value == null && list.isNotEmpty()) {
            selectPeer(list.first().address)
        }
    }

    fun selectPeer(address: String?) {
        val normalized = address?.uppercase()
        prefs.edit().putString(KEY_SELECTED_PEER, normalized).apply()
        appState.setSelectedPeer(normalized)
    }

    /** Run one connected RFCOMM session until the socket closes or errors. */
    suspend fun runSession(device: BluetoothDevice, link: RfcommLink) {
        val peerName = try {
            device.name ?: device.address
        } catch (_: SecurityException) {
            device.address
        }
        runSessionOnLink(
            peerAddress = device.address,
            peerName = peerName,
            link = link,
        )
    }

    /** Transport-agnostic session loop (unit-testable with an in-memory [PacketLink]). */
    internal suspend fun runSessionOnLink(
        peerAddress: String,
        peerName: String,
        link: PacketLink,
        heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS,
        heartbeatTimeoutMs: Long = HEARTBEAT_TIMEOUT_MS,
    ) {
        activeLink = link
        dispatcher = newDispatcher()
        appState.clearError()
        appState.setPeer(peerAddress, peerName)
        appState.setSessionReady(false)
        appState.setConnection(ConnectionStatus.CONNECTED)
        CommandTileHelper.refreshAllTiles(appContext)
        appState.log(TAG, "RFCOMM connected")

        val lastPacketAt = AtomicLong(System.currentTimeMillis())
        val heartbeatJob = scope.launch {
            while (isActive && !link.isClosed) {
                delay(heartbeatIntervalMs)
                if (link.isClosed) break
                val elapsed = System.currentTimeMillis() - lastPacketAt.get()
                if (elapsed >= heartbeatTimeoutMs) {
                    appState.log(TAG, "RFCOMM heartbeat timeout after ${elapsed}ms")
                    closeLinkQuietly(link)
                    break
                }
                val sentPing = runCatching { link.send(Packet(PING, JsonObject())) }.isSuccess
                if (!sentPing) {
                    closeLinkQuietly(link)
                    break
                }
            }
        }

        try {
            dispatcher.begin()?.let { link.send(it) }
            while (!link.isClosed) {
                val packet = link.receive()
                lastPacketAt.set(System.currentTimeMillis())
                handleIncoming(link, packet)
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            appState.log(TAG, "RFCOMM link closed: ${err.message ?: "eof"}")
        } finally {
            heartbeatJob.cancel()
            val aborted = abortActiveReceive()
            if (aborted != null) {
                appState.setTransfer(
                    TransferProgress(
                        aborted.transferId,
                        aborted.name,
                        TransferDirection.RECEIVE,
                        aborted.received,
                        aborted.size,
                        TransferState.FAILED,
                    ),
                )
            }
            outgoingReplies?.close()
            outgoingReplies = null
            activeSendId = null
            activeLink = null
            closeLinkQuietly(link)
            appState.setSessionReady(false)
            appState.setPeer(null, null)
            appState.setConnection(ConnectionStatus.OFFLINE)
            CommandTileHelper.refreshAllTiles(appContext)
        }
    }

    private fun closeLinkQuietly(link: PacketLink) {
        if (link is RfcommLink) {
            link.closeBlocking()
        } else {
            scope.launch { runCatching { link.close() } }
        }
    }

    fun disconnectCurrent() {
        activeLink?.let { closeLinkQuietly(it) }
    }

    fun sendClipboard(
        text: String?,
        sensitive: Boolean,
        automatic: Boolean = false,
    ): ClipboardSendOutcome {
        if (automatic && text != null && (text == lastReceived || text == lastSent)) {
            return ClipboardSendOutcome.SENT
        }
        val outcome = evaluateClipboardSend(
            text = text,
            sensitive = sensitive,
            enabled = appState.clipboardEnabled.value,
            connected = appState.connection.value == ConnectionStatus.CONNECTED,
        ) ?: ClipboardSendOutcome.SENT
        appState.setClipboardOutcome(outcome)
        if (outcome != ClipboardSendOutcome.SENT) {
            appState.log(TAG, "clipboard not sent: ${outcome.name.lowercase()}")
            return outcome
        }
        val payload = text ?: return ClipboardSendOutcome.NOTHING_TO_SEND
        val link = activeLink ?: return ClipboardSendOutcome.NOT_CONNECTED
        scope.launch {
            try {
                val body = JsonObject().apply { addProperty("text", payload) }
                link.send(Packet(CLIPBOARD, body))
                lastSent = payload
                lastReceived = null
                appState.log(TAG, "clipboard sent")
            } catch (_: Exception) {
                appState.log(TAG, "clipboard send failed")
            }
        }
        return ClipboardSendOutcome.SENT
    }

    fun setClipboardEnabled(enabled: Boolean) {
        appState.setClipboardEnabled(enabled)
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFICATIONS_ENABLED, enabled).apply()
        appState.setNotificationsEnabled(enabled)
    }

    fun setNotificationPackageMuted(pkg: String, muted: Boolean) {
        val current = appState.mutedNotificationPackages.value.toMutableSet()
        if (muted) current.add(pkg) else current.remove(pkg)
        val frozen = current.toSet()
        prefs.edit().putStringSet(KEY_MUTED_NOTIFICATION_PACKAGES, frozen).apply()
        appState.setMutedNotificationPackages(frozen)
    }

    fun sendNotification(
        id: String,
        appName: String,
        pkg: String,
        title: String,
        text: String,
    ) {
        if (!appState.notificationsEnabled.value) return
        if (pkg in appState.mutedNotificationPackages.value) return
        val link = activeLink ?: return
        if (appState.connection.value != ConnectionStatus.CONNECTED) return
        scope.launch {
            runCatching {
                val body = JsonObject().apply {
                    addProperty("id", truncateUtf16Safe(id, 256))
                    addProperty("app_name", truncateUtf16Safe(appName, 128))
                    addProperty("package", truncateUtf16Safe(pkg, 256))
                    addProperty("title", truncateUtf16Safe(title, 256))
                    addProperty("text", truncateUtf16Safe(text, 1024))
                }
                link.send(Packet(NOTIFICATION, body))
            }
        }
    }

    fun sendNotificationRemoved(id: String) {
        if (!appState.notificationsEnabled.value) return
        val link = activeLink ?: return
        if (appState.connection.value != ConnectionStatus.CONNECTED) return
        scope.launch {
            runCatching {
                val body = JsonObject().apply {
                    addProperty("id", truncateUtf16Safe(id, 256))
                }
                link.send(Packet(NOTIFICATION_REMOVED, body))
            }
        }
    }

    fun stopFindPhone() {
        findPhone.stop()
    }

    fun cancelTransfer() {
        sendCancelRequested.set(true)
        scope.launch {
            val rx = abortActiveReceive()
            if (rx != null) {
                appState.setTransfer(
                    TransferProgress(
                        rx.transferId,
                        rx.name,
                        TransferDirection.RECEIVE,
                        rx.received,
                        rx.size,
                        TransferState.CANCELLED,
                    ),
                )
                val body = JsonObject().apply { addProperty("transfer_id", rx.transferId) }
                runCatching { activeLink?.send(Packet(FILE_CANCEL, body)) }
            }
        }
    }

    /** Send a picked file over the active RFCOMM session. */
    fun sendFile(uri: Uri, name: String, size: Long) {
        sendFileSource(ContentUriFileSource(appContext.contentResolver, uri, name, size))
    }

    internal fun sendFileSource(source: FileSource) {
        val link = activeLink
        if (link == null) {
            (source as? Closeable)?.let { runCatching { it.close() } }
            appState.setError("closed")
            appState.log(TAG, "cannot send file: not connected")
            return
        }
        val name = source.name
        val size = source.size
        if (size < 0 || size > MAX_FILE_SIZE) {
            (source as? Closeable)?.let { runCatching { it.close() } }
            appState.setError(if (size > MAX_FILE_SIZE) "file_too_large" else "invalid_size")
            return
        }
        try {
            validateFileNameForSend(name)
        } catch (_: Exception) {
            (source as? Closeable)?.let { runCatching { it.close() } }
            appState.setError("invalid_name")
            return
        }
        if (!sendInProgress.compareAndSet(false, true)) {
            (source as? Closeable)?.let { runCatching { it.close() } }
            appState.setError("busy")
            appState.log(TAG, "cannot send file: another transfer is already in progress")
            return
        }
        scope.launch {
            val transferId = UUID.randomUUID().toString()
            val replies = Channel<Packet>(Channel.UNLIMITED)
            activeSendId = transferId
            outgoingReplies = replies
            sendCancelRequested.set(false)
            var offset = 0L
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                appState.setTransfer(
                    TransferProgress(transferId, name, TransferDirection.SEND, 0L, size, TransferState.OFFERING),
                )
                val offerBody = JsonObject().apply {
                    addProperty("transfer_id", transferId)
                    addProperty("name", name)
                    addProperty("size", size)
                    addProperty("mime", "application/octet-stream")
                }
                link.send(Packet(FILE_OFFER, offerBody))
                appState.setTransfer(
                    TransferProgress(transferId, name, TransferDirection.SEND, 0L, size, TransferState.AWAITING_ACCEPT),
                )

                val reply = withTimeoutOrNull(30_000L) { replies.receive() }
                    ?: throw IllegalStateException("timeout")
                if (reply.type == FILE_CANCEL) {
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, 0L, size, TransferState.CANCELLED),
                    )
                    return@launch
                }
                if (reply.type != FILE_ACCEPT) {
                    val reason = coerceErrorCode(jsonString(reply.body.get("reason")), "rejected")
                    appState.setError(reason)
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, 0L, size, TransferState.FAILED),
                    )
                    return@launch
                }

                val acceptedOffset = jsonInteger(reply.body.get("offset")) ?: 0L
                if (acceptedOffset != 0L) {
                    val cancelBody = JsonObject().apply { addProperty("transfer_id", transferId) }
                    runCatching { link.send(Packet(FILE_CANCEL, cancelBody)) }
                    appState.setError("invalid_offset")
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, 0L, size, TransferState.FAILED),
                    )
                    return@launch
                }

                while (offset < size) {
                    if (sendCancelRequested.get()) {
                        val cancelBody = JsonObject().apply { addProperty("transfer_id", transferId) }
                        runCatching { link.send(Packet(FILE_CANCEL, cancelBody)) }
                        appState.setTransfer(
                            TransferProgress(transferId, name, TransferDirection.SEND, offset, size, TransferState.CANCELLED),
                        )
                        return@launch
                    }
                    val chunk = source.readChunk(CHUNK_SIZE) ?: break
                    if (chunk.isEmpty()) break
                    digest.update(chunk)
                    val chunkBody = JsonObject().apply {
                        addProperty("transfer_id", transferId)
                        addProperty("offset", offset)
                    }
                    link.send(Packet(FILE_CHUNK, chunkBody, chunk))
                    offset += chunk.size
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, offset, size, TransferState.SENDING),
                    )
                }

                if (offset != size) {
                    val cancelBody = JsonObject().apply { addProperty("transfer_id", transferId) }
                    runCatching { link.send(Packet(FILE_CANCEL, cancelBody)) }
                    appState.setError("size_mismatch")
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, offset, size, TransferState.FAILED),
                    )
                    return@launch
                }

                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                val completeBody = JsonObject().apply {
                    addProperty("transfer_id", transferId)
                    addProperty("sha256", sha)
                }
                appState.setTransfer(
                    TransferProgress(transferId, name, TransferDirection.SEND, size, size, TransferState.VERIFYING),
                )
                link.send(Packet(FILE_COMPLETE, completeBody))

                val result = withTimeoutOrNull(30_000L) { replies.receive() }
                if (result?.type == FILE_CANCEL) {
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, size, size, TransferState.CANCELLED),
                    )
                    return@launch
                }
                val ok = result?.type == FILE_RESULT && jsonBoolean(result.body.get("ok")) == true
                if (ok) {
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, size, size, TransferState.COMPLETED),
                    )
                    appState.log(TAG, "file sent successfully")
                } else {
                    val err = coerceErrorCode(jsonString(result?.body?.get("error")), "transfer_failed")
                    appState.setError(err)
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, offset, size, TransferState.FAILED),
                    )
                }
            } catch (err: CancellationException) {
                appState.setTransfer(
                    TransferProgress(transferId, name, TransferDirection.SEND, offset, size, TransferState.CANCELLED),
                )
                throw err
            } catch (err: Exception) {
                appState.setError("transfer_failed")
                appState.setTransfer(
                    TransferProgress(transferId, name, TransferDirection.SEND, offset, size, TransferState.FAILED),
                )
                appState.log(TAG, "file send failed: ${err.message}")
            } finally {
                (source as? Closeable)?.let { runCatching { it.close() } }
                replies.close()
                if (outgoingReplies === replies) outgoingReplies = null
                if (activeSendId == transferId) activeSendId = null
                sendInProgress.set(false)
            }
        }
    }

    // --- incoming packet dispatch -----------------------------------------

    private suspend fun handleIncoming(link: PacketLink, packet: Packet) {
        when (packet.type) {
            CLIPBOARD -> applyClipboard(packet)
            COMMANDS_SYNC -> applyCommandsSync(packet)
            COMMAND_RESULT -> applyCommandResult(packet)
            FILE_OFFER -> handleFileOffer(link, packet)
            FILE_CHUNK -> handleFileChunk(link, packet)
            FILE_COMPLETE -> handleFileComplete(link, packet)
            FILE_CANCEL -> handleFileCancel(packet)
            FILE_ACCEPT, FILE_REJECT, FILE_RESULT -> {
                val tid = jsonString(packet.body.get("transfer_id"))
                val currentSend = activeSendId
                if (tid != null && currentSend != null && tid == currentSend) {
                    outgoingReplies?.trySend(packet)
                }
            }
            else -> dispatcher.onControl(packet)
        }
    }

    private fun applyClipboard(packet: Packet) {
        if (!appState.clipboardEnabled.value) return
        val text = jsonString(packet.body.get("text")) ?: return
        if (text.isEmpty() || text == lastSent || text == lastReceived) return
        if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_BYTES) return
        clipboard.writeText(text)
        lastReceived = text
        lastSent = null
        lastRemoteWriteMs = System.currentTimeMillis()
        appState.log(TAG, "clipboard received from PC")
    }

    private fun applyCommandsSync(packet: Packet) {
        val raw = packet.body.get("commands")
        if (raw == null || !raw.isJsonArray) return
        val arr = raw.asJsonArray
        val list = arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val obj = el.asJsonObject
            val id = jsonString(obj.get("id"))?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = jsonString(obj.get("name"))?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            RemoteCommand(id, name)
        }
        appState.setRemoteCommands(list)
        saveCachedCommands(list)
        CommandTileHelper.syncSlots(appContext, list.size)
        appState.log(TAG, "synced ${list.size} PC commands")
    }

    private fun applyCommandResult(packet: Packet) {
        val id = jsonString(packet.body.get("command_id")) ?: return
        val ok = jsonBoolean(packet.body.get("ok")) == true
        val msg = jsonString(packet.body.get("message"))
            ?: if (ok) "Executed" else "Failed"
        appState.setCommandResult(CommandFeedback(id, ok, msg))
        appState.log(TAG, "command $id result: ok=$ok $msg")
    }

    private suspend fun handleFileOffer(link: PacketLink, offer: Packet) {
        val transferId = jsonString(offer.body.get("transfer_id")) ?: return
        val busy = receiveMutex.withLock { activeReceive != null }
        if (busy) {
            sendReject(link, transferId, "busy")
            return
        }
        val rawName = jsonString(offer.body.get("name")) ?: ""
        val safeName = try {
            sanitizeFileName(rawName)
        } catch (_: Exception) {
            sendReject(link, transferId, "invalid_name")
            return
        }
        val size = jsonInteger(offer.body.get("size"))
        if (size == null || size < 0 || size > MAX_FILE_SIZE) {
            sendReject(link, transferId, if (size != null && size > MAX_FILE_SIZE) "file_too_large" else "invalid_size")
            return
        }
        val expectedSha = jsonString(offer.body.get("sha256"))?.lowercase()
        val sink = try {
            fileStore.create(safeName, size)
        } catch (_: Exception) {
            sendReject(link, transferId, "storage_error")
            return
        }
        val installed = receiveMutex.withLock {
            if (activeReceive != null) {
                false
            } else {
                activeReceive = ActiveReceive(transferId, safeName, size, expectedSha, sink)
                true
            }
        }
        if (!installed) {
            runCatching { sink.abort() }
            sendReject(link, transferId, "busy")
            return
        }
        val accept = JsonObject().apply {
            addProperty("transfer_id", transferId)
            addProperty("offset", 0L)
        }
        link.send(Packet(FILE_ACCEPT, accept))
        appState.setTransfer(
            TransferProgress(transferId, safeName, TransferDirection.RECEIVE, 0L, size, TransferState.RECEIVING),
        )
    }

    private suspend fun handleFileChunk(link: PacketLink, packet: Packet) {
        val tid = jsonString(packet.body.get("transfer_id")) ?: return
        var errorCode: String? = null
        var failedRx: ActiveReceive? = null
        var progressUpdate: TransferProgress? = null

        receiveMutex.withLock {
            val rx = activeReceive ?: return
            if (rx.transferId != tid) return
            val offset = jsonInteger(packet.body.get("offset"))
            if (offset != rx.received) {
                activeReceive = null
                failedRx = rx
                errorCode = "invalid_offset"
                return@withLock
            }
            if (packet.payload.isEmpty()) {
                activeReceive = null
                failedRx = rx
                errorCode = "empty_chunk"
                return@withLock
            }
            if (rx.received + packet.payload.size > rx.size) {
                activeReceive = null
                failedRx = rx
                errorCode = "size_mismatch"
                return@withLock
            }
            try {
                rx.sink.write(packet.payload)
                rx.digest.update(packet.payload)
                rx.received += packet.payload.size
                progressUpdate = TransferProgress(
                    rx.transferId,
                    rx.name,
                    TransferDirection.RECEIVE,
                    rx.received,
                    rx.size,
                    TransferState.RECEIVING,
                )
            } catch (_: Exception) {
                activeReceive = null
                failedRx = rx
                errorCode = "storage_error"
            }
        }

        if (failedRx != null && errorCode != null) {
            val rx = failedRx!!
            runCatching { rx.sink.abort() }
            appState.setTransfer(
                TransferProgress(rx.transferId, rx.name, TransferDirection.RECEIVE, rx.received, rx.size, TransferState.FAILED),
            )
            sendResult(link, rx.transferId, false, errorCode)
        } else if (progressUpdate != null) {
            appState.setTransfer(progressUpdate!!)
        }
    }

    private suspend fun handleFileComplete(link: PacketLink, packet: Packet) {
        val tid = jsonString(packet.body.get("transfer_id")) ?: return
        val rx = receiveMutex.withLock {
            val cur = activeReceive ?: return
            if (cur.transferId != tid) return
            activeReceive = null
            cur
        }
        if (rx.received != rx.size) {
            runCatching { rx.sink.abort() }
            appState.setTransfer(
                TransferProgress(rx.transferId, rx.name, TransferDirection.RECEIVE, rx.received, rx.size, TransferState.FAILED),
            )
            sendResult(link, rx.transferId, false, "size_mismatch")
            return
        }
        appState.setTransfer(
            TransferProgress(rx.transferId, rx.name, TransferDirection.RECEIVE, rx.size, rx.size, TransferState.VERIFYING),
        )
        val actualSha = rx.digest.digest().joinToString("") { "%02x".format(it) }
        val expected = jsonString(packet.body.get("sha256"))?.lowercase() ?: rx.expectedSha
        if (expected != null && expected != actualSha) {
            runCatching { rx.sink.abort() }
            sendResult(link, rx.transferId, false, "hash_mismatch")
            appState.setTransfer(
                TransferProgress(rx.transferId, rx.name, TransferDirection.RECEIVE, rx.received, rx.size, TransferState.FAILED),
            )
            return
        }
        try {
            rx.sink.finish(actualSha)
            sendResult(link, rx.transferId, true, null)
            appState.setTransfer(
                TransferProgress(rx.transferId, rx.name, TransferDirection.RECEIVE, rx.size, rx.size, TransferState.COMPLETED),
            )
            appState.log(TAG, "file received and verified")
        } catch (_: Exception) {
            runCatching { rx.sink.abort() }
            appState.setTransfer(
                TransferProgress(rx.transferId, rx.name, TransferDirection.RECEIVE, rx.received, rx.size, TransferState.FAILED),
            )
            sendResult(link, rx.transferId, false, "storage_error")
        }
    }

    private suspend fun handleFileCancel(packet: Packet) {
        val tid = jsonString(packet.body.get("transfer_id"))
        val aborted = receiveMutex.withLock {
            val rx = activeReceive
            if (rx != null && (tid == null || rx.transferId == tid)) {
                activeReceive = null
                rx
            } else {
                null
            }
        }
        if (aborted != null) {
            runCatching { aborted.sink.abort() }
            appState.setTransfer(
                TransferProgress(
                    aborted.transferId,
                    aborted.name,
                    TransferDirection.RECEIVE,
                    aborted.received,
                    aborted.size,
                    TransferState.CANCELLED,
                ),
            )
        }
        val currentSend = activeSendId
        if (currentSend != null && (tid == null || tid == currentSend)) {
            outgoingReplies?.trySend(packet)
        }
    }

    private suspend fun abortActiveReceive(): ActiveReceive? {
        val rx = receiveMutex.withLock {
            val cur = activeReceive
            activeReceive = null
            cur
        }
        if (rx != null) {
            runCatching { rx.sink.abort() }
        }
        return rx
    }

    private suspend fun sendReject(link: PacketLink, transferId: String, reason: String) {
        val body = JsonObject().apply {
            addProperty("transfer_id", transferId)
            addProperty("reason", reason)
        }
        link.send(Packet(FILE_REJECT, body))
    }

    private suspend fun sendResult(link: PacketLink, transferId: String, ok: Boolean, error: String?) {
        val body = JsonObject().apply {
            addProperty("transfer_id", transferId)
            addProperty("ok", ok)
            if (error != null) addProperty("error", error)
        }
        link.send(Packet(FILE_RESULT, body))
    }

    private fun newDispatcher(): ControlDispatcher =
        ControlDispatcher(
            appVersion = APP_VERSION,
            deviceName = Build.MODEL ?: "Android",
            effects = object : ControlDispatcher.Effects {
                override fun sendControl(packet: Packet) {
                    val link = activeLink ?: return
                    scope.launch { runCatching { link.send(packet) } }
                }

                override fun closeLink(errorCode: String) {
                    appState.setError(errorCode)
                    activeLink?.let { closeLinkQuietly(it) }
                }

                override fun sessionReady() {
                    appState.setSessionReady(true)
                    sendBatteryIfKnown()
                    CommandTileHelper.refreshAllTiles(appContext)
                }

                override fun peerError(code: String) {
                    appState.setError(code)
                    transfers.onPeerError(code)
                }

                override fun findPhone(durationSeconds: Double, volume: Double) {
                    findPhone.play(durationSeconds, volume)
                    appState.log(TAG, "find phone started")
                }

                override fun stopFindPhone() {
                    findPhone.stop()
                    appState.log(TAG, "find phone stopped")
                }

                override fun fileIncoming(transferId: String) {
                    // Unified RFCOMM carries file_offer directly on the same link.
                }

                override fun log(message: String) {
                    appState.log(TAG, message)
                }
            },
        )
}
