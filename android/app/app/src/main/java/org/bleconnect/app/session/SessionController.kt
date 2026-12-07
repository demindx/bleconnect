package org.bleconnect.app.session

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import com.google.gson.JsonObject
import java.util.concurrent.Executors
import org.bleconnect.app.ble.BlePeripheral
import org.bleconnect.app.data.ClipboardAdapter
import org.bleconnect.app.data.FindPhonePlayer
import org.bleconnect.app.protocol.CLIPBOARD
import org.bleconnect.app.protocol.MAX_CLIPBOARD_BYTES
import org.bleconnect.app.protocol.MessageAssembler
import org.bleconnect.app.protocol.BleFrame
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.protocol.decodeFrame
import org.bleconnect.app.protocol.encodeFrame
import org.bleconnect.app.protocol.encodePacketChunks
import org.bleconnect.app.protocol.jsonString
import org.bleconnect.app.rfcomm.TransferController
import org.bleconnect.app.state.AppState
import org.bleconnect.app.state.ConnectionStatus
import org.bleconnect.app.transfer.ClipboardSendOutcome
import org.bleconnect.app.transfer.evaluateClipboardSend

private const val TAG = "session"
private const val APP_VERSION = "0.1.0"

/**
 * Pattern: Facade
 * Where: session/SessionController.kt (this file)
 * Why: the UI, the foreground service, and the BLE callbacks all drive one
 *      session; a single entry point keeps transport ownership in the service
 *      (the UI never touches BlePeripheral), serializes every mutation on one
 *      executor thread, and lets the handshake rules stay in the pure
 *      protocol/Handshake class.
 * Rejected alternative: the Activity driving the peripheral directly - the
 *     transport would outlive the UI unpredictably and GATT callbacks would
 *     race with UI commands.
 */
