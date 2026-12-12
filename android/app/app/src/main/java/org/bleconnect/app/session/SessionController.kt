package org.bleconnect.app.session

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.Uri
import android.os.Build
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.bleconnect.app.data.ClipboardAdapter
import org.bleconnect.app.data.ContentUriFileSource
import org.bleconnect.app.data.FindPhonePlayer
import org.bleconnect.app.data.MediaStoreFileStore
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
import org.bleconnect.app.protocol.Packet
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
import org.bleconnect.app.transfer.TransferDirection
import org.bleconnect.app.transfer.TransferProgress
import org.bleconnect.app.transfer.TransferState
import org.bleconnect.app.transfer.evaluateClipboardSend
import org.bleconnect.app.transfer.sanitizeFileName

private const val TAG = "session"
private const val APP_VERSION = "0.2.0"
private const val PREFS_NAME = "bleconnect_prefs"
private const val KEY_SELECTED_PEER = "selected_peer"
private const val KEY_REMOTE_COMMANDS = "remote_commands"
private const val KEY_NOTIFICATIONS_ENABLED = "notifications_enabled"
private const val KEY_MUTED_NOTIFICATION_PACKAGES = "muted_notification_packages"
private const val CHUNK_SIZE = 64 * 1024
private const val MAX_FILE_SIZE = 1024L * 1024L * 1024L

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
    private val transfers: TransferController,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fileStore = MediaStoreFileStore(appContext)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var activeLink: RfcommLink? = null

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
    private var activeReceive: ActiveReceive? = null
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
        activeLink = link
        dispatcher = newDispatcher()
        appState.clearError()
        appState.setPeer(device.address, peerName)
        appState.setSessionReady(false)
        appState.setConnection(ConnectionStatus.CONNECTED)
        appState.log(TAG, "RFCOMM connected")

        try {
            dispatcher.begin()?.let { link.send(it) }
            while (!link.isClosed) {
                val packet = link.receive()
                handleIncoming(link, packet)
            }
        } catch (err: Exception) {
            appState.log(TAG, "RFCOMM link closed: ${err.message ?: "eof"}")
        } finally {
            abortActiveReceive()
            outgoingReplies?.close()
            outgoingReplies = null
            activeLink = null
            link.closeBlocking()
            appState.setSessionReady(false)
            appState.setPeer(null, null)
            appState.setConnection(ConnectionStatus.OFFLINE)
            CommandTileHelper.refreshAllTiles(appContext)
        }
    }

    fun disconnectCurrent() {
        activeLink?.closeBlocking()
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
                lastSent = payload
                val body = JsonObject().apply { addProperty("text", payload) }
                link.send(Packet(CLIPBOARD, body))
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
                    addProperty("id", id.take(256))
                    addProperty("app_name", appName.take(128))
                    addProperty("package", pkg.take(256))
                    addProperty("title", title.take(256))
                    addProperty("text", text.take(1024))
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
                    addProperty("id", id.take(256))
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
            val rx = activeReceive
            if (rx != null) {
                abortActiveReceive()
                val body = JsonObject().apply { addProperty("transfer_id", rx.transferId) }
                runCatching { activeLink?.send(Packet(FILE_CANCEL, body)) }
            }
        }
    }

    /** Send a picked file over the active RFCOMM session. */
    fun sendFile(uri: Uri, name: String, size: Long) {
        val link = activeLink
        if (link == null) {
            appState.setError("closed")
            appState.log(TAG, "cannot send file: not connected")
            return
        }
        if (size > MAX_FILE_SIZE) {
            appState.setError("file_too_large")
            return
        }
        scope.launch {
            val transferId = UUID.randomUUID().toString()
            val replies = Channel<Packet>(Channel.UNLIMITED)
            outgoingReplies = replies
            sendCancelRequested.set(false)
            try {
                val source = ContentUriFileSource(appContext.contentResolver, uri, name, size)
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

                val reply = withTimeoutOrNull(30_000L) { replies.receive() }
                    ?: throw IllegalStateException("timeout")
                if (reply.type != FILE_ACCEPT) {
                    val reason = jsonString(reply.body.get("reason")) ?: "rejected"
                    appState.setError(reason)
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, 0L, size, TransferState.FAILED),
                    )
                    return@launch
                }

                var offset = jsonInteger(reply.body.get("offset")) ?: 0L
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

                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                val completeBody = JsonObject().apply {
                    addProperty("transfer_id", transferId)
                    addProperty("sha256", sha)
                }
                link.send(Packet(FILE_COMPLETE, completeBody))

                val result = withTimeoutOrNull(30_000L) { replies.receive() }
                val ok = result?.type == FILE_RESULT && result.body.get("ok")?.asBoolean == true
                if (ok) {
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, size, size, TransferState.COMPLETED),
                    )
                    appState.log(TAG, "file sent successfully")
                } else {
                    val err = result?.body?.get("error")?.asString ?: "transfer_failed"
                    appState.setError(err)
                    appState.setTransfer(
                        TransferProgress(transferId, name, TransferDirection.SEND, offset, size, TransferState.FAILED),
                    )
                }
            } catch (err: Exception) {
                appState.setError("transfer_failed")
                appState.log(TAG, "file send failed: ${err.message}")
            } finally {
                replies.close()
                if (outgoingReplies === replies) outgoingReplies = null
            }
        }
    }

    // --- incoming packet dispatch -----------------------------------------

    private suspend fun handleIncoming(link: RfcommLink, packet: Packet) {
        when (packet.type) {
            CLIPBOARD -> applyClipboard(packet)
            COMMANDS_SYNC -> applyCommandsSync(packet)
            COMMAND_RESULT -> applyCommandResult(packet)
            FILE_OFFER -> handleFileOffer(link, packet)
            FILE_CHUNK -> handleFileChunk(link, packet)
            FILE_COMPLETE -> handleFileComplete(link, packet)
            FILE_CANCEL -> handleFileCancel(packet)
            FILE_ACCEPT, FILE_REJECT, FILE_RESULT -> outgoingReplies?.trySend(packet)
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
        lastRemoteWriteMs = System.currentTimeMillis()
        appState.log(TAG, "clipboard received from PC")
    }

    private fun applyCommandsSync(packet: Packet) {
        val arr = packet.body.getAsJsonArray("commands") ?: return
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
        val ok = packet.body.get("ok")?.asBoolean == true
        val msg = jsonString(packet.body.get("message"))
            ?: if (ok) "Executed" else "Failed"
        appState.setCommandResult(CommandFeedback(id, ok, msg))
        appState.log(TAG, "command $id result: ok=$ok $msg")
    }

    private suspend fun handleFileOffer(link: RfcommLink, offer: Packet) {
        val transferId = jsonString(offer.body.get("transfer_id")) ?: return
        if (activeReceive != null) {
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
        activeReceive = ActiveReceive(transferId, safeName, size, expectedSha, sink)
        val accept = JsonObject().apply {
            addProperty("transfer_id", transferId)
            addProperty("offset", 0L)
        }
        link.send(Packet(FILE_ACCEPT, accept))
        appState.setTransfer(
            TransferProgress(transferId, safeName, TransferDirection.RECEIVE, 0L, size, TransferState.RECEIVING),
        )
    }

    private suspend fun handleFileChunk(link: RfcommLink, packet: Packet) {
        val rx = activeReceive ?: return
        val offset = jsonInteger(packet.body.get("offset"))
        if (offset != rx.received) {
            abortActiveReceive()
            sendResult(link, rx.transferId, false, "invalid_offset")
            return
        }
        if (packet.payload.isEmpty() || rx.received + packet.payload.size > rx.size) {
            abortActiveReceive()
            sendResult(link, rx.transferId, false, "size_mismatch")
            return
        }
        try {
            rx.sink.write(packet.payload)
            rx.digest.update(packet.payload)
            rx.received += packet.payload.size
            appState.setTransfer(
                TransferProgress(rx.transferId, rx.name, TransferDirection.RECEIVE, rx.received, rx.size, TransferState.RECEIVING),
            )
        } catch (_: Exception) {
            abortActiveReceive()
            sendResult(link, rx.transferId, false, "storage_error")
        }
    }

    private suspend fun handleFileComplete(link: RfcommLink, packet: Packet) {
        val rx = activeReceive ?: return
        activeReceive = null
        if (rx.received != rx.size) {
            runCatching { rx.sink.abort() }
            sendResult(link, rx.transferId, false, "size_mismatch")
            return
        }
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
            sendResult(link, rx.transferId, false, "storage_error")
        }
    }

    private suspend fun handleFileCancel(packet: Packet) {
        val rx = activeReceive
        if (rx != null) {
            abortActiveReceive()
            appState.setTransfer(
                TransferProgress(rx.transferId, rx.name, TransferDirection.RECEIVE, rx.received, rx.size, TransferState.CANCELLED),
            )
        }
        outgoingReplies?.trySend(packet)
    }

    private suspend fun abortActiveReceive() {
        val rx = activeReceive
        activeReceive = null
        if (rx != null) {
            runCatching { rx.sink.abort() }
        }
    }

    private suspend fun sendReject(link: RfcommLink, transferId: String, reason: String) {
        val body = JsonObject().apply {
            addProperty("transfer_id", transferId)
            addProperty("reason", reason)
        }
        link.send(Packet(FILE_REJECT, body))
    }

    private suspend fun sendResult(link: RfcommLink, transferId: String, ok: Boolean, error: String?) {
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
            deviceName = Build.MODEL,
            effects = object : ControlDispatcher.Effects {
                override fun sendControl(packet: Packet) {
                    val link = activeLink ?: return
                    scope.launch { runCatching { link.send(packet) } }
                }

                override fun closeLink(errorCode: String) {
                    appState.setError(errorCode)
                    activeLink?.closeBlocking()
                }

                override fun sessionReady() {
                    appState.setSessionReady(true)
                    sendBatteryIfKnown()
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
