package org.bleconnect.app.protocol

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/*
Pattern: Byte-exact encoding contract (Golden Contract Vectors, spec 8.8)
Where: test sources JsonEncodingRulesTest.kt (this file)
Why: specification 8.8 makes member order, compact separators, raw UTF-8 for
     non-ASCII characters, plain-decimal integers, and the absence of null
     part of the wire contract; asserting the exact bytes (generated from
     Python's json.dumps) pins every rule at once, where prose or structural
     checks would leave room for drift.
Rejected alternative: asserting on parsed structure only - parsing normalizes
     separators and order, so the rules this section defines would go
     untested.
 */
class JsonEncodingRulesTest {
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
    fun controlPayloadWithNonAsciiDeviceNameMatchesPythonBytes() {
        // json.dumps({"type":"hello","body":{...}},
        //            ensure_ascii=False, separators=(",", ":")) from CPython.
        val helloBody = JsonObject().apply {
            addProperty("protocol", 1)
            addProperty("app_version", "0.1.0")
            addProperty("device_name", "Ünï Телефон")
            add("capabilities", JsonArray().apply {
                add("clipboard")
                add("file")
            })
        }
        val packet = Packet(HELLO, helloBody)
        val frames = encodePacketChunks(packet, 9L, 517)
        assertEquals(1, frames.size)

        val expected = hex(
            "7b2274797065223a2268656c6c6f222c22626f6479223a7b2270726f746f636f6c223a312c" +
                "226170705f76657273696f6e223a22302e312e30222c226465766963655f6e616d65223a" +
                "22c39c6ec3af20d0a2d0b5d0bbd0b5d184d0bed0bd222c226361706162696c6974696573" +
                "223a5b22636c6970626f617264222c2266696c65225d7d7d",
        )
        assertArrayEquals(expected, frames[0].payload)

        // 8.8: non-ASCII is literal UTF-8, never a \uXXXX escape; no null.
        val text = String(frames[0].payload, Charsets.UTF_8)
        assertEquals(
            "{\"type\":\"hello\",\"body\":{\"protocol\":1,\"app_version\":\"0.1.0\"," +
                "\"device_name\":\"Ünï Телефон\",\"capabilities\":[\"clipboard\",\"file\"]}}",
            text,
        )
        assertFalse(text.contains("\\u"))
        assertFalse(text.contains("null"))
        // Compact separators: no space after ':' or ','.
        assertFalse(text.contains(": "))
        assertFalse(text.contains(", "))
    }

    @Test
    fun rfcommHeaderWithAllFourMembersMatchesPythonBytes() {
        // version, type, body, optional id LAST (8.8), compact, raw UTF-8,
        // plain-decimal integer, no null anywhere.
        val packet = Packet(
            FILE_OFFER,
            body(
                "transfer_id" to "8e4b7c1e-6f11-4f6e-9f3a-1c2d3e4f5a6b",
                "name" to "naïve-файл.jpg",
                "size" to 1234567,
            ),
            byteArrayOf(0, 1, 2, 3, 4, 5, 6),
            id = "req-1",
        )
        val frame = encodePacket(packet)
        val expected = hex(
            "000000987b2276657273696f6e223a322c2274797065223a2266696c655f6f66666572222c" +
                "22626f6479223a7b227472616e736665725f6964223a2238653462376331652d36663131" +
                "2d346636652d396633612d316332643365346635613662222c226e616d65223a226e61c3af" +
                "76652dd184d0b0d0b9d0bb2e6a7067222c2273697a65223a313233343536377d2c22696422" +
                "3a227265712d31227d0000000700010203040506",
        )
        assertArrayEquals(expected, frame)

        val headerJson = String(frame.copyOfRange(4, 4 + 0x98), Charsets.UTF_8)
        // Member order is part of the contract: id comes last.
        assertTrue(headerJson.endsWith("},\"id\":\"req-1\"}"))
        assertTrue(headerJson.startsWith("{\"version\":2,\"type\":\"file_offer\",\"body\":{"))
        assertFalse(headerJson.contains("null"))
        assertFalse(headerJson.contains("\\u"))
        // The size integer is plain decimal, no exponent.
        assertTrue(headerJson.contains("\"size\":1234567"))
    }

    @Test
    fun headerWithoutIdOmitsTheMemberEntirely() {
        val packet = Packet(PING, body("ts" to 1L))
        val frame = encodePacket(packet)
        val headerJson = String(frame.copyOfRange(4, 4 + 43), Charsets.UTF_8)
        assertEquals(
            "{\"version\":2,\"type\":\"ping\",\"body\":{\"ts\":1}}",
            headerJson,
        )
        assertFalse(headerJson.contains("null"))
        assertFalse(headerJson.contains("id"))
    }

    @Test
    fun clipboardPayloadIsRawUtf8WithoutEscapes() {
        val text = "Привет, мир! 🌍"
        val packet = Packet(CLIPBOARD, JsonObject().apply { addProperty("text", text) })
        val payload = encodePacketChunks(packet, 1L, 517).single().payload
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), payload)
        assertFalse(String(payload, Charsets.UTF_8).contains("\\u"))
    }

    @Test
    fun controlEscapingKeepsShortEscapesOnlyForSpecialCharacters() {
        // Quotes, backslash, and control characters keep their short escapes;
        // everything else (including non-ASCII) stays literal.
        val packet = Packet(
            ERROR,
            body("code" to "protocol_error", "message" to "a\"b\\c\nd\te"),
        )
        val payload = encodePacketChunks(packet, 1L, 517).single().payload
        assertArrayEquals(
            hex(
                "7b2274797065223a226572726f72222c22626f6479223a7b22636f6465223a2270726f74" +
                    "6f636f6c5f6572726f72222c226d657373616765223a22615c22625c5c635c6e645c7465" +
                    "227d7d",
            ),
            payload,
        )
    }
}