class SessionController(
    private val appContext: Context,
    private val appState: AppState,
    private val clipboard: ClipboardAdapter,
    private val findPhone: FindPhonePlayer,
    private val transfers: TransferController,
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ble-session")
    }

    private var peripheral: BlePeripheral? = null
    private var device: BluetoothDevice? = null
    private var mtu = 23
    private var running = false

    private val assembler = MessageAssembler()
    private var nextMessageId = 1L
    private var lastSent: String? = null
    private var lastReceived: String? = null

    // The pure control dispatcher owns the handshake and the control-message
    // rules; hello is sent once per connection by onCentralConnected.
    private var dispatcher = newDispatcher()

    // --- lifecycle --------------------------------------------------------

    /** Called by the foreground service when the peripheral is ready. */
    fun attachPeripheral(value: BlePeripheral) {
        executor.execute {
            peripheral = value
            running = true
            dispatcher = newDispatcher()
            appState.setSessionReady(false)
            if (device == null) {
                appState.setConnection(ConnectionStatus.ADVERTISING)
            }
        }
    }

    /** Called by the foreground service on destroy. */
    fun detachPeripheral() {
        executor.execute {
            running = false
            device = null
            peripheral = null
            dispatcher = newDispatcher()
            appState.setSessionReady(false)
            appState.setConnection(ConnectionStatus.OFFLINE)
        }
    }

    /** Periodic tick: expire incomplete BLE messages (10 second timeout). */
    fun tick() {
        executor.execute { assembler.expire() }
    }

    // --- BLE peripheral callbacks (already serialized by the peripheral) --

    fun onStateChanged(state: BlePeripheral.State) {
        executor.execute {
            when (state) {
                BlePeripheral.State.ADVERTISING ->
                    if (appState.connection.value != ConnectionStatus.CONNECTED) {
                        appState.setConnection(ConnectionStatus.ADVERTISING)
                    }
                BlePeripheral.State.CONNECTED -> Unit // set in onCentralConnected
                BlePeripheral.State.STOPPED ->
                    appState.setConnection(ConnectionStatus.OFFLINE)
            }
        }
    }

    fun onCentralConnected(central: BluetoothDevice) {
        executor.execute {
            device = central
            appState.setConnection(ConnectionStatus.CONNECTED)
            appState.setPeer(central.address)
            appState.setSessionReady(false)
            dispatcher = newDispatcher()
            // Specification 8.6: hello exactly once after the link is established.
            dispatcher.begin()?.let { sendControlPacket(it) }
            appState.log(TAG, "central connected")
        }
    }

    fun onCentralDisconnected(central: BluetoothDevice) {
        executor.execute {
            if (device?.address == central.address) {
                device = null
                appState.setPeer(null)
                dispatcher = newDispatcher()
                appState.setSessionReady(false)
                appState.setConnection(
                    if (running) ConnectionStatus.ADVERTISING else ConnectionStatus.OFFLINE,
                )
                appState.log(TAG, "central disconnected")
            }
        }
    }

    fun onMtuChanged(central: BluetoothDevice, newMtu: Int) {
        executor.execute {
            if (device?.address == central.address) {
                mtu = newMtu
                appState.log(TAG, "ATT MTU negotiated: $newMtu")
            }
        }
    }

    fun onControlFrame(central: BluetoothDevice, value: ByteArray) {
        executor.execute { consumeFrame(central, value) }
    }

    fun onClipboardFrame(central: BluetoothDevice, value: ByteArray) {
        executor.execute { consumeFrame(central, value) }
    }

    fun onPeripheralError(message: String) {
        executor.execute {
            appState.setConnection(ConnectionStatus.ERROR)
            appState.log(TAG, message)
        }
    }

    fun onSubscriptionChanged(central: BluetoothDevice, subscribed: Boolean) {
        executor.execute {
            // Informational state for the interface; queued frames are kept
            // until the subscription exists (specification 8.7).
            appState.log(
                TAG,
                if (subscribed) {
                    "central subscribed for indications"
                } else {
                    "central not subscribed; frames queued"
                },
            )
        }
    }

    // --- outgoing ---------------------------------------------------------

    /**
     * The "Send clipboard" button path (specification 10.3): the Activity has
     * read the clip; all rules are applied here and the outcome is returned
     * synchronously for the UI. The frame itself is transmitted on the
     * session thread through the service-owned peripheral.
     */
    fun sendClipboard(text: String?, sensitive: Boolean): ClipboardSendOutcome {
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
        executor.execute {
            val central = device ?: return@execute
            try {
                val packet = Packet(
                    CLIPBOARD,
                    JsonObject().apply { addProperty("text", payload) },
                )
                val frames = encodePacketChunks(packet, nextMessageId(), mtu)
                lastSent = payload
                peripheral?.sendClipboard(central, frames.map(::encodeFrame))
                appState.log(TAG, "clipboard sent")
            } catch (error: Exception) {
                appState.log(TAG, "clipboard send failed")
            }
        }
        return ClipboardSendOutcome.SENT
    }

    fun setClipboardEnabled(enabled: Boolean) {
        executor.execute { appState.setClipboardEnabled(enabled) }
    }

    fun stopFindPhone() {
        executor.execute { findPhone.stop() }
    }

    fun cancelTransfer() {
        executor.execute { transfers.cancelTransfer() }
    }

    /** Send the picked file to the bonded peer (phone to PC). */
    fun sendFile(uri: android.net.Uri, name: String, size: Long) {
        executor.execute {
            val address = device?.address
            if (address == null) {
                appState.log(TAG, "cannot send: no connected peer")
                appState.setError("closed")
                return@execute
            }
            transfers.sendFile(address, uri, name, size)
        }
    }

    // --- incoming ---------------------------------------------------------

    private fun consumeFrame(central: BluetoothDevice, value: ByteArray) {
        val frame: BleFrame = try {
            decodeFrame(value)
        } catch (error: Exception) {
            appState.log(TAG, "dropped malformed frame")
            return
        }
        val packet = try {
            assembler.add(frame)
        } catch (error: Exception) {
            appState.log(TAG, "frame reassembly failed")
            return
        } ?: return

        // Traffic before the handshake completes is allowed (specification 8.6).
        when (packet.type) {
            CLIPBOARD -> applyClipboard(packet)
            else -> dispatcher.onControl(packet)
        }
    }

    private fun applyClipboard(packet: Packet) {
        if (!appState.clipboardEnabled.value) {
            appState.log(TAG, "clipboard received while paused; dropped")
            return
        }
        val text = jsonString(packet.body.get("text")) ?: return
        if (text.isEmpty()) return
        if (text == lastSent || text == lastReceived) {
            appState.log(TAG, "clipboard echo suppressed")
            return
        }
        if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_BYTES) {
            appState.log(TAG, "clipboard text too large; dropped")
            return
        }
        clipboard.writeText(text)
        lastReceived = text
        appState.log(TAG, "clipboard received")
    }

    private fun sendControlPacket(packet: Packet) {
        val central = device ?: return
        try {
            val frames = encodePacketChunks(packet, nextMessageId(), mtu)
            peripheral?.sendControl(central, frames.map(::encodeFrame))
        } catch (error: Exception) {
            appState.log(TAG, "cannot send ${packet.type}")
        }
    }

    private fun nextMessageId(): Long {
        val id = nextMessageId
        nextMessageId = if (id >= 0xFFFFFFFFL) 1L else id + 1
        return id
    }

    private fun newDispatcher(): ControlDispatcher =
        ControlDispatcher(
            appVersion = APP_VERSION,
            deviceName = Build.MODEL,
            effects = object : ControlDispatcher.Effects {
                override fun sendControl(packet: Packet) = sendControlPacket(packet)

                override fun closeLink(errorCode: String) {
                    appState.setError(errorCode)
                    device?.let { peripheral?.closeCentral(it) }
                }

                override fun sessionReady() {
                    appState.setSessionReady(true)
                }

                override fun peerError(code: String) {
                    // Abort the active transfer with the received code and
                    // surface it; the session itself stays alive (8.6/9.3).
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
                    val address = device?.address
                    if (address != null) {
                        appState.log(TAG, "incoming file wake hint")
                        transfers.receiveFrom(address)
                    } else {
                        appState.log(TAG, "file_incoming without a connection dropped")
                    }
                }

                override fun log(message: String) {
                    appState.log(TAG, message)
                }
            },
        )
}
