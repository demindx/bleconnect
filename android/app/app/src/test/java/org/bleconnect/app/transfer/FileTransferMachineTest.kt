package org.bleconnect.app.transfer

import com.google.gson.JsonObject
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.bleconnect.app.protocol.FILE_ACCEPT
import org.bleconnect.app.protocol.FILE_CANCEL
import org.bleconnect.app.protocol.FILE_CHUNK
import org.bleconnect.app.protocol.FILE_COMPLETE
import org.bleconnect.app.protocol.FILE_OFFER
import org.bleconnect.app.protocol.FILE_REJECT
import org.bleconnect.app.protocol.FILE_RESULT
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.protocol.jsonString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTransferMachineTest {
    private class FakeLink : PacketLink {
        val sent = ConcurrentLinkedQueue<Packet>()
        var onSend: (suspend (Packet) -> Unit)? = null
        var closed = false

        override suspend fun send(packet: Packet) {
            sent.add(packet)
            onSend?.invoke(packet)
        }

        override suspend fun receive(): Packet = throw IOException("not used in tests")

        override suspend fun close() {
            closed = true
        }

        fun types(): List<String> = sent.map { it.type }
    }

    private class FakeSink : FileSink {
        val written = ConcurrentLinkedQueue<ByteArray>()
        var finished: String? = null
        var aborted = false

        override suspend fun write(data: ByteArray) {
            written.add(data.copyOf())
        }

        override suspend fun finish(sha256: String) {
            finished = sha256
        }

        override suspend fun abort() {
            aborted = true
        }

        fun received(): ByteArray = written.fold(ByteArray(0)) { acc, part -> acc + part }
    }

    private class FakeSinkFactory(private val sink: FakeSink = FakeSink()) : FileSinkFactory {
        var createError: Exception? = null
        var lastSize: Long = -1

        override suspend fun create(name: String, size: Long): FileSink {
            createError?.let { throw it }
            lastSize = size
            return sink
        }
    }

    private class MemorySource(override val name: String, private val bytes: ByteArray) : FileSource {
        override val size: Long = bytes.size.toLong()
        private var offset = 0

        override suspend fun readChunk(chunkSize: Int): ByteArray? {
            if (offset >= bytes.size) return null
            val end = minOf(offset + chunkSize, bytes.size)
            return bytes.copyOfRange(offset, end).also { offset = end }
        }
    }

    private fun body(vararg pairs: Pair<String, Any>): JsonObject = JsonObject().apply {
        for ((key, value) in pairs) {
            when (value) {
                is String -> addProperty(key, value)
                is Int -> addProperty(key, value)
                is Long -> addProperty(key, value)
                is Boolean -> addProperty(key, value)
                else -> throw IllegalArgumentException("unsupported test value")
            }
        }
    }

    private fun offerFor(transferId: String, name: String = "photo.jpg", size: Long = 1024L): Packet =
        Packet(FILE_OFFER, body("transfer_id" to transferId, "name" to name, "size" to size))

    private fun sha256Hex(data: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(data)
            .joinToString("") { "%02x".format(it) }

    // --- send side --------------------------------------------------------

    @Test
    fun sendHappyPathOffersChunksAndCompletes() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        val payload = ByteArray(150_000) { (it % 251).toByte() }
        val states = mutableListOf<TransferState>()
        machine.onProgress = { states.add(it.state) }

        link.onSend = { packet ->
            val transferId = jsonString(packet.body.get("transfer_id"))!!
            when (packet.type) {
                FILE_OFFER -> machine.handlePacket(
                    Packet(FILE_ACCEPT, body("transfer_id" to transferId, "offset" to 0)),
                )
                FILE_COMPLETE -> machine.handlePacket(
                    Packet(FILE_RESULT, body("transfer_id" to transferId, "ok" to true)),
                )
            }
        }

        val result = machine.send(MemorySource("photo.jpg", payload))

        assertEquals(TransferState.COMPLETED, result.state)
        assertEquals(payload.size.toLong(), result.transferred)
        assertEquals("photo.jpg", result.name)

        val types = link.types()
        assertEquals(FILE_OFFER, types.first())
        assertEquals(FILE_COMPLETE, types.last())
        assertEquals(3, types.count { it == FILE_CHUNK }) // 150_000 / 64_KiB

        // Offsets are the number of bytes already sent.
        val offsets = link.sent.filter { it.type == FILE_CHUNK }.map {
            it.body.get("offset").asLong
        }
        assertEquals(listOf(0L, 65_536L, 131_072L), offsets)

        // The digest in file_complete covers every chunk byte.
        val complete = link.sent.first { it.type == FILE_COMPLETE }
        assertEquals(sha256Hex(payload), jsonString(complete.body.get("sha256")))

        assertTrue(types.none { it == FILE_CANCEL })
        assertEquals(TransferState.OFFERING, states.first())
        assertEquals(TransferState.COMPLETED, states.last())
    }

    @Test
    fun acceptWithZeroOffsetProceeds() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        val payload = "hello".toByteArray()
        link.onSend = { packet ->
            val transferId = jsonString(packet.body.get("transfer_id"))!!
            when (packet.type) {
                FILE_OFFER -> machine.handlePacket(
                    Packet(FILE_ACCEPT, body("transfer_id" to transferId, "offset" to 0)),
                )
                FILE_COMPLETE -> machine.handlePacket(
                    Packet(FILE_RESULT, body("transfer_id" to transferId, "ok" to true)),
                )
            }
        }

        val result = machine.send(MemorySource("note.txt", payload))
        assertEquals(TransferState.COMPLETED, result.state)
        assertEquals(
            listOf(FILE_OFFER, FILE_CHUNK, FILE_COMPLETE),
            link.types(),
        )
    }

    @Test
    fun nonZeroAcceptOffsetAbortsWithInvalidOffsetAndNoChunks() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        var rejectOffset = true
        link.onSend = { packet ->
            val transferId = jsonString(packet.body.get("transfer_id"))!!
            when (packet.type) {
                FILE_OFFER -> {
                    val offset = if (rejectOffset) 1L else 0L
                    machine.handlePacket(
                        Packet(FILE_ACCEPT, body("transfer_id" to transferId, "offset" to offset)),
                    )
                }
                FILE_COMPLETE -> machine.handlePacket(
                    Packet(FILE_RESULT, body("transfer_id" to transferId, "ok" to true)),
                )
            }
        }

        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("note.txt", "hello".toByteArray())) }
        }
        assertEquals("invalid_offset", error.code)
        assertEquals(TransferState.FAILED, machine.currentState())

        val types = link.types()
        // No chunk ever leaves the link; the abort is a file_cancel carrying
        // the section 14 code.
        assertEquals(listOf(FILE_OFFER, FILE_CANCEL), types)
        assertEquals("invalid_offset", jsonString(link.sent.last().body.get("reason")))

        // No pending response is left behind: the same machine can arm a
        // fresh waiter and complete a second transfer normally (armResponse
        // would raise `busy` if the failed one lingered).
        rejectOffset = false
        val result = machine.send(MemorySource("note.txt", "hello".toByteArray()))
        assertEquals(TransferState.COMPLETED, result.state)
        assertEquals(FILE_COMPLETE, link.types().last())
    }

    @Test
    fun missingAcceptOffsetAbortsWithInvalidOffset() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        link.onSend = { packet ->
            if (packet.type == FILE_OFFER) {
                val transferId = jsonString(packet.body.get("transfer_id"))!!
                // No offset member at all: required by 9.3.
                machine.handlePacket(
                    Packet(FILE_ACCEPT, body("transfer_id" to transferId)),
                )
            }
        }

        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("note.txt", "hello".toByteArray())) }
        }
        assertEquals("invalid_offset", error.code)
        assertEquals(TransferState.FAILED, machine.currentState())
        assertEquals(listOf(FILE_OFFER, FILE_CANCEL), link.types())
        assertEquals("invalid_offset", jsonString(link.sent.last().body.get("reason")))
    }

    @Test
    fun sendRejectSurfacesTheReasonCode() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        link.onSend = { packet ->
            if (packet.type == FILE_OFFER) {
                val transferId = jsonString(packet.body.get("transfer_id"))!!
                machine.handlePacket(
                    Packet(FILE_REJECT, body("transfer_id" to transferId, "reason" to "file_too_large")),
                )
            }
        }

        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("big.bin", ByteArray(10))) }
        }
        assertEquals("file_too_large", error.code)
        assertEquals(TransferState.FAILED, machine.currentState())
        // A reject is answered with file_cancel carrying the same code.
        assertEquals(FILE_CANCEL, link.types().last())
    }

    @Test
    fun sendTimesOutWithoutAccept() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(
            link,
            FakeSinkFactory(),
            acceptTimeoutMs = 50,
            resultTimeoutMs = 50,
        )
        link.onSend = { /* never respond */ }

        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("photo.jpg", ByteArray(10))) }
        }
        assertEquals("timeout", error.code)
        assertEquals(FILE_CANCEL, link.types().last())
        assertEquals("timeout", jsonString(link.sent.last().body.get("reason")))
        assertEquals(TransferState.FAILED, machine.currentState())
    }

    @Test
    fun sendRejectsOversizedSourceBeforeAnyTraffic() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory(), maxBytes = 1024)
        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("big.bin", ByteArray(2048))) }
        }
        assertEquals("file_too_large", error.code)
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun peerCancelDuringVerificationFailsTheSend() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        link.onSend = { packet ->
            when (packet.type) {
                FILE_OFFER -> {
                    val transferId = jsonString(packet.body.get("transfer_id"))!!
                    machine.handlePacket(
                        Packet(FILE_ACCEPT, body("transfer_id" to transferId, "offset" to 0)),
                    )
                }
                FILE_COMPLETE -> {
                    val transferId = jsonString(packet.body.get("transfer_id"))!!
                    machine.handlePacket(
                        Packet(FILE_CANCEL, body("transfer_id" to transferId, "reason" to "cancelled")),
                    )
                }
            }
        }

        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("photo.jpg", ByteArray(10))) }
        }
        assertEquals("cancelled", error.code)
    }

    @Test
    fun nonBooleanOkIsTreatedAsFailure() = runBlocking {
        // Clarified 9.3: file_result.ok is a JSON boolean; anything else is
        // a failure carrying a section 14 code (the peer's `error` member
        // when present, transfer_failed otherwise).
        val cases = listOf(
            Triple(com.google.gson.JsonPrimitive(1), null, "transfer_failed"),
            Triple(com.google.gson.JsonPrimitive("true"), "storage_error", "storage_error"),
            Triple(com.google.gson.JsonPrimitive(false), "hash_mismatch", "hash_mismatch"),
            Triple(com.google.gson.JsonNull.INSTANCE, null, "transfer_failed"),
        )
        for ((ok, peerCode, expectedCode) in cases) {
            val link = FakeLink()
            val machine = FileTransferMachine(link, FakeSinkFactory())
            link.onSend = { packet ->
                val transferId = jsonString(packet.body.get("transfer_id"))!!
                when (packet.type) {
                    FILE_OFFER -> machine.handlePacket(
                        Packet(FILE_ACCEPT, body("transfer_id" to transferId, "offset" to 0)),
                    )
                    FILE_COMPLETE -> {
                        val resultBody = org.bleconnect.app.protocol.jsonObjectOf(
                            "transfer_id" to org.bleconnect.app.protocol.stringValue(transferId),
                            "ok" to ok,
                        ).apply {
                            if (peerCode != null) addProperty("error", peerCode)
                        }
                        machine.handlePacket(Packet(FILE_RESULT, resultBody))
                    }
                }
            }

            val error = assertThrows(TransferError::class.java) {
                runBlocking { machine.send(MemorySource("note.txt", "hello".toByteArray())) }
            }
            assertEquals("ok=$ok", expectedCode, error.code)
            assertEquals("ok=$ok", TransferState.FAILED, machine.currentState())
        }
    }

    @Test
    fun unknownRejectReasonIsCoercedAndNeverSentBackOnTheWire() = runBlocking {
        // 9.3: a reason outside the section 14 vocabulary is treated as
        // `rejected`; the unknown string must never appear on the wire.
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        link.onSend = { packet ->
            if (packet.type == FILE_OFFER) {
                val transferId = jsonString(packet.body.get("transfer_id"))!!
                machine.handlePacket(
                    Packet(
                        FILE_REJECT,
                        body("transfer_id" to transferId, "reason" to "brand_new_future_code"),
                    ),
                )
            }
        }

        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("note.txt", "hello".toByteArray())) }
        }
        assertEquals("rejected", error.code)
        val cancel = link.sent.last { it.type == FILE_CANCEL }
        assertEquals("rejected", jsonString(cancel.body.get("reason")))
        // Nothing anywhere on the wire carries the unknown string.
        assertTrue(link.sent.none { encodeContains(it, "brand_new_future_code") })
    }

    @Test
    fun nonStringRejectReasonIsCoercedToRejected() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        link.onSend = { packet ->
            if (packet.type == FILE_OFFER) {
                val transferId = jsonString(packet.body.get("transfer_id"))!!
                machine.handlePacket(
                    Packet(FILE_REJECT, body("transfer_id" to transferId, "reason" to 42)),
                )
            }
        }

        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("note.txt", "hello".toByteArray())) }
        }
        assertEquals("rejected", error.code)
        assertEquals("rejected", jsonString(link.sent.last { it.type == FILE_CANCEL }.body.get("reason")))
    }

    @Test
    fun unknownFileResultErrorCodeIsCoercedToTransferFailed() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        link.onSend = { packet ->
            when (packet.type) {
                FILE_OFFER -> {
                    val transferId = jsonString(packet.body.get("transfer_id"))!!
                    machine.handlePacket(
                        Packet(FILE_ACCEPT, body("transfer_id" to transferId, "offset" to 0)),
                    )
                }
                FILE_COMPLETE -> {
                    val transferId = jsonString(packet.body.get("transfer_id"))!!
                    machine.handlePacket(
                        Packet(
                            FILE_RESULT,
                            body(
                                "transfer_id" to transferId,
                                "ok" to false,
                                "error" to "future_code",
                            ),
                        ),
                    )
                }
            }
        }

        val error = assertThrows(TransferError::class.java) {
            runBlocking { machine.send(MemorySource("note.txt", "hello".toByteArray())) }
        }
        assertEquals("transfer_failed", error.code)
    }

    private fun encodeContains(packet: Packet, needle: String): Boolean =
        org.bleconnect.app.protocol.encodePacket(packet)
            .toString(Charsets.ISO_8859_1)
            .contains(needle)

    @Test
    fun busyWhileSendingRejectsAnIncomingOffer() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory(), acceptTimeoutMs = 5_000)
        val offerSeen = CompletableDeferred<Unit>()
        link.onSend = { packet ->
            if (packet.type == FILE_OFFER && offerSeen.isCompleted.not()) {
                offerSeen.complete(Unit)
            }
        }

        val sender = launch { machine.send(MemorySource("photo.jpg", ByteArray(10))) }
        offerSeen.await()

        // An offer arriving while a send holds the lock is rejected with busy.
        machine.handlePacket(offerFor("incoming-1"))
        val reject = link.sent.first { it.type == FILE_REJECT }
        assertEquals("busy", jsonString(reject.body.get("reason")))

        sender.cancelAndJoin()
        assertEquals(FILE_CANCEL, link.types().last())
        assertEquals(TransferState.CANCELLED, machine.currentState())
    }

    // --- receive side -----------------------------------------------------

    @Test
    fun receiveHappyPathWritesVerifiesAndAcknowledges() = runBlocking {
        val link = FakeLink()
        val sink = FakeSink()
        val machine = FileTransferMachine(link, FakeSinkFactory(sink))
        val payload = ByteArray(70_000) { (it % 127).toByte() }
        val transferId = "8e4b7c1e-6f11-4f6e-9f3a-1c2d3e4f5a6b"

        assertTrue(machine.handlePacket(offerFor(transferId, size = payload.size.toLong())))
        assertEquals(FILE_ACCEPT, link.types().last())

        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + 65_536, payload.size)
            val chunk = payload.copyOfRange(offset, end)
            machine.handlePacket(
                Packet(FILE_CHUNK, body("transfer_id" to transferId, "offset" to offset), chunk),
            )
            offset = end
        }

        machine.handlePacket(
            Packet(FILE_COMPLETE, body("transfer_id" to transferId, "sha256" to sha256Hex(payload))),
        )

        assertArrayEquals(payload, sink.received())
        assertEquals(sha256Hex(payload), sink.finished)
        assertEquals(false, sink.aborted)
        val result = link.sent.first { it.type == FILE_RESULT }
        assertEquals(true, result.body.get("ok").asBoolean)
        assertEquals(TransferState.COMPLETED, machine.currentState())
    }

    @Test
    fun receiveRejectsAnUnknownName() = runBlocking {
        val link = FakeLink()
        val factory = FakeSinkFactory()
        factory.createError = IllegalArgumentException("file name is empty after sanitization")
        val machine = FileTransferMachine(link, factory)

        machine.handlePacket(offerFor("t-1", name = "..", size = 10))
        val reject = link.sent.first { it.type == FILE_REJECT }
        assertEquals("invalid_name", jsonString(reject.body.get("reason")))
        assertNull(link.sent.firstOrNull { it.type == FILE_ACCEPT })
    }

    @Test
    fun receiveRejectsOversizedOffer() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory(), maxBytes = 1024)
        machine.handlePacket(offerFor("t-1", size = 2048))
        val reject = link.sent.first { it.type == FILE_REJECT }
        assertEquals("file_too_large", jsonString(reject.body.get("reason")))
    }

    @Test
    fun receiveInvalidOffsetCancelsTheTransfer() = runBlocking {
        val link = FakeLink()
        val sink = FakeSink()
        val machine = FileTransferMachine(link, FakeSinkFactory(sink))
        val transferId = "t-offset"
        machine.handlePacket(offerFor(transferId, size = 10))

        machine.handlePacket(
            Packet(FILE_CHUNK, body("transfer_id" to transferId, "offset" to 5), ByteArray(3)),
        )

        val cancel = link.sent.first { it.type == FILE_CANCEL }
        assertEquals("invalid_offset", jsonString(cancel.body.get("reason")))
        assertTrue(sink.aborted)
        assertEquals(TransferState.FAILED, machine.currentState())

        // Further chunks for the dead transfer are answered with unknown_transfer.
        machine.handlePacket(
            Packet(FILE_CHUNK, body("transfer_id" to transferId, "offset" to 0), ByteArray(3)),
        )
        val second = link.sent.filter { it.type == FILE_CANCEL }.last()
        assertEquals("unknown_transfer", jsonString(second.body.get("reason")))
    }

    @Test
    fun receiveHashMismatchReportsTheCodeAndDeletesTheItem() = runBlocking {
        val link = FakeLink()
        val sink = FakeSink()
        val machine = FileTransferMachine(link, FakeSinkFactory(sink))
        val payload = "hello".toByteArray()
        val transferId = "t-hash"
        machine.handlePacket(offerFor(transferId, size = payload.size.toLong()))
        machine.handlePacket(
            Packet(FILE_CHUNK, body("transfer_id" to transferId, "offset" to 0), payload),
        )
        machine.handlePacket(
            Packet(FILE_COMPLETE, body("transfer_id" to transferId, "sha256" to "0".repeat(64))),
        )

        assertTrue(sink.aborted)
        assertNull(sink.finished)
        val result = link.sent.first { it.type == FILE_RESULT }
        assertEquals(false, result.body.get("ok").asBoolean)
        assertEquals("hash_mismatch", jsonString(result.body.get("error")))
        assertEquals(TransferState.FAILED, machine.currentState())
    }

    @Test
    fun receiveSizeMismatchReportsTheCode() = runBlocking {
        val link = FakeLink()
        val sink = FakeSink()
        val machine = FileTransferMachine(link, FakeSinkFactory(sink))
        val transferId = "t-size"
        // Offer promises more bytes than the sender actually delivers.
        machine.handlePacket(offerFor(transferId, size = 100))
        machine.handlePacket(
            Packet(FILE_CHUNK, body("transfer_id" to transferId, "offset" to 0), ByteArray(10)),
        )
        machine.handlePacket(
            Packet(FILE_COMPLETE, body("transfer_id" to transferId, "sha256" to sha256Hex(ByteArray(10)))),
        )

        val result = link.sent.first { it.type == FILE_RESULT }
        assertEquals(false, result.body.get("ok").asBoolean)
        assertEquals("size_mismatch", jsonString(result.body.get("error")))
        assertTrue(sink.aborted)
    }

    @Test
    fun peerCancelDropsTheIncomingFile() = runBlocking {
        val link = FakeLink()
        val sink = FakeSink()
        val machine = FileTransferMachine(link, FakeSinkFactory(sink))
        val transferId = "t-cancel"
        machine.handlePacket(offerFor(transferId, size = 10))
        machine.handlePacket(
            Packet(FILE_CANCEL, body("transfer_id" to transferId, "reason" to "cancelled")),
        )

        assertTrue(sink.aborted)
        assertEquals(TransferState.CANCELLED, machine.currentState())
        // No reply to a peer cancel.
        assertNull(link.sent.firstOrNull { it.type == FILE_RESULT })
    }

    @Test
    fun peerErrorCodeAbortsAnActiveReceive() = runBlocking {
        val link = FakeLink()
        val sink = FakeSink()
        val machine = FileTransferMachine(link, FakeSinkFactory(sink))
        val transferId = "t-error"
        machine.handlePacket(offerFor(transferId, size = 10))
        machine.handlePacket(
            Packet(FILE_CHUNK, body("transfer_id" to transferId, "offset" to 0), ByteArray(4)),
        )

        machine.abortFromPeer("storage_error")

        assertTrue(sink.aborted)
        val result = link.sent.first { it.type == FILE_RESULT }
        assertEquals(false, result.body.get("ok").asBoolean)
        assertEquals("storage_error", jsonString(result.body.get("error")))
        assertEquals(TransferState.FAILED, machine.currentState())
    }

    @Test
    fun unknownTransferIsAnsweredWithFileCancel() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory())
        machine.handlePacket(
            Packet(FILE_CHUNK, body("transfer_id" to "ghost", "offset" to 0), ByteArray(3)),
        )
        val cancel = link.sent.first { it.type == FILE_CANCEL }
        assertEquals("unknown_transfer", jsonString(cancel.body.get("reason")))
        // An accept/result/cancel for an unknown transfer is ignored (9.3).
        link.sent.clear()
        machine.handlePacket(
            Packet(FILE_RESULT, body("transfer_id" to "ghost", "ok" to true)),
        )
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun invalidLimitsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            FileTransferMachine(FakeLink(), FakeSinkFactory(), maxBytes = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FileTransferMachine(FakeLink(), FakeSinkFactory(), chunkSize = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FileTransferMachine(FakeLink(), FakeSinkFactory(), acceptTimeoutMs = 0)
        }
    }

    @Test
    fun abortCodeReplacesTheCancelledReason() = runBlocking {
        val link = FakeLink()
        val machine = FileTransferMachine(link, FakeSinkFactory(), acceptTimeoutMs = 30_000)
        val offerSeen = CompletableDeferred<Unit>()
        link.onSend = { packet ->
            if (packet.type == FILE_OFFER) offerSeen.complete(Unit)
        }
        val sender = launch { machine.send(MemorySource("photo.jpg", ByteArray(10))) }
        offerSeen.await()

        machine.abortWithCode("storage_error")
        sender.cancelAndJoin()

        val cancel = link.sent.last { it.type == FILE_CANCEL }
        assertEquals("storage_error", jsonString(cancel.body.get("reason")))
        assertEquals(TransferState.FAILED, machine.currentState())
        assertNotNull(machine.currentProgress())
    }
}
