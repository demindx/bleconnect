package org.bleconnect.app.transfer

import org.bleconnect.app.protocol.Packet

// File-transfer types and ports. Mirrors the Python
// application/file_transfer_service.py and application/ports.py, but stays
// pure Kotlin: no Android framework imports, so the state machine runs in
// plain JVM unit tests.

enum class TransferDirection { SEND, RECEIVE }

enum class TransferState {
    IDLE,
    OFFERING,
    AWAITING_ACCEPT,
    SENDING,
    RECEIVING,
    VERIFYING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class TransferProgress(
    val transferId: String,
    val name: String,
    val direction: TransferDirection,
    val transferred: Long,
    val total: Long,
    val state: TransferState,
)

/** Transfer failure carrying a specification section 14 error code. */
class TransferError(val code: String, message: String? = null) : Exception(message ?: code)

/**
 * Pattern: Ports and Adapters
 * Where: transfer/TransferTypes.kt (this file)
 * Why: the file state machine must behave identically on both platforms and
 *      must be testable without Bluetooth or MediaStore; the link, source,
 *      and sink are small interfaces the Android adapters implement.
 * Rejected alternative: driving the state machine directly from
 *      BluetoothSocket and ContentResolver calls, which would make every
 *      state transition require a device to test.
 */
interface PacketLink {
    suspend fun send(packet: Packet)
    suspend fun receive(): Packet
    suspend fun close()

    /** True once the link is closed; used to decide whether it can be reused. */
    val isClosed: Boolean
        get() = false
}

interface FileSource {
    val name: String
    val size: Long

    /** Next chunk of at most [chunkSize] bytes, or null at the end. */
    suspend fun readChunk(chunkSize: Int): ByteArray?
}

interface FileSink {
    suspend fun write(data: ByteArray)
    suspend fun finish(sha256: String)
    suspend fun abort()
}

/**
 * Creates a sink for an incoming file.
 *
 * Throws [IllegalArgumentException] for an unacceptable file name and
 * [java.io.IOException] for storage failures; the state machine maps them to
 * the `invalid_name` and `storage_error` rejection reasons.
 */
interface FileSinkFactory {
    suspend fun create(name: String, size: Long): FileSink
}

const val DEFAULT_CHUNK_SIZE = 64 * 1024
const val DEFAULT_MAX_FILE_SIZE = 100L * 1024 * 1024
const val DEFAULT_ACCEPT_TIMEOUT_MS = 30_000L
const val DEFAULT_RESULT_TIMEOUT_MS = 30_000L
