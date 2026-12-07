package org.bleconnect.app.session

import com.google.gson.JsonObject
import org.bleconnect.app.protocol.ERROR
import org.bleconnect.app.protocol.FILE_INCOMING
import org.bleconnect.app.protocol.FIND_PHONE
import org.bleconnect.app.protocol.FIND_PHONE_STOP
import org.bleconnect.app.protocol.HELLO
import org.bleconnect.app.protocol.HELLO_ACK
import org.bleconnect.app.protocol.Handshake
import org.bleconnect.app.protocol.HandshakeAction
import org.bleconnect.app.protocol.PING
import org.bleconnect.app.protocol.PONG
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.protocol.ProtocolJson
import org.bleconnect.app.protocol.SESSION_ENDING_ERROR_CODES
import org.bleconnect.app.protocol.coerceErrorCodeMember
import org.bleconnect.app.protocol.jsonInteger
import org.bleconnect.app.protocol.jsonString

/*
Pattern: Command -> effect callbacks (Ports and Adapters)
Where: session/ControlDispatcher.kt (this file)
Why: the control-message rules of specification 8.6 - heartbeat pong with the
     same ts, error handling on both transports, handshake actions - are pure
     message logic; routing side effects through a small Effects interface
     keeps them unit testable without a GATT server while SessionController
     supplies the Android effects (indications, find-phone, transfer abort).
Rejected alternative: keeping the logic inside SessionController - it depends
     on BluetoothDevice, ClipboardManager, and MediaPlayer, so a real device
     would be required to prove a ping is answered.
*/

/**
 * Pure dispatch of incoming BLE control packets. Android-free; the host
 * supplies effects. Traffic is never gated on the handshake (8.6).
 */
class ControlDispatcher(
    appVersion: String,
    deviceName: String,
    private val effects: Effects,
) {
    /** Side effects the host performs; the dispatcher only decides what. */
    interface Effects {
        /** Queue a control packet to the peer over the control characteristic. */
        fun sendControl(packet: Packet)

        /** Close the link (handshake rejection or a session-ending error). */
        fun closeLink(errorCode: String)

        /** The peer completed the handshake; expose "ready" to the UI. */
        fun sessionReady()

        /** A peer `error`: abort the active transfer with the code and surface it. */
        fun peerError(code: String)

        fun findPhone(durationSeconds: Double, volume: Double)

        fun stopFindPhone()

        /** BLE `file_incoming` wake hint with its transfer_id. */
        fun fileIncoming(transferId: String)

        fun log(message: String)
    }

    private val handshake = Handshake(appVersion, deviceName)

    val ready: Boolean
        get() = handshake.ready

    /** The greeting to send exactly once after the link is established. */
    fun begin(): Packet? = handshake.begin()

    /** Dispatch one incoming control packet. */
    fun onControl(packet: Packet) {
        // Handshake first: it reacts only to hello/hello_ack and never gates
        // the rest of the dispatch (specification 8.6).
        val actions = handshake.onControl(packet)
        if (actions.isNotEmpty()) {
            for (action in actions) {
                when (action) {
                    is HandshakeAction.Send -> effects.sendControl(action.packet)
                    is HandshakeAction.CloseLink -> {
                        effects.log("handshake rejected: ${action.errorCode}")
                        effects.closeLink(action.errorCode)
                    }
                    HandshakeAction.Ready -> {
                        effects.log("session ready")
                        effects.sessionReady()
                    }
                }
            }
            return
        }

        when (packet.type) {
            // Specification 7.3/8.6: pong carries the same ts as the ping.
            PING -> effects.sendControl(pongFor(packet))
            PONG -> Unit
            FIND_PHONE -> {
                val duration = jsonInteger(packet.body.get("duration_s"))?.toDouble()
                    ?: DEFAULT_FIND_PHONE_DURATION_S
                val volume = numberMember(packet.body.get("volume"))
                    ?: DEFAULT_FIND_PHONE_VOLUME
                effects.findPhone(duration, volume)
            }
            FIND_PHONE_STOP -> effects.stopFindPhone()
            FILE_INCOMING -> {
                val transferId = jsonString(packet.body.get("transfer_id"))
                if (transferId.isNullOrEmpty()) {
                    effects.log("file_incoming without transfer_id dropped")
                } else {
                    effects.fileIncoming(transferId)
                }
            }
            ERROR -> {
                // Free-form text lives only in error.message; the code is
                // coerced by the shared helper: a non-string is malformed
                // (protocol_error, session-ending), an unknown string is a
                // newer peer (transfer_failed, link stays open) (8.6/14).
                val code = coerceErrorCodeMember(packet.body.get("code"))
                effects.log("peer reported error: $code")
                // Deliver the error first (abort transfer + surface in UI)...
                effects.peerError(code)
                // ...then, for the session-ending codes, close the link
                // because the session cannot continue (8.6/14.1).
                if (code in SESSION_ENDING_ERROR_CODES) {
                    effects.closeLink(code)
                }
            }
            HELLO, HELLO_ACK ->
                // Always answered by the handshake above; nothing left to do.
                Unit
            else -> effects.log("unknown control packet dropped")
        }
    }

    private fun pongFor(ping: Packet): Packet {
        // Clarified 8.6: ts must be an integer; a missing or non-integer ts
        // yields a pong without the member - never an error, never a close.
        // The raw element is echoed so the exact integer text is preserved.
        val ts = ping.body.get("ts")
        val integerTs = if (ts != null && ProtocolJson.isJsonInteger(ts)) ts else null
        return Packet(
            PONG,
            JsonObject().apply {
                if (integerTs != null) {
                    add("ts", integerTs)
                }
            },
        )
    }

    private fun numberMember(element: com.google.gson.JsonElement?): Double? {
        if (element == null || !element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (!primitive.isNumber || primitive.isString) return null
        return primitive.asString.toDoubleOrNull()
    }

    companion object {
        const val DEFAULT_FIND_PHONE_DURATION_S = 30.0
        const val DEFAULT_FIND_PHONE_VOLUME = 1.0
    }
}
