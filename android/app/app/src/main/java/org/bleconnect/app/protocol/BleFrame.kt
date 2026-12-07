package org.bleconnect.app.protocol

import com.google.gson.JsonObject
import java.nio.charset.CharacterCodingException

// BLE GATT frame format, chunking, and reassembly.
// Mirrors src/bleconnect/ble_protocol.py.

const val BLE_SERVICE_UUID = "d37b4a31-8e74-4f36-9a01-7d3a8f7c2b10"
const val BLE_INFO_CHARACTERISTIC_UUID = "d37b4a32-8e74-4f36-9a01-7d3a8f7c2b10"
const val BLE_CONTROL_CHARACTERISTIC_UUID = "d37b4a33-8e74-4f36-9a01-7d3a8f7c2b10"
const val BLE_CLIPBOARD_CHARACTERISTIC_UUID = "d37b4a34-8e74-4f36-9a01-7d3a8f7c2b10"
const val RFCOMM_SERVICE_UUID = "d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10"

const val BLE_FRAME_VERSION = 1
const val FRAME_TYPE_CONTROL = 1
const val FRAME_TYPE_CLIPBOARD = 2
const val HEADER_SIZE = 10
const val MAX_CHUNK_PAYLOAD = 512
const val MAX_CONTROL_BYTES = 4 * 1024
const val MAX_CLIPBOARD_BYTES = 64 * 1024
const val DEFAULT_MTU = 23

/**
 * One value written to or notified from a GATT characteristic.
 *
 * Immutable; [payload] is copied on construction so frames can be shared
 * between the GATT callback thread and the assembler safely.
 */
class BleFrame(
    val frameType: Int,
    val messageId: Long,
    val chunkIndex: Int,
    val chunkCount: Int,
    payload: ByteArray = ByteArray(0),
) {
    val payload: ByteArray = payload.copyOf()

    init {
        if (frameType != FRAME_TYPE_CONTROL && frameType != FRAME_TYPE_CLIPBOARD) {
            throw ProtocolError("unsupported BLE frame type")
        }
        if (messageId !in 0L..0xFFFFFFFFL) {
            throw ProtocolError("message_id is outside uint32")
        }
        if (chunkIndex !in 0..0xFFFF) {
            throw ProtocolError("chunk_index is outside uint16")
        }
        if (chunkCount !in 1..0xFFFF) {
            throw ProtocolError("chunk_count is outside uint16")
        }
        if (chunkIndex >= chunkCount) {
            throw ProtocolError("chunk_index must be below chunk_count")
        }
        if (this.payload.size > MAX_CHUNK_PAYLOAD) {
            throw ProtocolError("frame payload is too large")
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BleFrame) return false
        return frameType == other.frameType &&
            messageId == other.messageId &&
            chunkIndex == other.chunkIndex &&
            chunkCount == other.chunkCount &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = frameType
        result = 31 * result + messageId.hashCode()
        result = 31 * result + chunkIndex
        result = 31 * result + chunkCount
        result = 31 * result + payload.contentHashCode()
        return result
    }

    override fun toString(): String =
        "BleFrame(frameType=$frameType, messageId=$messageId, " +
            "chunkIndex=$chunkIndex, chunkCount=$chunkCount, " +
            "payload=${payload.size} bytes)"
}

/** Encode one complete BLE characteristic value. */
fun encodeFrame(frame: BleFrame): ByteArray {
    val out = ByteArray(HEADER_SIZE + frame.payload.size)
    out[0] = BLE_FRAME_VERSION.toByte()
    out[1] = frame.frameType.toByte()
    writeUInt32(out, 2, frame.messageId.toLong())
    out[6] = ((frame.chunkIndex ushr 8) and 0xFF).toByte()
    out[7] = (frame.chunkIndex and 0xFF).toByte()
    out[8] = ((frame.chunkCount ushr 8) and 0xFF).toByte()
    out[9] = (frame.chunkCount and 0xFF).toByte()
    frame.payload.copyInto(out, HEADER_SIZE)
    return out
}

/** Decode one complete BLE characteristic value. */
fun decodeFrame(data: ByteArray): BleFrame {
    if (data.size < HEADER_SIZE) {
        throw ProtocolError("BLE frame is too short")
    }
    if ((data[0].toInt() and 0xFF) != BLE_FRAME_VERSION) {
        throw ProtocolError("unsupported BLE frame version")
    }
    if (data.size - HEADER_SIZE > MAX_CHUNK_PAYLOAD) {
        throw ProtocolError("BLE frame payload is too large")
    }

    return BleFrame(
        frameType = data[1].toInt() and 0xFF,
        messageId = readUInt32(data, 2),
        chunkIndex = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF),
        chunkCount = ((data[8].toInt() and 0xFF) shl 8) or (data[9].toInt() and 0xFF),
        payload = data.copyOfRange(HEADER_SIZE, data.size),
    )
}

/** Return the payload size that fits one ATT write for the given MTU. */
fun chunkSizeForMtu(mtu: Int): Int = maxOf(1, minOf(MAX_CHUNK_PAYLOAD, mtu - 3 - HEADER_SIZE))

