package org.bleconnect.app.session

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.bleconnect.app.protocol.CLIPBOARD
import org.bleconnect.app.protocol.ERROR
import org.bleconnect.app.protocol.FILE_INCOMING
import org.bleconnect.app.protocol.FIND_PHONE
import org.bleconnect.app.protocol.FIND_PHONE_STOP
import org.bleconnect.app.protocol.HELLO
import org.bleconnect.app.protocol.HELLO_ACK
import org.bleconnect.app.protocol.PING
import org.bleconnect.app.protocol.PONG
import org.bleconnect.app.protocol.Packet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlDispatcherTest {
    private class RecordingEffects : ControlDispatcher.Effects {
        val sent = mutableListOf<Packet>()
        val closedWith = mutableListOf<String>()
        var ready = false
        val peerErrors = mutableListOf<String>()
        val findPhoneCalls = mutableListOf<Pair<Double, Double>>()
        var stopFindPhoneCalls = 0
        val fileIncomingCalls = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val sequence = mutableListOf<String>()

        override fun sendControl(packet: Packet) {
            sent.add(packet)
        }

        override fun closeLink(errorCode: String) {
            closedWith.add(errorCode)
            sequence.add("closeLink")
        }

        override fun sessionReady() {
            ready = true
            sequence.add("sessionReady")
        }

        override fun peerError(code: String) {
            peerErrors.add(code)
            sequence.add("peerError")
        }

        override fun findPhone(durationSeconds: Double, volume: Double) {
            findPhoneCalls.add(durationSeconds to volume)
        }

        override fun stopFindPhone() {
            stopFindPhoneCalls++
        }

        override fun fileIncoming(transferId: String) {
            fileIncomingCalls.add(transferId)
        }

        override fun log(message: String) {
            logs.add(message)
        }
    }

    private fun dispatcher(effects: RecordingEffects) =
        ControlDispatcher(appVersion = "0.1.0", deviceName = "Pixel", effects = effects)

    private fun greeting(type: String, protocol: Int = 1): Packet = Packet(
        type,
        JsonObject().apply {
            addProperty("protocol", protocol)
            addProperty("app_version", "1.2.3")
            addProperty("device_name", "LinuxBox")
            add("capabilities", JsonArray().apply {
                add("clipboard")
                add("file")
            })
        },
    )

    // --- heartbeat (specification 7.3 and 8.6) ---------------------------

    @Test
    fun pingIsAnsweredWithPongCarryingTheSameTs() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)

        dispatcher.onControl(
            Packet(PING, JsonObject().apply { addProperty("ts", 1234567890L) }),
        )

        assertEquals(1, effects.sent.size)
        val pong = effects.sent.single()
        assertEquals(PONG, pong.type)
        assertEquals(1234567890L, pong.body.get("ts").asLong)
        // Only the ts member is echoed (8.6: pong carries the same ts).
        assertEquals(listOf("ts"), pong.body.keySet().toList())
        // No other side effect fired.
        assertTrue(effects.peerErrors.isEmpty())
        assertTrue(effects.closedWith.isEmpty())
    }

    @Test
    fun pingWithAMissingTsIsStillAnswered() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)
        dispatcher.onControl(Packet(PING, JsonObject()))
        assertEquals(1, effects.sent.size)
        val pong = effects.sent.single()
        assertEquals(PONG, pong.type)
        // Clarified 8.6: a ping without ts is answered with a pong without
        // ts - the member is omitted rather than sent as null (8.8).
        assertFalse(pong.body.has("ts"))
    }

    @Test
    fun pingWithNonIntegerTsIsAnsweredWithoutTsAndNeverCloses() {
        // Clarified 8.6: missing or non-integer ts is not a protocol error.
        val badValues = listOf(
            com.google.gson.JsonPrimitive("5"),
            com.google.gson.JsonPrimitive(true),
            com.google.gson.JsonPrimitive(2.5),
            com.google.gson.JsonNull.INSTANCE,
        )
        for (bad in badValues) {
            val effects = RecordingEffects()
            val dispatcher = dispatcher(effects)
            dispatcher.onControl(
                Packet(PING, JsonObject().apply { add("ts", bad) }),
            )
            assertEquals(1, effects.sent.size)
            val pong = effects.sent.single()
            assertEquals(PONG, pong.type)
            assertFalse("ts=$bad must not be echoed", pong.body.has("ts"))
            // Not an error: no close, no surfaced code, session untouched.
            assertTrue(effects.closedWith.isEmpty())
            assertTrue(effects.peerErrors.isEmpty())
            assertFalse(dispatcher.ready)
        }
    }

    @Test
    fun pingWithIntegerTsEchoesTheExactValue() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)
        dispatcher.onControl(
            Packet(PING, JsonObject().apply { addProperty("ts", 1700000000123L) }),
        )
        assertEquals(1700000000123L, effects.sent.single().body.get("ts").asLong)
    }

    @Test
    fun pongFromThePeerIsIgnored() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)
        dispatcher.onControl(Packet(PONG, JsonObject().apply { addProperty("ts", 1L) }))
        assertTrue(effects.sent.isEmpty())
    }

    @Test
    fun androidDoesNotSendUnsolicitedPing() {
        // The Android side is the peripheral and only answers; begin() carries
        // the greeting, never a ping.
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)
        val hello = dispatcher.begin()
        assertNotNull(hello)
        assertEquals(HELLO, hello!!.type)
        assertTrue(effects.sent.isEmpty())
    }

    // --- error on the BLE link (specification 8.6 and 14) ----------------

    @Test
    fun errorOverBleAbortsTheTransferAndSurfacesTheCode() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)

        dispatcher.onControl(
            Packet(
                ERROR,
                JsonObject().apply {
                    addProperty("code", "storage_error")
                    addProperty("message", "free-form detail")
                },
            ),
        )

        // The transfer abort is requested with the received section 14 code...
        assertEquals(listOf("storage_error"), effects.peerErrors)
        // ...the session stays alive: no link close, no handshake reset.
        assertTrue(effects.closedWith.isEmpty())
        assertFalse(effects.ready)
        assertTrue(effects.sent.isEmpty())
        // Only the code is logged; free-form message text is not.
        assertEquals(listOf("peer reported error: storage_error"), effects.logs)
    }

    @Test
    fun sessionEndingErrorClosesTheLinkAfterDelivery() {
        // Clarified 8.6/14.1: protocol_error and unsupported_version mean the
        // session cannot continue - the error is delivered first, then the
        // link is closed.
        for (code in listOf("protocol_error", "unsupported_version")) {
            val effects = RecordingEffects()
            val dispatcher = dispatcher(effects)
            dispatcher.onControl(
                Packet(ERROR, JsonObject().apply { addProperty("code", code) }),
            )
            assertEquals("code=$code", listOf(code), effects.peerErrors)
            assertEquals("code=$code", listOf(code), effects.closedWith)
            // Delivered before the close.
            assertEquals("code=$code", listOf("peerError", "closeLink"), effects.sequence)
            assertEquals("code=$code", listOf("peer reported error: $code"), effects.logs)
            assertFalse(effects.ready)
        }
    }

    @Test
    fun otherErrorCodesKeepTheLinkOpen() {
        val openCodes = listOf(
            "timeout",
            "closed",
            "busy",
            "file_too_large",
            "invalid_name",
            "invalid_offset",
            "hash_mismatch",
            "storage_error",
            "unknown_transfer",
            "cancelled",
            "transfer_failed",
            "rejected",
        )
        for (code in openCodes) {
            val effects = RecordingEffects()
            val dispatcher = dispatcher(effects)
            dispatcher.onControl(
                Packet(ERROR, JsonObject().apply { addProperty("code", code) }),
            )
            assertEquals("code=$code", listOf(code), effects.peerErrors)
            assertTrue("code=$code must not close the link", effects.closedWith.isEmpty())
            assertEquals("code=$code", listOf("peerError"), effects.sequence)
        }
    }

    @Test
    fun nonStringErrorCodeClosesTheLinkWithProtocolError() {
        // A `code` that is not a string (missing, null, number, boolean) is
        // a malformed message: coerced to protocol_error, which is
        // session-ending, so the link closes after the delivery.
        val badCodes = listOf(
            JsonObject(), // missing member
            JsonObject().apply { add("code", com.google.gson.JsonNull.INSTANCE) },
            JsonObject().apply { addProperty("code", 42) },
            JsonObject().apply { addProperty("code", true) },
            JsonObject().apply { add("code", com.google.gson.JsonObject()) },
        )
        for (body in badCodes) {
            val effects = RecordingEffects()
            val dispatcher = dispatcher(effects)
            dispatcher.onControl(Packet(ERROR, body))
            assertEquals(listOf("protocol_error"), effects.peerErrors)
            assertEquals(listOf("protocol_error"), effects.closedWith)
            assertEquals(listOf("peerError", "closeLink"), effects.sequence)
            assertEquals(listOf("peer reported error: protocol_error"), effects.logs)
        }
    }

    @Test
    fun unknownErrorCodeIsCoercedAndKeepsTheLink() {
        // A code from a newer peer outside specification 14 is coerced to
        // transfer_failed and never closes the link.
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)
        dispatcher.onControl(
            Packet(ERROR, JsonObject().apply { addProperty("code", "brand_new_future_code") }),
        )
        assertEquals(listOf("transfer_failed"), effects.peerErrors)
        assertTrue(effects.closedWith.isEmpty())
        assertEquals(listOf("peer reported error: transfer_failed"), effects.logs)
    }

    @Test
    fun everySection14CodePassesThrough() {
        val closing = setOf("protocol_error", "unsupported_version")
        val codes = listOf(
            "unsupported_version",
            "protocol_error",
            "timeout",
            "closed",
            "busy",
            "file_too_large",
            "invalid_offer",
            "invalid_size",
            "invalid_name",
            "invalid_offset",
            "invalid_chunk",
            "empty_chunk",
            "size_mismatch",
            "hash_mismatch",
            "storage_error",
            "unknown_transfer",
            "rejected",
            "cancelled",
            "transfer_failed",
        )
        for (code in codes) {
            val effects = RecordingEffects()
            val dispatcher = dispatcher(effects)
            dispatcher.onControl(
                Packet(ERROR, JsonObject().apply { addProperty("code", code) }),
            )
            assertEquals(listOf(code), effects.peerErrors)
            if (code in closing) {
                assertEquals("code=$code closes the link", listOf(code), effects.closedWith)
            } else {
                assertTrue("code=$code keeps the link", effects.closedWith.isEmpty())
            }
        }
    }

    // --- handshake through the dispatcher ---------------------------------

    @Test
    fun peerHelloIsAnsweredWithHelloAckAndHelloAckMarksReady() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)

        dispatcher.onControl(greeting(HELLO))
        val ack = effects.sent.single()
        assertEquals(HELLO_ACK, ack.type)
        assertEquals(
            listOf("protocol", "app_version", "device_name", "capabilities"),
            ack.body.keySet().toList(),
        )
        assertFalse(dispatcher.ready)

        effects.sent.clear()
        dispatcher.onControl(greeting(HELLO_ACK))
        assertTrue(effects.ready)
        assertTrue(dispatcher.ready)
        assertTrue(effects.sent.isEmpty())
    }

    @Test
    fun unsupportedProtocolClosesTheLinkButTrafficStillFlowsFirst() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)

        // Traffic before the handshake is never gated.
        dispatcher.onControl(
            Packet(PING, JsonObject().apply { addProperty("ts", 7L) }),
        )
        assertEquals(PONG, effects.sent.single().type)

        dispatcher.onControl(greeting(HELLO, protocol = 2))
        assertEquals(listOf("unsupported_version"), effects.closedWith)
        val error = effects.sent.last()
        assertEquals(ERROR, error.type)
        assertEquals("unsupported_version", error.body.get("code").asString)
    }

    // --- other control messages -------------------------------------------

    @Test
    fun findPhoneCarriesDurationAndVolumeWithDefaults() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)
        dispatcher.onControl(
            Packet(
                FIND_PHONE,
                JsonObject().apply {
                    addProperty("duration_s", 45L)
                    addProperty("volume", 0.5)
                },
            ),
        )
        assertEquals(listOf(45.0 to 0.5), effects.findPhoneCalls)

        dispatcher.onControl(Packet(FIND_PHONE, JsonObject()))
        assertEquals(
            ControlDispatcher.DEFAULT_FIND_PHONE_DURATION_S to ControlDispatcher.DEFAULT_FIND_PHONE_VOLUME,
            effects.findPhoneCalls.last(),
        )

        dispatcher.onControl(Packet(FIND_PHONE_STOP, JsonObject()))
        assertEquals(1, effects.stopFindPhoneCalls)
    }

    @Test
    fun fileIncomingPassesTheTransferId() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)
        dispatcher.onControl(
            Packet(FILE_INCOMING, JsonObject().apply { addProperty("transfer_id", "t-1") }),
        )
        assertEquals(listOf("t-1"), effects.fileIncomingCalls)

        dispatcher.onControl(Packet(FILE_INCOMING, JsonObject()))
        assertEquals(1, effects.fileIncomingCalls.size)
        assertEquals(1, effects.logs.size)
    }

    @Test
    fun unknownControlPacketsAreLoggedNotCrashing() {
        val effects = RecordingEffects()
        val dispatcher = dispatcher(effects)
        dispatcher.onControl(Packet("something_new", JsonObject()))
        assertEquals(listOf("unknown control packet dropped"), effects.logs)
        assertTrue(effects.sent.isEmpty())
        assertFalse(effects.ready)
    }
}
