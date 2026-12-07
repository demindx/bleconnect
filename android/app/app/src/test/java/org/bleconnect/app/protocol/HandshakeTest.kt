package org.bleconnect.app.protocol

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandshakeTest {
    private fun handshake() = Handshake(appVersion = "0.1.0", deviceName = "Pixel")

    private fun greeting(type: String, protocol: Int = 1): Packet =
        Packet(
            type,
            JsonObject().apply {
                addProperty("protocol", protocol)
                addProperty("app_version", "1.2.3")
                addProperty("device_name", "LinuxBox")
                add("capabilities", com.google.gson.JsonArray().apply {
                    add("clipboard")
                    add("file")
                })
            },
        )

    @Test
    fun beginSendsHelloExactlyOnce() {
        val handshake = handshake()
        val hello = handshake.begin()
        assertNotNull(hello)
        assertEquals(HELLO, hello!!.type)
        // All four members are present, in message-table order.
        val members = hello.body.keySet().toList()
        assertEquals(listOf("protocol", "app_version", "device_name", "capabilities"), members)
        assertEquals(1, hello.body.get("protocol").asInt)
        assertEquals("0.1.0", hello.body.get("app_version").asString)
        assertEquals("Pixel", hello.body.get("device_name").asString)
        val capabilities = hello.body.getAsJsonArray("capabilities").map { it.asString }
        assertEquals(listOf("clipboard", "file", "find_phone", "ime"), capabilities)
        // Exactly once per link.
        assertNull(handshake.begin())
        assertNull(handshake.begin())
    }

    @Test
    fun helloIsAnsweredWithAckCarryingTheSameMembers() {
        val handshake = handshake()
        val actions = handshake.onControl(greeting(HELLO))
        assertEquals(1, actions.size)
        val send = actions[0] as HandshakeAction.Send
        assertEquals(HELLO_ACK, send.packet.type)
        assertEquals(
            listOf("protocol", "app_version", "device_name", "capabilities"),
            send.packet.body.keySet().toList(),
        )
        assertEquals(1, send.packet.body.get("protocol").asInt)
        // Clarified 8.6: the ack carries the RESPONDER's own four values,
        // not the peer's greeting echoed back.
        assertEquals("0.1.0", send.packet.body.get("app_version").asString)
        assertEquals("Pixel", send.packet.body.get("device_name").asString)
        assertFalse(handshake.ready)
    }

    @Test
    fun helloAckMarksSessionReady() {
        val handshake = handshake()
        assertFalse(handshake.ready)
        val actions = handshake.onControl(greeting(HELLO_ACK))
        assertEquals(listOf<HandshakeAction>(HandshakeAction.Ready), actions)
        assertTrue(handshake.ready)
    }

    @Test
    fun mismatchedProtocolIsRejectedWithUnsupportedVersionAndClose() {
        val handshake = handshake()
        for (type in listOf(HELLO, HELLO_ACK)) {
            val fresh = handshake()
            val actions = fresh.onControl(greeting(type, protocol = 2))
            assertEquals(2, actions.size)
            val send = actions[0] as HandshakeAction.Send
            assertEquals(ERROR, send.packet.type)
            assertEquals("unsupported_version", send.packet.body.get("code").asString)
            val close = actions[1] as HandshakeAction.CloseLink
            assertEquals("unsupported_version", close.errorCode)
            assertFalse(fresh.ready)
        }
        // A non-integer protocol is rejected the same way (protocol_error).
        val bad = handshake()
        val packet = Packet(
            HELLO,
            JsonObject().apply { addProperty("protocol", "one") },
        )
        val actions = bad.onControl(packet)
        assertEquals("protocol_error", (actions[0] as HandshakeAction.Send).packet.body.get("code").asString)
        assertEquals("protocol_error", (actions[1] as HandshakeAction.CloseLink).errorCode)
    }

    @Test
    fun everyGreetingMemberIsRequiredAndTypeChecked() {
        // Clarified 8.6: protocol integer, app_version string, device_name
        // string, capabilities array of strings - all four required; any
        // violation is protocol_error and closes the link.
        val violations = listOf(
            "missing protocol" to { b: JsonObject -> b.remove("protocol") },
            "protocol as string" to { b: JsonObject -> b.add("protocol", com.google.gson.JsonPrimitive("1")) },
            "protocol as boolean" to { b: JsonObject -> b.add("protocol", com.google.gson.JsonPrimitive(true)) },
            "protocol as float" to { b: JsonObject -> b.add("protocol", com.google.gson.JsonPrimitive(1.0)) },
            "missing app_version" to { b: JsonObject -> b.remove("app_version") },
            "app_version as number" to { b: JsonObject -> b.add("app_version", com.google.gson.JsonPrimitive(1)) },
            "missing device_name" to { b: JsonObject -> b.remove("device_name") },
            "device_name as boolean" to { b: JsonObject -> b.add("device_name", com.google.gson.JsonPrimitive(false)) },
            "missing capabilities" to { b: JsonObject -> b.remove("capabilities") },
            "capabilities as string" to { b: JsonObject -> b.add("capabilities", com.google.gson.JsonPrimitive("clipboard")) },
            "capabilities with a number" to { b: JsonObject -> b.add("capabilities", com.google.gson.JsonArray().apply { add(com.google.gson.JsonPrimitive(1)) }) },
            "capabilities with null" to { b: JsonObject -> b.add("capabilities", com.google.gson.JsonArray().apply { add(com.google.gson.JsonNull.INSTANCE) }) },
        )
        for ((label, breakGreeting) in violations) {
            for (type in listOf(HELLO, HELLO_ACK)) {
                val handshake = handshake()
                val body = JsonObject().apply {
                    addProperty("protocol", 1)
                    addProperty("app_version", "1.2.3")
                    addProperty("device_name", "LinuxBox")
                    add("capabilities", com.google.gson.JsonArray().apply {
                        add("clipboard")
                        add("file")
                    })
                }
                breakGreeting(body)
                val actions = handshake.onControl(Packet(type, body))
                assertEquals("$label ($type): error", 2, actions.size)
                val send = actions[0] as HandshakeAction.Send
                assertEquals("$label ($type): code", "protocol_error", send.packet.body.get("code").asString)
                val close = actions[1] as HandshakeAction.CloseLink
                assertEquals("$label ($type): close", "protocol_error", close.errorCode)
                assertFalse("$label ($type): not ready", handshake.ready)
            }
        }
    }

    @Test
    fun malformedGreetingWinsOverWrongVersion() {
        // A greeting that is malformed AND carries protocol 2 is answered
        // with protocol_error: member validation runs first, so the two
        // failure modes can never be confused (the Python reference answers
        // protocol_error because the malformed greeting is the more specific
        // failure).
        val missingMembers = handshake()
        val body = JsonObject().apply {
            addProperty("protocol", 2)
            add("capabilities", com.google.gson.JsonArray().apply { add("clipboard") })
            // app_version and device_name missing.
        }
        val actions = missingMembers.onControl(Packet(HELLO, body))
        assertEquals("protocol_error", (actions[0] as HandshakeAction.Send).packet.body.get("code").asString)
        assertEquals("protocol_error", (actions[1] as HandshakeAction.CloseLink).errorCode)
        assertFalse(missingMembers.ready)

        // Wrong TYPE (app_version as a number) plus protocol 2: malformed
        // still wins over unsupported_version.
        val wrongType = handshake()
        val typedBody = JsonObject().apply {
            addProperty("protocol", 2)
            addProperty("app_version", 123)
            addProperty("device_name", "LinuxBox")
            add("capabilities", com.google.gson.JsonArray().apply { add("clipboard") })
        }
        val typedActions = wrongType.onControl(Packet(HELLO_ACK, typedBody))
        assertEquals(2, typedActions.size)
        assertEquals(
            "protocol_error",
            (typedActions[0] as HandshakeAction.Send).packet.body.get("code").asString,
        )
        assertEquals(
            "protocol_error",
            (typedActions[1] as HandshakeAction.CloseLink).errorCode,
        )
        assertFalse(wrongType.ready)
    }

    @Test
    fun trafficBeforeHandshakeIsNotGated() {
        val handshake = handshake()
        // Ping and clipboard traffic produce no handshake actions and do not
        // change the ready state: the handshake never blocks the session.
        val ping = Packet(PING, JsonObject().apply { addProperty("ts", 42) })
        assertEquals(emptyList<HandshakeAction>(), handshake.onControl(ping))
        assertFalse(handshake.ready)

        val clipboard = Packet(
            CLIPBOARD,
            JsonObject().apply { addProperty("text", "hello") },
        )
        assertEquals(emptyList<HandshakeAction>(), handshake.onControl(clipboard))
        assertFalse(handshake.ready)

        // The greeting itself is independent of the ready state.
        assertNotNull(handshake.begin())
    }

    @Test
    fun errorPacketCarriesCodeAndOptionalMessage() {
        val packet = errorPacket("timeout", "peer stopped responding")
        assertEquals(ERROR, packet.type)
        assertEquals("timeout", packet.body.get("code").asString)
        assertEquals("peer stopped responding", packet.body.get("message").asString)
        assertEquals(listOf("code", "message"), packet.body.keySet().toList())

        val bare = errorPacket("busy")
        assertEquals("busy", bare.body.get("code").asString)
        assertFalse(bare.body.has("message"))
    }
}
