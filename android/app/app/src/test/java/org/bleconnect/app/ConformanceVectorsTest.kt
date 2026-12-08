package org.bleconnect.app

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bleconnect.app.protocol.ProtocolError
import org.bleconnect.app.protocol.decodePacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Runs every golden vector case in `protocol/vectors/rfcomm_packets.json`
 * against the Kotlin RFCOMM v2 implementation.
 */
class ConformanceVectorsTest {
    @Test
    fun rfcommPacketVectors() {
        runDocument("rfcomm_packets.json") { case -> runRfcommCase(case) }
    }

    private fun runDocument(fileName: String, handle: (JsonObject) -> Unit) {
        val stream = javaClass.classLoader?.getResourceAsStream(fileName)
            ?: throw AssertionError("missing shared vector file: $fileName")
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val document = JsonParser.parseString(text).asJsonObject
        assertEquals("$fileName: unsupported format_version", 1, document.get("format_version").asInt)
        val cases = document.getAsJsonArray("cases")
        assertTrue("$fileName: cases must not be empty", cases.size() > 0)

        val names = mutableSetOf<String>()
        for (element in cases) {
            val case = element.asJsonObject
            for (key in listOf("name", "description", "kind", "inputs", "expected")) {
                assertTrue("$fileName: case is missing '$key': $case", case.has(key))
            }
            val name = case.get("name").asString
            assertTrue("$fileName: duplicate case name: $name", names.add(name))
            handle(case)
        }
    }

    private fun runRfcommCase(case: JsonObject) {
        when (case.get("kind").asString) {
            "rfcomm_decode_error" -> assertProtocolError(case.get("name").asString) {
                decodePacket(hexBytes(case.getAsJsonObject("inputs").get("hex").asString))
            }
            else -> {
                if (VectorFrameChecks.applies(case)) {
                    VectorFrameChecks.check(case)
                } else {
                    fail("unhandled RFCOMM vector kind '${case.get("kind").asString}' in '${case.get("name").asString}'")
                }
            }
        }
    }

    private fun hexBytes(value: String): ByteArray {
        assertTrue("byte strings must use the hex: prefix", value.startsWith("hex:"))
        val text = value.substring(4)
        return ByteArray(text.length / 2) { index ->
            text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private fun assertProtocolError(caseName: String, block: () -> Unit) {
        try {
            block()
        } catch (_: ProtocolError) {
            return
        }
        fail("case $caseName: expected ProtocolError")
    }
}
