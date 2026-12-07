package org.bleconnect.app.protocol

import com.google.gson.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException

class RfcommCodecTest {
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
    fun roundTripWithPayload() {
        val packet = Packet(FILE_CHUNK, body("transfer_id" to "abc", "offset" to 0), byteArrayOf(0, 1, 2, 0x7F, 0x80.toByte(), 0xFE.toByte(), 0xFF.toByte()))
        val decoded = decodePacket(encodePacket(packet))
        assertEquals(packet, decoded)
    }

    @Test
    fun roundTripWithId() {
        val packet = Packet(PING, body("ts" to 1), id = "request-1")
        assertEquals(packet, decodePacket(encodePacket(packet)))
    }

    @Test
    fun pingFrameMatchesPythonBytes() {
        val packet = Packet(PING, body("ts" to 1))
        assertArrayEquals(
            hex("0000002b7b2276657273696f6e223a322c2274797065223a2270696e67222c22626f6479223a7b227473223a317d7d00000000"),
            encodePacket(packet),
        )
    }

    @Test
    fun fileOfferFrameMatchesPythonBytes() {
        val packet = Packet(
            FILE_OFFER,
            body(
                "transfer_id" to "8e4b7c1e-6f11-4f6e-9f3a-1c2d3e4f5a6b",
                "name" to "photo.jpg",
                "size" to 1234567,
                "mime" to "application/octet-stream",
            ),
        )
        assertArrayEquals(
            hex("000000a37b2276657273696f6e223a322c2274797065223a2266696c655f6f66666572222c22626f6479223a7b227472616e736665725f6964223a2238653462376331652d366631312d346636652d396633612d316332643365346635613662222c226e616d65223a2270686f746f2e6a7067222c2273697a65223a313233343536372c226d696d65223a226170706c69636174696f6e2f6f637465742d73747265616d227d7d00000000"),
            encodePacket(packet),
        )
    }

    @Test
    fun readPacketFromStream() {
        val frame = encodePacket(Packet(PING, body("ts" to 1)))
        val input = DataInputStream(ByteArrayInputStream(frame))
        assertEquals(Packet(PING, body("ts" to 1)), readPacket(input))
    }

    @Test
    fun readPacketHitsEofMidFrame() {
        val frame = encodePacket(Packet(PING, body("ts" to 1)))
        val truncated = frame.copyOfRange(0, frame.size - 1)
        val input = DataInputStream(ByteArrayInputStream(truncated))
        try {
            readPacket(input)
            throw AssertionError("expected EOFException")
        } catch (expected: EOFException) {
            // End of stream while reading the payload.
        }
    }

    @Test
    fun rejectsShortFrame() {
        assertProtocolError("frame is too short") { decodePacket(byteArrayOf(0x00)) }
        assertProtocolError("frame is too short") { decodePacket(hex("000000257b22")) }
    }

    @Test
    fun rejectsZeroHeaderSize() {
        assertProtocolError("invalid header size: 0") {
            decodePacket(hex("0000000000000000"))
        }
    }

    @Test
    fun rejectsHeaderOverLimit() {
        assertProtocolError("invalid header size: 65537") {
            decodePacket(hex("0001000100000000"))
        }
        // The uint32 is read as unsigned, matching Python's int.from_bytes.
        assertProtocolError("invalid header size: 4294967295") {
            decodePacket(hex("ffffffff00000000"))
        }
    }

    @Test
    fun rejectsPayloadOverLimit() {
        assertProtocolError("invalid payload size: 1048577") {
            decodePacket(
                hex("000000267b2276657273696f6e223a322c2274797065223a226572726f72222c22626f6479223a7b7d7d00100001"),
            )
        }
    }

    @Test
    fun rejectsTrailingBytes() {
        assertProtocolError("frame has trailing or missing bytes") {
            decodePacket(
                encodePacket(Packet(PING, body("ts" to 1))) + byteArrayOf(0x00),
            )
        }
    }

    @Test
    fun rejectsMissingBytes() {
        val packet = Packet(FILE_CHUNK, body("transfer_id" to "abc", "offset" to 0), byteArrayOf(1, 2, 3))
        val frame = encodePacket(packet)
        assertProtocolError("frame has trailing or missing bytes") {
            decodePacket(frame.copyOfRange(0, frame.size - 1))
        }
    }

    @Test
    fun rejectsUnsupportedVersion() {
        val header = """{"version":99,"type":"ping","body":{}}""".toByteArray()
        val frame = be32(header.size.toLong()) + header + be32(0)
        assertProtocolError("unsupported protocol version") { decodePacket(frame) }
    }

