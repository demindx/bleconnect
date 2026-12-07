package org.bleconnect.app.transfer

import org.bleconnect.app.protocol.FILE_ACCEPT
import org.bleconnect.app.protocol.FILE_CANCEL
import org.bleconnect.app.protocol.FILE_CHUNK
import org.bleconnect.app.protocol.FILE_COMPLETE
import org.bleconnect.app.protocol.FILE_OFFER
import org.bleconnect.app.protocol.FILE_REJECT
import org.bleconnect.app.protocol.FILE_RESULT
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.protocol.booleanValue
import org.bleconnect.app.protocol.coerceErrorCode
import org.bleconnect.app.protocol.filePacket
import org.bleconnect.app.protocol.jsonInteger
import org.bleconnect.app.protocol.jsonObjectOf
import org.bleconnect.app.protocol.jsonString
import org.bleconnect.app.protocol.longValue
import org.bleconnect.app.protocol.stringValue
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/*
Pattern: State machine with ports (State + Ports and Adapters)
Where: transfer/FileTransferMachine.kt (this file)
Why: the send/receive transfer lifecycle has many combinations (offer, accept,
     reject, offsets, hashes, timeouts, cancellation) that are far easier to
     reason about as explicit states behind three small ports (PacketLink,
     FileSource, FileSink) than as scattered socket code; the same structure
     exists in the Python reference (application/file_transfer_service.py) so
     both peers behave identically.
Rejected alternative: driving transfers directly from the RFCOMM reader
     callbacks - every transition would then require a Bluetooth device to
     test, and send/receive interleaving would be implicit.
*/

private val INT_PATTERN = Regex("-?(0|[1-9][0-9]*)")

