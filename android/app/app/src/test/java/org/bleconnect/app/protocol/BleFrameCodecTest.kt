package org.bleconnect.app.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BleFrameCodecTest {
    @Test
    fun frameRoundTrip() {
        val frame = BleFrame(FRAME_TYPE_CONTROL, 7L, 0, 1, "{}".toByteArray())
        assertEquals(frame, decodeFrame(encodeFrame(frame)))
    }

    @Test
    fun frameHeaderMatchesSpecExample() {
        // docs/spec.md 19.1: 01 02 00 00 00 07 00 00 00 01 followed by payload.
        val payload = "hi".toByteArray()
        val frame = BleFrame(FRAME_TYPE_CLIPBOARD, 7L, 0, 1, payload)
        val expected = hex("01020000000700000001") + payload
        assertArrayEquals(expected, encodeFrame(frame))
        assertEquals(frame, decodeFrame(expected))
    }

    @Test
    fun controlFrameHeaderMatchesSpecExample() {
        // docs/spec.md 19.2: 01 01 00 00 00 08 00 00 00 01
        val payload = """{"type":"find_phone","body":{"duration_s":30,"volume":1.0}}""".toByteArray()
        val frame = BleFrame(FRAME_TYPE_CONTROL, 8L, 0, 1, payload)
        assertArrayEquals(hex("01010000000800000001") + payload, encodeFrame(frame))
    }

    @Test
    fun multiChunkHeaderIsBigEndian() {
        val frame = BleFrame(FRAME_TYPE_CLIPBOARD, 0x01020304L, 0x0102, 0x0304, ByteArray(0))
        assertArrayEquals(
            hex("01020102030401020304"),
            encodeFrame(frame),
        )
    }

    @Test
    fun rejectsFrameThatIsTooShort() {
        assertProtocolError("BLE frame is too short") { decodeFrame(hex("0101000000080000")) }
    }

    @Test
    fun rejectsUnsupportedFrameVersion() {
        val data = hex("02010000000800000001")
        assertProtocolError("unsupported BLE frame version") { decodeFrame(data) }
    }

    @Test
    fun rejectsOversizedFramePayloadOnDecode() {
        val data = hex("01020000000700000001") + ByteArray(513)
        assertProtocolError("BLE frame payload is too large") { decodeFrame(data) }
    }

    @Test
    fun rejectsUnsupportedFrameType() {
        assertProtocolError("unsupported BLE frame type") { BleFrame(3, 1L, 0, 1, ByteArray(0)) }
        val data = hex("01030000000700000001")
        assertProtocolError("unsupported BLE frame type") { decodeFrame(data) }
    }

    @Test
    fun rejectsChunkIndexNotBelowChunkCount() {
        assertProtocolError("chunk_index must be below chunk_count") {
            BleFrame(FRAME_TYPE_CONTROL, 1L, 2, 2, ByteArray(0))
        }
    }

    @Test
    fun rejectsZeroChunkCount() {
        assertProtocolError("chunk_count is outside uint16") {
            BleFrame(FRAME_TYPE_CONTROL, 1L, 0, 0, ByteArray(0))
        }
    }

    @Test
    fun rejectsMessageIdOutsideUint32() {
        assertProtocolError("message_id is outside uint32") {
            BleFrame(FRAME_TYPE_CONTROL, -1L, 0, 1, ByteArray(0))
        }
        assertProtocolError("message_id is outside uint32") {
            BleFrame(FRAME_TYPE_CONTROL, 0x100000000L, 0, 1, ByteArray(0))
        }
        // The full uint32 range is accepted.
        BleFrame(FRAME_TYPE_CONTROL, 0xFFFFFFFFL, 0, 1, ByteArray(0))
    }

    @Test
    fun rejectsFramePayloadOverChunkLimit() {
        assertProtocolError("frame payload is too large") {
            BleFrame(FRAME_TYPE_CONTROL, 1L, 0, 1, ByteArray(513))
        }
    }

    @Test
    fun chunkSizeFollowsMtuFormula() {
        assertEquals(10, chunkSizeForMtu(23))
        assertEquals(87, chunkSizeForMtu(100))
        assertEquals(504, chunkSizeForMtu(517))
        assertEquals(512, chunkSizeForMtu(1000))
        // Very small MTUs still leave at least one payload byte.
        assertEquals(1, chunkSizeForMtu(13))
        assertEquals(1, chunkSizeForMtu(0))
    }

    @Test
    fun rejectsFrameWithNegativeChunkIndexOnConstruct() {
        assertProtocolError("chunk_index is outside uint16") {
            BleFrame(FRAME_TYPE_CONTROL, 1L, -1, 1, ByteArray(0))
        }
    }

    @Test
    fun assertThrowsSanity() {
        // Guards the helper itself: ProtocolError is an IllegalArgumentException.
        assertThrows(ProtocolError::class.java) {
            BleFrame(0, 1L, 0, 1, ByteArray(0))
        }
    }
}
