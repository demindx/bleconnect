package org.bleconnect.app.protocol

import com.google.gson.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ControlEncodingTest {
    private fun body(vararg pairs: Pair<String, Any>): JsonObject = JsonObject().apply {
        for ((key, value) in pairs) {
            when (value) {
                is String -> addProperty(key, value)
                is Int -> addProperty(key, value)
                is Long -> addProperty(key, value)
                is Double -> addProperty(key, value)
                is Boolean -> addProperty(key, value)
                else -> throw IllegalArgumentException("unsupported test value")
            }
        }
    }

    @Test
    fun pingPayloadMatchesPythonBytes() {
        // json.dumps({"type":"ping","body":{"ts":1234567890}},
        //            ensure_ascii=False, separators=(",", ":"))
        val packet = Packet(PING, body("ts" to 1234567890))
        val frames = encodePacketChunks(packet, 1L, 517)
        assertEquals(1, frames.size)
        assertEquals(FRAME_TYPE_CONTROL, frames[0].frameType)
        assertArrayEquals(
            hex("7b2274797065223a2270696e67222c22626f6479223a7b227473223a313233343536373839307d7d"),
            frames[0].payload,
        )
    }

    @Test
    fun findPhonePayloadMatchesPythonBytes() {
        val packet = Packet(FIND_PHONE, body("duration_s" to 30, "volume" to 1.0))
        val frames = encodePacketChunks(packet, 8L, 517)
        assertEquals(1, frames.size)
        assertArrayEquals(
            hex("7b2274797065223a2266696e645f70686f6e65222c22626f6479223a7b226475726174696f6e5f73223a33302c22766f6c756d65223a312e307d7d"),
            frames[0].payload,
        )
    }

    @Test
    fun nonAsciiStaysRawUtf8() {
        // ensure_ascii=False keeps non-ASCII characters as raw UTF-8.
        val packet = Packet(
            HELLO,
            body(
                "protocol" to 1,
                "app_version" to "0.1.0",
                "device_name" to "Ünï",
                "capabilities" to "clipboard",
            ),
        )
        val payload = encodePacketChunks(packet, 9L, 517).single().payload
        val text = String(payload, Charsets.UTF_8)
        assertEquals(true, text.contains("Ünï"))
        assertArrayEquals(
            hex("c39c6ec3af"),
            "Ünï".toByteArray(Charsets.UTF_8),
        )
        // The full compact envelope, verified against Python's json.dumps.
        assertEquals(
            "{\"type\":\"hello\",\"body\":{\"protocol\":1,\"app_version\":\"0.1.0\"," +
                "\"device_name\":\"Ünï\",\"capabilities\":\"clipboard\"}}",
            text,
        )
    }

    @Test
    fun controlEscapingMatchesPythonBytes() {
        // Python escapes " \ \n \t and other control chars as \u00xx.
        val packet = Packet(
            ERROR,
            body("code" to "x", "message" to "a\"b\\c\nd\te\u000bf"),
        )
        val payload = encodePacketChunks(packet, 1L, 517).single().payload
        assertArrayEquals(
            hex("7b2274797065223a226572726f72222c22626f6479223a7b22636f6465223a2278222c226d657373616765223a22615c22625c5c635c6e645c74655c753030306266227d7d"),
            payload,
        )
    }

    @Test
    fun controlMessageSplitsAcrossChunksAtSmallMtu() {
        // A ~230-byte payload with a 10-byte chunk payload (MTU 23) needs many chunks.
        val message = "x".repeat(190)
        val packet = Packet(HELLO, body("device_name" to message))
        val frames = encodePacketChunks(packet, 3L, 23)
        val wireText = "{\"type\":\"hello\",\"body\":{\"device_name\":\"$message\"}}"
        val expectedChunks = (wireText.toByteArray(Charsets.UTF_8).size + 9) / 10
        assertEquals(expectedChunks, frames.size)
        frames.forEachIndexed { index, frame ->
            assertEquals(FRAME_TYPE_CONTROL, frame.frameType)
            assertEquals(index, frame.chunkIndex)
            assertEquals(expectedChunks, frame.chunkCount)
            assertEquals(3L, frame.messageId)
            if (index < expectedChunks - 1) {
                assertEquals(10, frame.payload.size)
            }
        }
    }

    @Test
    fun rejectsUnknownControlType() {
        val packet = Packet("bogus", JsonObject())
        assertProtocolError("unsupported BLE message type: bogus") {
            encodePacketChunks(packet, 1L, 517)
        }
    }

    @Test
    fun rejectsOversizedControlPayload() {
        val packet = Packet(HELLO, body("device_name" to "x".repeat(4 * 1024)))
        assertProtocolError("control packet is too large") {
            encodePacketChunks(packet, 1L, 517)
        }
    }

    @Test
    fun rejectsBinaryPayloadForBleFraming() {
        val packet = Packet(CLIPBOARD, body("text" to "x"), ByteArray(3))
        assertProtocolError("BLE framing does not carry binary payloads") {
            encodePacketChunks(packet, 1L, 517)
        }
    }

    @Test
    fun rejectsClipboardWithoutText() {
        assertProtocolError("clipboard packet must contain text") {
            encodePacketChunks(Packet(CLIPBOARD, JsonObject()), 1L, 517)
        }
        assertProtocolError("clipboard packet must contain text") {
            encodePacketChunks(Packet(CLIPBOARD, body("text" to 5)), 1L, 517)
        }
    }

    @Test
    fun decodesControlMessageFromAssembledBytes() {
        val packet = Packet(FIND_PHONE, body("duration_s" to 30, "volume" to 1.0))
        val frames = encodePacketChunks(packet, 2L, 23)
        val assembler = MessageAssembler()
        var result: Packet? = null
        for (frame in frames) {
            result = assembler.add(frame) ?: result
        }
        assertEquals(packet, result)
    }

    @Test
    fun rejectsMalformedControlPayload() {
        assertProtocolError("control payload is not valid UTF-8 JSON") {
            feedControl(MessageAssembler(), "not json")
        }
        assertProtocolError("control payload must be a JSON object") {
            feedControl(MessageAssembler(), "[]")
        }
        assertProtocolError("unsupported control message type") {
            feedControl(MessageAssembler(), "{\"type\":\"bogus\",\"body\":{}}")
        }
        assertProtocolError("unsupported control message type") {
            feedControl(MessageAssembler(), "{\"body\":{}}")
        }
        assertProtocolError("control message body must be an object") {
            feedControl(MessageAssembler(), "{\"type\":\"ping\",\"body\":5}")
        }
        assertProtocolError("control payload is not valid UTF-8 JSON") {
            feedControl(MessageAssembler(), "{\"type\":\"ping\",")
        }
    }

    @Test
    fun rejectsClipboardPayloadWithInvalidUtf8() {
        val assembler = MessageAssembler()
        val frame = BleFrame(FRAME_TYPE_CLIPBOARD, 1L, 0, 1, byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        assertProtocolError("clipboard payload is not valid UTF-8") {
            assembler.add(frame)
        }
    }

    private fun feedControl(assembler: MessageAssembler, text: String) {
        val data = text.toByteArray(Charsets.UTF_8)
        // Feed as a single chunk (payloads stay within the 512-byte limit).
        assembler.add(BleFrame(FRAME_TYPE_CONTROL, 42L, 0, 1, data))
    }
}