class FileTransferMachine(
    private val link: PacketLink,
    private val sinkFactory: FileSinkFactory,
    private val maxBytes: Long = DEFAULT_MAX_FILE_SIZE,
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    var onProgress: ((TransferProgress) -> Unit)? = null,
    private val acceptTimeoutMs: Long = DEFAULT_ACCEPT_TIMEOUT_MS,
    private val resultTimeoutMs: Long = DEFAULT_RESULT_TIMEOUT_MS,
) {
    init {
        if (maxBytes <= 0 || chunkSize <= 0) {
            throw IllegalArgumentException("file limits must be positive")
        }
        if (acceptTimeoutMs <= 0 || resultTimeoutMs <= 0) {
            throw IllegalArgumentException("timeouts must be positive")
        }
    }

    private val sendLock = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Packet>>()
    private val incoming = ConcurrentHashMap<String, Incoming>()
    private val cancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var state: TransferState = TransferState.IDLE

    @Volatile
    private var progress: TransferProgress? = null

    @Volatile
    private var abortCode: String? = null

    fun currentState(): TransferState = state

    fun currentProgress(): TransferProgress? = progress

    /**
     * Arm an abort with a peer-supplied section 14 code: the next cancellation
     * of the running send reports that code instead of `cancelled`
     * (specification 9.3, `error` handling).
     */
    fun abortWithCode(code: String) {
        abortCode = code
    }

    /** Abort an active receive after a peer `error`, reporting the peer's code. */
    suspend fun abortFromPeer(code: String) {
        val transferId = incoming.keys.firstOrNull() ?: return
        abortIncoming(transferId, code, result = true)
    }

    /** Send one file end to end; raises [TransferError] on failure. */
    suspend fun send(source: FileSource): TransferProgress = sendLock.withLock {
        if (source.size < 0) {
            throw TransferError("invalid_size", "file size is invalid")
        }
        if (source.size > maxBytes) {
            throw TransferError("file_too_large", "file exceeds the configured limit")
        }
        // Sender-side name rules (9.6): never offer a name the peer refuses.
        validateFileNameForSend(source.name)
        if (incoming.isNotEmpty()) {
            throw TransferError("busy", "a receive is already in progress")
        }

        val transferId = UUID.randomUUID().toString()
        val name = source.name
        cancelled.remove(transferId)
        val hasher = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        try {
            setState(TransferState.OFFERING, transferId, name, TransferDirection.SEND, 0, source.size)

            // The response waiter is armed before the request is written: on a
            // multithreaded runtime the concurrent reader can deliver
            // file_accept/file_result while link.send is still suspending, and
            // a response that arrives before the waiter exists would be lost.
            // The bytes on the wire are identical to the Python ordering.
            val acceptResponse = armResponse(transferId)
            link.send(
                filePacket(
                    FILE_OFFER,
                    jsonObjectOf(
                        "transfer_id" to stringValue(transferId),
                        "name" to stringValue(name),
                        "size" to longValue(source.size),
                        "mime" to stringValue("application/octet-stream"),
                    ),
                ),
            )
            setState(TransferState.AWAITING_ACCEPT, transferId, name, TransferDirection.SEND, 0, source.size)
            checkResponse(awaitResponse(transferId, acceptResponse, acceptTimeoutMs), transferId, name, source.size)

            setState(TransferState.SENDING, transferId, name, TransferDirection.SEND, 0, source.size)
            while (true) {
                val chunk = source.readChunk(chunkSize) ?: break
                if (chunk.isEmpty()) {
                    throw TransferError("invalid_chunk", "empty or invalid chunk")
                }
                if (offset + chunk.size > source.size) {
                    throw TransferError("size_mismatch", "source changed size")
                }
                hasher.update(chunk)
                link.send(
                    filePacket(
                        FILE_CHUNK,
                        jsonObjectOf(
                            "transfer_id" to stringValue(transferId),
                            "offset" to longValue(offset),
                        ),
                        chunk,
                    ),
                )
                offset += chunk.size
                setState(TransferState.SENDING, transferId, name, TransferDirection.SEND, offset, source.size)
                if (transferId in cancelled) {
                    throw TransferError("cancelled", "peer cancelled the transfer")
                }
            }

            if (offset != source.size) {
                throw TransferError("size_mismatch", "source changed size")
            }

            val digest = hasher.digest().joinToString("") { "%02x".format(it) }
            val resultResponse = armResponse(transferId)
            link.send(
                filePacket(
                    FILE_COMPLETE,
                    jsonObjectOf(
                        "transfer_id" to stringValue(transferId),
                        "sha256" to stringValue(digest),
                    ),
                ),
            )
            setState(TransferState.VERIFYING, transferId, name, TransferDirection.SEND, offset, source.size)
            val result = awaitResponse(transferId, resultResponse, resultTimeoutMs)
            if (result.type == FILE_CANCEL) {
                throw TransferError("cancelled", "peer cancelled the transfer")
            }
            val okElement = result.body.get("ok")
            val ok = okElement != null &&
                okElement.isJsonPrimitive &&
                okElement.asJsonPrimitive.isBoolean &&
                okElement.asJsonPrimitive.asBoolean
            if (result.type != FILE_RESULT || !ok) {
                val code = coerceErrorCode(jsonString(result.body.get("error")), "transfer_failed")
                throw TransferError(code)
            }

            setState(TransferState.COMPLETED, transferId, name, TransferDirection.SEND, source.size, source.size)
            return@withLock progressOrRaise()
        } catch (error: CancellationException) {
            val code = abortCode ?: "cancelled"
            withContext(NonCancellable) {
                sendCancel(transferId, code)
                if (code == "cancelled") {
                    setState(TransferState.CANCELLED, transferId, name, TransferDirection.SEND, offset, source.size)
                } else {
                    setState(TransferState.FAILED, transferId, name, TransferDirection.SEND, offset, source.size)
                }
            }
            throw error
        } catch (error: TransferError) {
            withContext(NonCancellable) {
                sendCancel(transferId, error.code)
                setState(TransferState.FAILED, transferId, name, TransferDirection.SEND, offset, source.size)
            }
            throw error
        } catch (error: Exception) {
            withContext(NonCancellable) {
                sendCancel(transferId, "transfer_failed")
                setState(TransferState.FAILED, transferId, name, TransferDirection.SEND, offset, source.size)
            }
            throw TransferError("transfer_failed", error.message)
        } finally {
            pending.remove(transferId)
            cancelled.remove(transferId)
            abortCode = null
        }
    }

    /** Dispatch one incoming RFCOMM packet; returns true when handled. */
    suspend fun handlePacket(packet: Packet): Boolean = when (packet.type) {
        FILE_ACCEPT, FILE_REJECT, FILE_RESULT -> resolveResponse(packet)
        FILE_OFFER -> {
            handleOffer(packet)
            true
        }
        FILE_CHUNK -> {
            handleChunk(packet)
            true
        }
        FILE_COMPLETE -> {
            handleComplete(packet)
            true
        }
        FILE_CANCEL -> {
            resolveResponse(packet)
            handleCancel(packet)
            true
        }
        else -> false
    }

    /** Abort every incoming transfer and close the link. */
    suspend fun close() {
        for (transferId in incoming.keys.toList()) {
            abortIncoming(transferId, "closed")
        }
        for (deferred in pending.values) {
            deferred.completeExceptionally(IOException("file link closed"))
        }
        pending.clear()
        cancelled.clear()
        link.close()
    }

    // --- response waiters -------------------------------------------------

    private fun armResponse(transferId: String): CompletableDeferred<Packet> {
        val deferred = CompletableDeferred<Packet>()
        val existing = pending.putIfAbsent(transferId, deferred)
        if (existing != null) {
            throw TransferError("busy", "a response is already pending")
        }
        return deferred
    }

    private suspend fun awaitResponse(
        transferId: String,
        deferred: CompletableDeferred<Packet>,
        timeoutMs: Long,
    ): Packet = try {
        withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: throw TransferError("timeout", "peer did not respond")
    } finally {
        pending.remove(transferId)
    }

    private fun resolveResponse(packet: Packet): Boolean {
        val transferId = jsonString(packet.body.get("transfer_id")) ?: return false
        val deferred = pending.remove(transferId) ?: return false
        return deferred.complete(packet)
    }

    private fun checkResponse(
        response: Packet,
        transferId: String,
        name: String,
        size: Long,
    ) {
        when (response.type) {
            // Specification 9.3: file_accept.offset is always 0 in MVP; a
            // sender that receives anything else aborts with invalid_offset
            // before a single chunk leaves the link.
            FILE_ACCEPT -> {
                val offset = jsonInteger(response.body.get("offset"))
                if (offset == null || offset != 0L) {
                    setState(
                        TransferState.FAILED,
                        transferId,
                        name,
                        TransferDirection.SEND,
                        0,
                        size,
                    )
                    throw TransferError("invalid_offset")
                }
            }
            FILE_REJECT -> {
                setState(TransferState.FAILED, transferId, name, TransferDirection.SEND, 0, size)
                // 9.3: a reason outside the section 14 vocabulary is treated
                // as `rejected` and is never forwarded back on the wire.
                val reason = coerceErrorCode(jsonString(response.body.get("reason")), "rejected")
                throw TransferError(reason)
            }
            FILE_CANCEL -> {
                setState(TransferState.CANCELLED, transferId, name, TransferDirection.SEND, 0, size)
                throw TransferError("cancelled")
            }
            else -> throw TransferError("protocol_error", "unexpected file response")
        }
    }

    // --- receive side -----------------------------------------------------

    private suspend fun handleOffer(packet: Packet) {
        val transferId = jsonString(packet.body.get("transfer_id"))
        val name = jsonString(packet.body.get("name"))
        val size = jsonInteger(packet.body.get("size"))

        if (sendLock.isLocked || incoming.isNotEmpty()) {
            sendReject(transferId, "busy")
            return
        }
        if (transferId.isNullOrEmpty() || name.isNullOrEmpty() || size == null || size < 0) {
            sendReject(transferId, "invalid_offer")
            return
        }
        if (size > maxBytes) {
            sendReject(transferId, "file_too_large")
            return
        }

        val sink = try {
            sinkFactory.create(name, size)
        } catch (error: IllegalArgumentException) {
            sendReject(transferId, "invalid_name")
            return
        } catch (error: IOException) {
            sendReject(transferId, "storage_error")
            return
        }

        incoming[transferId] = Incoming(sink, name, size)
        setState(TransferState.RECEIVING, transferId, name, TransferDirection.RECEIVE, 0, size)
        link.send(
            filePacket(
                FILE_ACCEPT,
                jsonObjectOf(
                    "transfer_id" to stringValue(transferId),
                    "offset" to longValue(0),
                ),
            ),
        )
    }

    private suspend fun handleChunk(packet: Packet) {
        val transferId = jsonString(packet.body.get("transfer_id"))
        val current = transferId?.let { incoming[it] }
        if (transferId == null || current == null) {
            sendCancel(transferId, "unknown_transfer")
            return
        }

        val offset = jsonInteger(packet.body.get("offset"))
        if (offset == null || offset != current.received) {
            abortIncoming(transferId, "invalid_offset")
            return
        }
        if (packet.payload.isEmpty()) {
            abortIncoming(transferId, "empty_chunk")
            return
        }
        if (current.received + packet.payload.size > current.size) {
            abortIncoming(transferId, "size_mismatch")
            return
        }

        try {
            current.sink.write(packet.payload)
        } catch (error: IOException) {
            abortIncoming(transferId, "storage_error", result = true)
            return
        }

        current.hasher.update(packet.payload)
        current.received += packet.payload.size
        setState(
            TransferState.RECEIVING,
            transferId,
            current.name,
            TransferDirection.RECEIVE,
            current.received,
            current.size,
        )
    }

    private suspend fun handleComplete(packet: Packet) {
        val transferId = jsonString(packet.body.get("transfer_id"))
        val current = transferId?.let { incoming[it] }
        if (transferId == null || current == null) {
            sendCancel(transferId, "unknown_transfer")
            return
        }

        val expected = jsonString(packet.body.get("sha256"))
        val digest = current.hasher.digest().joinToString("") { "%02x".format(it) }
        if (current.received != current.size) {
            abortIncoming(transferId, "size_mismatch", result = true)
            return
        }
        if (expected == null || !expected.equals(digest, ignoreCase = true)) {
            abortIncoming(transferId, "hash_mismatch", result = true)
            return
        }

        try {
            current.sink.finish(digest)
        } catch (error: IOException) {
            abortIncoming(transferId, "storage_error", result = true)
            return
        }

        incoming.remove(transferId)
        setState(
            TransferState.COMPLETED,
            transferId,
            current.name,
            TransferDirection.RECEIVE,
            current.size,
            current.size,
        )
        link.send(
            filePacket(
                FILE_RESULT,
                jsonObjectOf(
                    "transfer_id" to stringValue(transferId),
                    "ok" to booleanValue(true),
                ),
            ),
        )
    }

    private suspend fun handleCancel(packet: Packet) {
        val transferId = jsonString(packet.body.get("transfer_id")) ?: return
        cancelled.add(transferId)
        val current = incoming.remove(transferId) ?: return
        try {
            current.sink.abort()
        } catch (error: IOException) {
            // Best effort: the peer already stopped sending.
        }
        setState(
            TransferState.CANCELLED,
            transferId,
            current.name,
            TransferDirection.RECEIVE,
            current.received,
            current.size,
        )
    }

    private suspend fun abortIncoming(transferId: String, reason: String, result: Boolean = false) {
        val current = incoming.remove(transferId) ?: return
        try {
            current.sink.abort()
        } catch (error: IOException) {
            // Best effort: the pending item is dropped either way.
        }
        setState(
            TransferState.FAILED,
            transferId,
            current.name,
            TransferDirection.RECEIVE,
            current.received,
            current.size,
        )
        if (result) {
            link.send(
                filePacket(
                    FILE_RESULT,
                    jsonObjectOf(
                        "transfer_id" to stringValue(transferId),
                        "ok" to booleanValue(false),
                        "error" to stringValue(reason),
                    ),
                ),
            )
        } else {
            sendCancel(transferId, reason)
        }
    }

    private suspend fun sendReject(transferId: String?, reason: String) {
        if (transferId.isNullOrEmpty()) return
        link.send(
            filePacket(
                FILE_REJECT,
                jsonObjectOf(
                    "transfer_id" to stringValue(transferId),
                    "reason" to stringValue(reason),
                ),
            ),
        )
    }

    private suspend fun sendCancel(transferId: String?, reason: String) {
        if (transferId.isNullOrEmpty()) return
        try {
            link.send(
                filePacket(
                    FILE_CANCEL,
                    jsonObjectOf(
                        "transfer_id" to stringValue(transferId),
                        "reason" to stringValue(reason),
                    ),
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Best effort: the link may already be gone.
        }
    }

    // --- state ------------------------------------------------------------

    private fun setState(
        newState: TransferState,
        transferId: String,
        name: String,
        direction: TransferDirection,
        transferred: Long,
        total: Long,
    ) {
        state = newState
        val snapshot = TransferProgress(transferId, name, direction, transferred, total, newState)
        progress = snapshot
        onProgress?.invoke(snapshot)
    }

    private fun progressOrRaise(): TransferProgress =
        progress ?: throw TransferError("protocol_error", "transfer has no progress")

    private class Incoming(val sink: FileSink, val name: String, val size: Long) {
        var received: Long = 0
        val hasher: MessageDigest = MessageDigest.getInstance("SHA-256")
    }
}
