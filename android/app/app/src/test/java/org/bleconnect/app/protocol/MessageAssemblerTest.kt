package org.bleconnect.app.protocol

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MessageAssemblerTest {
    private fun clipboardPacket(text: String): Packet =
        Packet(CLIPBOARD, JsonObject().apply { addProperty("text", text) })

    @Test
    fun completesMultiChunkClipboardMessage() {
        val packet = clipboardPacket("hello".repeat(20))
        val frames = encodePacketChunks(packet, 1L, 23)
        assertEquals(10, frames.size)

        val assembler = MessageAssembler()
        frames.forEachIndexed { index, frame ->
            val result = assembler.add(frame)
            if (index == frames.lastIndex) {
                assertEquals(packet, result)
            } else {
                assertNull(result)
            }
        }
        assertEquals(0, assembler.pendingCount)
    }

    @Test
    fun duplicateCompletedMessageIsIgnored() {
        val packet = clipboardPacket("abcdefghijklmno")
        val frames = encodePacketChunks(packet, 3L, 23)
        assertEquals(2, frames.size)

        val assembler = MessageAssembler()
        assertNull(assembler.add(frames[0]))
        assertEquals(packet, assembler.add(frames[1]))
        // Replayed chunks of a completed message are dropped within the window.
        assertNull(assembler.add(frames[0]))
        assertEquals(0, assembler.pendingCount)
    }

    @Test
    fun duplicateWindowExpires() {
        var now = 0.0
        val assembler = MessageAssembler(dedupeWindow = 60.0, clock = { now })
        val packet = clipboardPacket("abcdefghijklmno")
        val frames = encodePacketChunks(packet, 3L, 23)

        assertNull(assembler.add(frames[0]))
        assertEquals(packet, assembler.add(frames[1]))

        now = 61.0
        // Outside the 60 second window the id may be used again.
        assertNull(assembler.add(frames[0]))
        assertEquals(packet, assembler.add(frames[1]))
    }

    @Test
    fun expiresIncompleteMessageAfterTimeout() {
        var now = 0.0
        val assembler = MessageAssembler(timeout = 10.0, clock = { now })
        val frame = BleFrame(FRAME_TYPE_CONTROL, 4L, 0, 2, "{}".toByteArray())

        assertNull(assembler.add(frame))
        assertEquals(1, assembler.pendingCount)

        now = 10.0
        // The boundary is exclusive: exactly the timeout does not expire.
        assertEquals(0, assembler.expire())
        assertEquals(1, assembler.pendingCount)

        now = 11.0
        assertEquals(1, assembler.expire())
        assertEquals(0, assembler.pendingCount)
    }

    @Test
    fun dropsOldestPendingWhenMaxPendingIsReached() {
        val assembler = MessageAssembler(maxPending = 4)
        for (id in 1L..4L) {
            assertNull(
                assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, id, 0, 2, "ab".toByteArray())),
            )
        }
        assertEquals(4, assembler.pendingCount)

        // The fifth message evicts the oldest pending id (1).
        assertNull(assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, 5L, 0, 2, "ab".toByteArray())))
        assertEquals(4, assembler.pendingCount)

        // Finishing the evicted message no longer completes it.
        assertNull(assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, 1L, 1, 2, "cd".toByteArray())))
        assertEquals(4, assembler.pendingCount)
    }

    @Test
    fun rejectsInconsistentChunkMetadata() {
        val assembler = MessageAssembler()
        assertNull(
            assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, 5L, 0, 2, "ab".toByteArray())),
        )
        assertProtocolError("inconsistent BLE chunk metadata") {
            assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, 5L, 0, 3, "ab".toByteArray()))
        }
        // The inconsistent message was dropped; a fresh start is possible.
        assertEquals(0, assembler.pendingCount)
        assertNull(
            assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, 5L, 0, 3, "ab".toByteArray())),
        )
        assertEquals(1, assembler.pendingCount)

        // A different frame type for the same id is inconsistent as well.
        val other = MessageAssembler()
        assertNull(
            other.add(BleFrame(FRAME_TYPE_CONTROL, 6L, 0, 2, "{\"type\":\"ping\"".toByteArray())),
        )
        assertProtocolError("inconsistent BLE chunk metadata") {
            other.add(BleFrame(FRAME_TYPE_CLIPBOARD, 6L, 0, 2, "ab".toByteArray()))
        }
    }

    @Test
    fun missingChunkNeverCompletes() {
        val assembler = MessageAssembler()
        assertNull(assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, 7L, 0, 3, "abc".toByteArray())))
        assertNull(assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, 7L, 2, 3, "ghi".toByteArray())))
        // A duplicate of chunk 2 does not fill the gap at index 1.
        assertNull(assembler.add(BleFrame(FRAME_TYPE_CLIPBOARD, 7L, 2, 3, "ghi".toByteArray())))
        assertEquals(1, assembler.pendingCount)
    }

    @Test
    fun rejectsInvalidAssemblerLimits() {
        val thrown = listOf(
            { MessageAssembler(timeout = 0.0) },
            { MessageAssembler(maxPending = 0) },
            { MessageAssembler(dedupeWindow = -1.0) },
        )
        for (constructor in thrown) {
            try {
                constructor()
                throw AssertionError("expected IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                assertEquals("assembler limits must be positive", expected.message)
            }
        }
    }

    @Test
    fun clipboardRoundTripThroughChunking() {
        val text = "Привет, мир!"
        val packet = clipboardPacket(text)
        val frames = encodePacketChunks(packet, 42L, 100)
        val assembler = MessageAssembler()
        var result: Packet? = null
        for (frame in frames) {
            result = assembler.add(frame) ?: result
        }
        assertNotNull(result)
        assertEquals(packet, result)
    }
}
