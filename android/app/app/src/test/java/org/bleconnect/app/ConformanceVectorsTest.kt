package org.bleconnect.app

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bleconnect.app.protocol.BleFrame
import org.bleconnect.app.protocol.MessageAssembler
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.protocol.ProtocolError
import org.bleconnect.app.protocol.chunkSizeForMtu
import org.bleconnect.app.protocol.decodeFrame
import org.bleconnect.app.protocol.decodePacket
import org.bleconnect.app.protocol.encodeFrame
import org.bleconnect.app.protocol.encodePacketChunks
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/*
Pattern: Golden Contract Vectors
Where: protocol/vectors/ (shared with the Python side); loaded here from the
       unit-test classpath via app/build.gradle.kts sourceSets test resources.
Why: the wire protocol is implemented twice (Python for Linux, Kotlin for
     Android); prose alone lets the implementations drift, so both sides run
     the same byte-level fixtures and any divergence fails CI without
     Bluetooth hardware.
Rejected alternative: duplicating the expected bytes in this test suite - a
     framing change could then "fix" both suites while still breaking the
     peer, because each side would only re-state its own output.
*/

/**
 * Runs every golden vector case present in the vector files against the
 * Kotlin implementation.
 *
 * The test iterates the whole `cases` array - it never carries a hardcoded
 * list of case names - so cases added later run automatically. BLE kinds are
 * handled explicitly; any other case that carries an RFCOMM frame expectation
 * is checked structurally by [VectorFrameChecks], independent of its kind
 * name. A case that fits neither fails the run with an explicit message (the
 * contract changed and the test must be extended); nothing is skipped. A
 * missing vector file fails with an explicit "not generated yet" message.
 */
class ConformanceVectorsTest {
    @Test
    fun bleFrameVectors() {
        runDocument("ble_frames.json") { case -> runBleCase(case) }
    }

    @Test
    fun rfcommPacketVectors() {
        runDocument("rfcomm_packets.json") { case -> runRfcommCase(case) }
    }

    // --- document handling ------------------------------------------------

    private fun runDocument(fileName: String, handle: (JsonObject) -> Unit) {
        val stream = javaClass.classLoader?.getResourceAsStream(fileName)
            ?: throw AssertionError(
                "shared vectors are not generated yet: $fileName is missing from " +
                    "the unit-test classpath (expected at <repo>/protocol/vectors/" +
                    "$fileName); run: uv run python protocol/generate_vectors.py",
            )
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val document = JsonParser.parseString(text).asJsonObject
        assertEquals("$fileName: unsupported format_version", 1, document.get("format_version").asInt)
        val cases = document.getAsJsonArray("cases")
        assertTrue("$fileName: cases must not be empty", cases.size() > 0)

        val names = mutableSetOf<String>()
        for (element in cases) {
            val case = element.asJsonObject
            for (key in listOf("name", "description", "kind", "inputs", "expected")) {
                assertTrue(
                    "$fileName: case is missing the '$key' key: $case",
                    case.has(key),
                )
            }
            val name = case.get("name").asString
            assertTrue("$fileName: duplicate case name: $name", names.add(name))
            handle(case)
        }
    }

