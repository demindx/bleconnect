package org.bleconnect.app

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bleconnect.app.protocol.FILE_CHUNK
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.protocol.encodePacket
import org.bleconnect.app.protocol.jsonObjectOf
import org.bleconnect.app.protocol.longValue
import org.bleconnect.app.protocol.stringValue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The generic vector path itself must be exercised: build synthetic cases in
 * the exact shape the vector files use for an RFCOMM frame and confirm the
 * checker verifies them (accepting a correct case, rejecting a wrong one).
 */
class VectorFrameChecksTest {
    private fun hexOf(data: ByteArray): String =
        data.joinToString("") { "%02x".format(it) }

    private fun packetJson(packet: Packet): JsonObject = JsonObject().apply {
        addProperty("type", packet.type)
        add("body", packet.body)
        addProperty("payload", "hex:" + hexOf(packet.payload))
        if (packet.id != null) {
            addProperty("id", packet.id)
        } else {
            add("id", JsonNull.INSTANCE)
        }
    }

    private fun syntheticCase(
        packet: Packet,
        expectedPayloadHex: String = "hex:" + hexOf(packet.payload),
        expectedType: String = packet.type,
    ): JsonObject {
        val frameHex = "hex:" + hexOf(encodePacket(packet))
        val expectedPacket = JsonObject().apply {
            addProperty("type", expectedType)
            add("body", packet.body)
            addProperty("payload", expectedPayloadHex)
            add("id", JsonNull.INSTANCE)
        }
        // Shape exactly as in the vector files, with an invented kind name to
        // prove the checker does not depend on kind naming.
        return JsonParser.parseString(
            """
            {
              "name": "rfcomm_synthetic_frame_case",
              "description": "synthetic case for the generic checker",
              "kind": "rfcomm_invented_kind_name",
              "inputs": {},
              "expected": {}
            }
            """.trimIndent(),
        ).asJsonObject.apply {
            getAsJsonObject("inputs").add("packet", packetJson(packet))
            getAsJsonObject("expected").addProperty("frame", frameHex)
            getAsJsonObject("expected").add("packet", expectedPacket)
        }
    }

    private val samplePacket = Packet(
        FILE_CHUNK,
        jsonObjectOf(
            "transfer_id" to stringValue("8e4b7c1e-6f11-4f6e-9f3a-1c2d3e4f5a6b"),
            "offset" to longValue(65536),
        ),
        byteArrayOf(0x00, 0x01, 0x02, 0x7F, 0x80.toByte(), 0xFE.toByte(), 0xFF.toByte()),
    )

    @Test
    fun appliesToACaseCarryingAnRfcommFrameExpectation() {
        assertTrue(VectorFrameChecks.applies(syntheticCase(samplePacket)))
        VectorFrameChecks.check(syntheticCase(samplePacket))
    }

    @Test
    fun appliesToADecodeShapedCaseWithoutAnInputsPacket() {
        val case = syntheticCase(samplePacket)
        case.getAsJsonObject("inputs").remove("packet")
        assertTrue(VectorFrameChecks.applies(case))
        VectorFrameChecks.check(case)
    }

    @Test
    fun rejectsAPayloadMismatch() {
        val case = syntheticCase(samplePacket, expectedPayloadHex = "hex:deadbeef")
        val error = assertThrows(AssertionError::class.java) {
            VectorFrameChecks.check(case)
        }
        assertTrue(error.message!!.contains("rfcomm_synthetic_frame_case"))
        assertTrue(error.message!!.contains("payload"))
    }

    @Test
    fun rejectsATypeMismatch() {
        val case = syntheticCase(samplePacket, expectedType = "file_complete")
        assertThrows(AssertionError::class.java) { VectorFrameChecks.check(case) }
    }

    @Test
    fun rejectsAnUndecodableFrame() {
        val case = syntheticCase(samplePacket)
        case.getAsJsonObject("expected").addProperty("frame", "hex:00000002")
        val error = assertThrows(AssertionError::class.java) {
            VectorFrameChecks.check(case)
        }
        assertTrue(error.message!!.contains("does not decode"))
    }

    @Test
    fun doesNotApplyToErrorCasesOrBleShapes() {
        // Error case: hex input plus an error expectation, no packet.
        val errorCase = JsonParser.parseString(
            """
            {
              "name": "synthetic_error",
              "description": "d",
              "kind": "rfcomm_invented_error_kind",
              "inputs": {"hex": "hex:00000000"},
              "expected": {"error": "ProtocolError"}
            }
            """.trimIndent(),
        ).asJsonObject
        assertFalse(VectorFrameChecks.applies(errorCase))

        // BLE decode shape: frame is an object, not a hex string, and there
        // is no packet expectation.
        val bleCase = JsonParser.parseString(
            """
            {
              "name": "synthetic_ble",
              "description": "d",
              "kind": "ble_invented_kind",
              "inputs": {"hex": "hex:01020000000700000001"},
              "expected": {"frame": {"frame_type": 2, "message_id": 7, "chunk_index": 0, "chunk_count": 1, "payload": "hex:"}}
            }
            """.trimIndent(),
        ).asJsonObject
        assertFalse(VectorFrameChecks.applies(bleCase))
    }
}