/** Split a control or clipboard packet into BLE frames. */
fun encodePacketChunks(packet: Packet, messageId: Long, mtu: Int): List<BleFrame> {
    if (packet.payload.isNotEmpty()) {
        throw ProtocolError("BLE framing does not carry binary payloads")
    }

    val (frameType, data) = if (packet.type == CLIPBOARD) {
        val text = ProtocolJson.jsonString(packet.body.get("text"))
            ?: throw ProtocolError("clipboard packet must contain text")
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_CLIPBOARD_BYTES) {
            throw ProtocolError("clipboard text is too large")
        }
        FRAME_TYPE_CLIPBOARD to bytes
    } else {
        if (packet.type !in CONTROL_TYPES) {
            throw ProtocolError("unsupported BLE message type: ${packet.type}")
        }
        val control = JsonObject().apply {
            addProperty("type", packet.type)
            add("body", packet.body)
        }
        val bytes = ProtocolJson.encode(control)
        if (bytes.size > MAX_CONTROL_BYTES) {
            throw ProtocolError("control packet is too large")
        }
        FRAME_TYPE_CONTROL to bytes
    }

    val chunkSize = chunkSizeForMtu(mtu)
    val chunks = ArrayList<ByteArray>()
    var index = 0
    while (index < data.size) {
        val end = minOf(index + chunkSize, data.size)
        chunks.add(data.copyOfRange(index, end))
        index = end
    }
    if (chunks.isEmpty()) {
        chunks.add(ByteArray(0))
    }
    if (chunks.size > 0xFFFF) {
        throw ProtocolError("message needs too many BLE chunks")
    }

    return chunks.mapIndexed { position, chunk ->
        BleFrame(frameType, messageId, position, chunks.size, chunk)
    }
}

private class PendingMessage(
    val frameType: Int,
    val chunkCount: Int,
    val startedAt: Double,
) {
    val parts = LinkedHashMap<Int, ByteArray>()
}

/**
 * Reassemble BLE frames into packets and suppress duplicate messages.
 *
 * Limits mirror the specification: 10 second reassembly timeout, at most 4
 * concurrent pending messages (the oldest is dropped), and a 60 second
 * duplicate `message_id` suppression window.
 */
class MessageAssembler @JvmOverloads constructor(
    private val timeout: Double = 10.0,
    private val maxPending: Int = 4,
    private val dedupeWindow: Double = 60.0,
    private val clock: () -> Double = { System.nanoTime() / 1_000_000_000.0 },
) {
    private val pending = LinkedHashMap<Long, PendingMessage>()
    private val completed = LinkedHashMap<Long, Double>()

    init {
        if (timeout <= 0 || maxPending <= 0 || dedupeWindow < 0) {
            throw IllegalArgumentException("assembler limits must be positive")
        }
    }

    val pendingCount: Int
        get() = pending.size

    /** Add one frame and return a packet once all chunks are present. */
    fun add(frame: BleFrame): Packet? {
        val now = clock()
        pruneCompleted(now)

        if (frame.messageId in completed) {
            return null
        }

        var message = pending[frame.messageId]
        if (message == null) {
            if (pending.size >= maxPending) {
                val oldestId = pending.entries
                    .minByOrNull { it.value.startedAt }
                    ?.key
                if (oldestId != null) {
                    pending.remove(oldestId)
                }
            }
            message = PendingMessage(frame.frameType, frame.chunkCount, now)
            pending[frame.messageId] = message
        } else if (message.frameType != frame.frameType || message.chunkCount != frame.chunkCount) {
            pending.remove(frame.messageId)
            throw ProtocolError("inconsistent BLE chunk metadata")
        }

        message.parts[frame.chunkIndex] = frame.payload
        if (message.parts.size != message.chunkCount) {
            return null
        }

        var totalSize = 0
        for (position in 0 until message.chunkCount) {
            totalSize += message.parts[position]?.size ?: 0
        }
        val data = ByteArray(totalSize)
        var offset = 0
        for (position in 0 until message.chunkCount) {
            val part = message.parts[position]
                ?: throw ProtocolError("BLE message is missing a chunk")
            part.copyInto(data, offset)
            offset += part.size
        }

        pending.remove(frame.messageId)
        completed[frame.messageId] = now
        return decodeMessage(frame.frameType, data)
    }

    /** Drop incomplete messages older than the timeout; returns how many. */
    fun expire(now: Double? = null): Int {
        val current = now ?: clock()
        val expired = pending.entries
            .filter { current - it.value.startedAt > timeout }
            .map { it.key }
        for (messageId in expired) {
            pending.remove(messageId)
        }
        pruneCompleted(current)
        return expired.size
    }

    private fun pruneCompleted(now: Double) {
        if (dedupeWindow == 0.0) {
            completed.clear()
            return
        }
        val stale = completed.entries
            .filter { now - it.value > dedupeWindow }
            .map { it.key }
        for (messageId in stale) {
            completed.remove(messageId)
        }
    }
}

private fun decodeMessage(frameType: Int, data: ByteArray): Packet {
    if (frameType == FRAME_TYPE_CLIPBOARD) {
        val text = try {
            decodeUtf8Strict(data)
        } catch (e: CharacterCodingException) {
            throw ProtocolError("clipboard payload is not valid UTF-8")
        }
        return Packet(CLIPBOARD, JsonObject().apply { addProperty("text", text) })
    }

    if (frameType == FRAME_TYPE_CONTROL) {
        val text = try {
            decodeUtf8Strict(data)
        } catch (e: CharacterCodingException) {
            throw ProtocolError("control payload is not valid UTF-8 JSON")
        }
        val message = ProtocolJson.parseOrNull(text)
            ?: throw ProtocolError("control payload is not valid UTF-8 JSON")
        if (message !is JsonObject) {
            throw ProtocolError("control payload must be a JSON object")
        }
        val packetType = ProtocolJson.jsonString(message.get("type"))
        if (packetType == null || packetType !in CONTROL_TYPES) {
            throw ProtocolError("unsupported control message type")
        }
        val bodyElement = message.get("body")
        val body = when {
            bodyElement == null -> JsonObject()
            bodyElement is JsonObject -> bodyElement
            else -> throw ProtocolError("control message body must be an object")
        }
        return Packet(packetType, body)
    }

    throw ProtocolError("unsupported BLE frame type")
}