    private fun runBleCase(case: JsonObject) {
        val name = case.get("name").asString
        val inputs = case.getAsJsonObject("inputs")
        val expected = case.getAsJsonObject("expected")
        when (val kind = case.get("kind").asString) {
            "ble_encode_frame" -> {
                val frame = frameFromJson(inputs.getAsJsonObject("frame"))
                assertArrayEquals(
                    "case $name",
                    hexBytes(expected.get("frame").asString),
                    encodeFrame(frame),
                )
            }
            "ble_decode_frame" -> {
                val frame = decodeFrame(hexBytes(inputs.get("hex").asString))
                val want = expected.getAsJsonObject("frame")
                assertEquals("case $name: frame_type", want.get("frame_type").asInt, frame.frameType)
                assertEquals("case $name: message_id", want.get("message_id").asLong, frame.messageId)
                assertEquals("case $name: chunk_index", want.get("chunk_index").asInt, frame.chunkIndex)
                assertEquals("case $name: chunk_count", want.get("chunk_count").asInt, frame.chunkCount)
                assertArrayEquals(
                    "case $name: payload",
                    hexBytes(want.get("payload").asString),
                    frame.payload,
                )
            }
            "ble_decode_error" -> assertProtocolError(name) {
                decodeFrame(hexBytes(inputs.get("hex").asString))
            }
            "ble_chunk_size" -> assertEquals(
                "case $name",
                expected.get("chunk_size").asInt,
                chunkSizeForMtu(inputs.get("mtu").asInt),
            )
            "ble_encode_chunks" -> {
                val packet = packetFromJson(inputs.getAsJsonObject("packet"))
                val frames = encodePacketChunks(
                    packet,
                    inputs.get("message_id").asLong,
                    inputs.get("mtu").asInt,
                )
                val want = expected.getAsJsonArray("frames")
                assertEquals("case $name: frame count", want.size(), frames.size)
                frames.forEachIndexed { index, frame ->
                    assertArrayEquals(
                        "case $name: frame $index",
                        hexBytes(want.get(index).asString),
                        encodeFrame(frame),
                    )
                }
            }
            "ble_reassemble" -> {
                val assembler = MessageAssembler()
                val frames = inputs.getAsJsonArray("frames")
                val want = expected.getAsJsonArray("results")
                assertEquals("case $name: result count", frames.size(), want.size())
                frames.forEachIndexed { index, frameJson ->
                    val result = assembler.add(decodeFrame(hexBytes(frameJson.asString)))
                    val wantResult = want.get(index)
                    if (wantResult.isJsonNull) {
                        assertNull("case $name: result $index", result)
                    } else {
                        assertEquals(
                            "case $name: result $index",
                            packetFromJson(wantResult.asJsonObject),
                            result,
                        )
                    }
                }
            }
            "ble_reassemble_error" -> assertProtocolError(name) {
                val assembler = MessageAssembler()
                for (frameJson in inputs.getAsJsonArray("frames")) {
                    assembler.add(decodeFrame(hexBytes(frameJson.asString)))
                }
            }
            else -> runGenericOrFail(case, "ble_frames.json")
        }
    }

    private fun runRfcommCase(case: JsonObject) {
        val kind = case.get("kind").asString
        when (kind) {
            "rfcomm_decode_error" -> assertProtocolError(case.get("name").asString) {
                decodePacket(hexBytes(case.getAsJsonObject("inputs").get("hex").asString))
            }
            // Every other RFCOMM case - whatever its kind name - is checked
            // structurally when it carries a frame expectation.
            else -> runGenericOrFail(case, "rfcomm_packets.json")
        }
    }

    private fun runGenericOrFail(case: JsonObject, fileName: String) {
        if (VectorFrameChecks.applies(case)) {
            VectorFrameChecks.check(case)
            return
        }
        fail(
            "unknown vector kind '${case.get("kind").asString}' in case " +
                "'${case.get("name").asString}' of $fileName: it carries neither a " +
                "known BLE kind nor an RFCOMM frame expectation - extend " +
                "ConformanceVectorsTest to cover it",
        )
    }

    // --- helpers ----------------------------------------------------------

    private fun hexBytes(value: String): ByteArray {
        assertTrue("byte strings must use the hex: prefix", value.startsWith("hex:"))
        val text = value.substring(4)
        return ByteArray(text.length / 2) { index ->
            text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private fun packetFromJson(json: JsonObject): Packet =
        Packet(
            json.get("type").asString,
            json.getAsJsonObject("body"),
            hexBytes(json.get("payload").asString),
            if (json.get("id").isJsonNull) null else json.get("id").asString,
        )

    private fun frameFromJson(json: JsonObject): BleFrame =
        BleFrame(
            json.get("frame_type").asInt,
            json.get("message_id").asLong,
            json.get("chunk_index").asInt,
            json.get("chunk_count").asInt,
            hexBytes(json.get("payload").asString),
        )

    private fun assertProtocolError(caseName: String, block: () -> Unit) {
        try {
            block()
        } catch (expected: ProtocolError) {
            return
        }
        fail("case $caseName: expected ProtocolError")
    }
}
