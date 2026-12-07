package org.bleconnect.app.protocol

import com.google.gson.JsonArray
import com.google.gson.JsonObject

// BLE session handshake, specification 8.6. Pure logic: no Android classes,
// so the negotiation is unit testable without a device.

/** The supported BLE session protocol version (specification 8.6). */
const val SESSION_PROTOCOL_VERSION = 1

/** What the session must do with the result of [Handshake.onControl]. */
sealed class HandshakeAction {
    /** Send a control packet (greeting or error). */
    data class Send(val packet: Packet) : HandshakeAction()

    /** Close the link because the peer reported an unusable protocol version. */
    data class CloseLink(val errorCode: String) : HandshakeAction()

    /** The peer completed the handshake; the session is ready. */
    object Ready : HandshakeAction()
}

/**
 * Pattern: State
 * Where: protocol/Handshake.kt (this file); driven by
 *        session/SessionController.kt
 * Why: the handshake has explicit outcomes (hello sent once, greeting
 *      answered, ready, version rejected) that must behave identically on
 *      every link and must be testable without Bluetooth; keeping the rules
 *      pure makes "hello exactly once" and "not a gate" enforceable in unit
 *      tests.
 * Rejected alternative: spreading the rules over GATT callbacks - the
 *     once-only and not-a-gate properties would be invisible to tests.
 *
 * The handshake negotiates the version and is not a gate: packets other than
 * `hello`/`hello_ack` return no actions and never block the session.
 */
class Handshake(
    private val appVersion: String,
    private val deviceName: String,
    private val capabilities: List<String> = DEFAULT_CAPABILITIES,
) {
    var ready: Boolean = false
        private set

    private var helloSent: Boolean = false

    /** The greeting to send exactly once after the link is established. */
    fun begin(): Packet? {
        if (helloSent) return null
        helloSent = true
        return greeting(HELLO)
    }

    /** Observe one incoming control packet and return the actions to take. */
    fun onControl(packet: Packet): List<HandshakeAction> = when (packet.type) {
        HELLO -> respondToGreeting(packet, ackType = HELLO_ACK)
        HELLO_ACK -> respondToGreeting(packet, ackType = null)
        else -> emptyList()
    }

    private fun respondToGreeting(packet: Packet, ackType: String?): List<HandshakeAction> {
        // One helper for member presence/types so "malformed" (protocol_error)
        // and "wrong version" (unsupported_version) can never be confused.
        val problem = greetingProblem(packet)
        if (problem != null) {
            return listOf(
                HandshakeAction.Send(errorPacket("protocol_error", problem)),
                HandshakeAction.CloseLink("protocol_error"),
            )
        }
        val protocol = jsonInteger(packet.body.get("protocol"))
            ?: error("validated greeting must carry an integer protocol")
        return when {
            protocol != SESSION_PROTOCOL_VERSION.toLong() -> listOf(
                HandshakeAction.Send(errorPacket("unsupported_version", "unsupported session protocol")),
                HandshakeAction.CloseLink("unsupported_version"),
            )
            ackType != null -> listOf(HandshakeAction.Send(greeting(ackType)))
            else -> {
                ready = true
                listOf(HandshakeAction.Ready)
            }
        }
    }

    /**
     * Validate the four required greeting members (specification 8.6):
     * `protocol` an integer (booleans rejected), `app_version` and
     * `device_name` strings, `capabilities` an array of strings. Returns null
     * when the greeting is well-formed, otherwise the problem description.
     */
    private fun greetingProblem(packet: Packet): String? {
        val body = packet.body
        if (!ProtocolJson.isJsonInteger(body.get("protocol"))) {
            return "protocol must be an integer"
        }
        if (jsonString(body.get("app_version")) == null) {
            return "app_version must be a string"
        }
        if (jsonString(body.get("device_name")) == null) {
            return "device_name must be a string"
        }
        val capabilities = body.get("capabilities")
        if (capabilities == null || !capabilities.isJsonArray) {
            return "capabilities must be an array"
        }
        for (element in capabilities.asJsonArray) {
            if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
                return "capabilities must contain only strings"
            }
        }
        return null
    }

    private fun greeting(type: String): Packet =
        Packet(type, greetingBody())

    private fun greetingBody(): JsonObject = JsonObject().apply {
        addProperty("protocol", SESSION_PROTOCOL_VERSION)
        addProperty("app_version", appVersion)
        addProperty("device_name", deviceName)
        add("capabilities", JsonArray().apply {
            for (capability in capabilities) add(capability)
        })
    }

    companion object {
        val DEFAULT_CAPABILITIES: List<String> =
            listOf("clipboard", "file", "find_phone", "ime")
    }
}

/** An `error` control packet: `code` from specification 14, optional free text. */
fun errorPacket(code: String, message: String? = null): Packet =
    Packet(ERROR, jsonObjectOf("code" to stringValue(code)).apply {
        if (message != null) addProperty("message", message)
    })