    @Test
    fun rejectsVersionThatIsNotAnInteger() {
        for (version in listOf("\"2\"", "2.0", "true", "null", "{}")) {
            val header = """{"version":$version,"type":"ping","body":{}}""".toByteArray()
            val frame = be32(header.size.toLong()) + header + be32(0)
            assertProtocolError("unsupported protocol version") { decodePacket(frame) }
        }
    }

    @Test
    fun rejectsMissingVersion() {
        val header = """{"type":"ping","body":{}}""".toByteArray()
        val frame = be32(header.size.toLong()) + header + be32(0)
        assertProtocolError("unsupported protocol version") { decodePacket(frame) }
    }

    @Test
    fun rejectsHeaderThatIsNotJson() {
        val header = "not json".toByteArray()
        val frame = be32(header.size.toLong()) + header + be32(0)
        assertProtocolError("header is not valid UTF-8 JSON") { decodePacket(frame) }
    }

    @Test
    fun rejectsHeaderWithTrailingData() {
        val header = """{"version":2,"type":"ping","body":{}} trailing""".toByteArray()
        val frame = be32(header.size.toLong()) + header + be32(0)
        assertProtocolError("header is not valid UTF-8 JSON") { decodePacket(frame) }
    }

    @Test
    fun rejectsHeaderWithInvalidUtf8() {
        val header = byteArrayOf(0x7B, 0xFF.toByte(), 0x7D)
        val frame = be32(header.size.toLong()) + header + be32(0)
        assertProtocolError("header is not valid UTF-8 JSON") { decodePacket(frame) }
    }

    @Test
    fun rejectsHeaderThatIsNotAnObject() {
        for (header in listOf("[]", "42", "\"str\"", "true")) {
            val bytes = header.toByteArray()
            val frame = be32(bytes.size.toLong()) + bytes + be32(0)
            assertProtocolError("header must be a JSON object") { decodePacket(frame) }
        }
    }

    @Test
    fun rejectsMissingOrEmptyType() {
        for (header in listOf("""{"version":2,"body":{}}""", """{"version":2,"type":"","body":{}}""", """{"version":2,"type":5,"body":{}}""")) {
            val bytes = header.toByteArray()
            val frame = be32(bytes.size.toLong()) + bytes + be32(0)
            assertProtocolError("packet type must be a non-empty string") { decodePacket(frame) }
        }
    }

    @Test
    fun rejectsNonObjectBody() {
        for (body in listOf("[]", "5", "\"x\"", "null")) {
            val header = """{"version":2,"type":"ping","body":$body}""".toByteArray()
            val frame = be32(header.size.toLong()) + header + be32(0)
            assertProtocolError("packet body must be an object") { decodePacket(frame) }
        }
    }

    @Test
    fun acceptsMissingBodyAsEmptyObject() {
        val header = """{"version":2,"type":"ping"}""".toByteArray()
        val frame = be32(header.size.toLong()) + header + be32(0)
        assertEquals(Packet(PING, JsonObject()), decodePacket(frame))
    }

    @Test
    fun rejectsBadId() {
        for (id in listOf("""{"version":2,"type":"ping","body":{},"id":""}""", """{"version":2,"type":"ping","body":{},"id":5}""", """{"version":2,"type":"ping","body":{},"id":true}""")) {
            val bytes = id.toByteArray()
            val frame = be32(bytes.size.toLong()) + bytes + be32(0)
            assertProtocolError("packet id must be a non-empty string") { decodePacket(frame) }
        }
    }

    @Test
    fun acceptsNullIdAsAbsent() {
        val header = """{"version":2,"type":"ping","body":{},"id":null}""".toByteArray()
        val frame = be32(header.size.toLong()) + header + be32(0)
        assertEquals(Packet(PING, JsonObject()), decodePacket(frame))
    }

    @Test
    fun rejectsOversizedPayloadOnEncode() {
        assertProtocolError("payload size is outside the allowed range") {
            encodePacket(Packet(FILE_CHUNK, JsonObject(), ByteArray(MAX_PAYLOAD_SIZE + 1)))
        }
    }

    @Test
    fun rejectsOversizedHeaderOnEncode() {
        assertProtocolError("header size is outside the allowed range") {
            encodePacket(Packet(ERROR, body("message" to "x".repeat(MAX_HEADER_SIZE))))
        }
    }

    @Test
    fun rejectsEmptyPacketType() {
        assertProtocolError("packet type must be a non-empty string") { Packet("") }
        assertProtocolError("packet id must be a non-empty string") { Packet("ping", id = "") }
    }

    private fun be32(value: Long): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )
}
