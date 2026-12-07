package org.bleconnect.app.protocol

import com.google.gson.JsonObject
import java.io.DataInputStream
import java.nio.charset.CharacterCodingException

// Shared packet model and RFCOMM v2 framing. Mirrors src/bleconnect/protocol.py.

const val PROTOCOL_VERSION = 2
const val MAX_HEADER_SIZE = 64 * 1024
const val MAX_PAYLOAD_SIZE = 1024 * 1024

/**
 * One application message with an optional binary payload.
 *
 * [body] is a Gson [JsonObject] so parsed JSON keeps its member order and its
 * original number text when re-encoded.
 */
class Packet(
    val type: String,
    body: JsonObject = JsonObject(),
    payload: ByteArray = ByteArray(0),
    val id: String? = null,
) {
    val body: JsonObject = body
    val payload: ByteArray = payload.copyOf()

    init {
        if (type.isEmpty()) {
            throw ProtocolError("packet type must be a non-empty string")
        }
        if (id != null && id.isEmpty()) {
            throw ProtocolError("packet id must be a non-empty string")
        }
    }

    /** The RFCOMM v2 JSON header: version, type, body, then optional id. */
    fun header(): JsonObject = JsonObject().apply {
        addProperty("version", PROTOCOL_VERSION)
        addProperty("type", type)
        add("body", body)
        val packetId = id
        if (packetId != null) {
            addProperty("id", packetId)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Packet) return false
        return type == other.type &&
            body == other.body &&
            payload.contentEquals(other.payload) &&
            id == other.id
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + body.hashCode()
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + (id?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "Packet(type=$type, body=$body, payload=${payload.size} bytes, id=$id)"
}

/** Encode one RFCOMM v2 frame: header size, header, payload size, payload. */
fun encodePacket(packet: Packet): ByteArray {
    val headerBytes = ProtocolJson.encode(packet.header())
    if (headerBytes.isEmpty() || headerBytes.size > MAX_HEADER_SIZE) {
        throw ProtocolError("header size is outside the allowed range")
    }
    if (packet.payload.size > MAX_PAYLOAD_SIZE) {
        throw ProtocolError("payload size is outside the allowed range")
    }

    val out = ByteArray(4 + headerBytes.size + 4 + packet.payload.size)
    writeUInt32(out, 0, headerBytes.size.toLong())
    headerBytes.copyInto(out, 4)
    writeUInt32(out, 4 + headerBytes.size, packet.payload.size.toLong())
    packet.payload.copyInto(out, 8 + headerBytes.size)
    return out
}

/** Decode exactly one complete RFCOMM v2 frame. */
fun decodePacket(data: ByteArray): Packet {
    if (data.size < 8) {
        throw ProtocolError("frame is too short")
    }

    val headerSize = readUInt32(data, 0)
    if (headerSize == 0L || headerSize > MAX_HEADER_SIZE) {
        throw ProtocolError("invalid header size: $headerSize")
    }

    val headerEnd = (4 + headerSize).toInt()
    if (data.size < headerEnd + 4) {
        throw ProtocolError("frame is too short")
    }

    val payloadSize = readUInt32(data, headerEnd)
    if (payloadSize > MAX_PAYLOAD_SIZE) {
        throw ProtocolError("invalid payload size: $payloadSize")
    }

    val payloadStart = headerEnd + 4
    val payloadEnd = payloadStart + payloadSize
    if (data.size.toLong() != payloadEnd) {
        throw ProtocolError("frame has trailing or missing bytes")
    }

    return parsePacket(
        data.copyOfRange(4, headerEnd),
        data.copyOfRange(payloadStart, payloadEnd.toInt()),
    )
}

/** Read one RFCOMM v2 frame from a blocking stream; EOF raises IOException. */
fun readPacket(input: DataInputStream): Packet {
    val headerSize = input.readInt().toLong() and 0xFFFFFFFFL
    if (headerSize == 0L || headerSize > MAX_HEADER_SIZE) {
        throw ProtocolError("invalid header size: $headerSize")
    }

    val headerBytes = ByteArray(headerSize.toInt())
    input.readFully(headerBytes)

    val payloadSize = input.readInt().toLong() and 0xFFFFFFFFL
    if (payloadSize > MAX_PAYLOAD_SIZE) {
        throw ProtocolError("invalid payload size: $payloadSize")
    }

    val payload = ByteArray(payloadSize.toInt())
    input.readFully(payload)
    return parsePacket(headerBytes, payload)
}

private fun parsePacket(headerBytes: ByteArray, payload: ByteArray): Packet {
    val text = try {
        decodeUtf8Strict(headerBytes)
    } catch (e: CharacterCodingException) {
        throw ProtocolError("header is not valid UTF-8 JSON")
    }
    val header = ProtocolJson.parseOrNull(text)
        ?: throw ProtocolError("header is not valid UTF-8 JSON")
    if (header !is JsonObject) {
        throw ProtocolError("header must be a JSON object")
    }

    if (!ProtocolJson.isJsonInteger(header.get("version")) ||
        header.get("version").asJsonPrimitive.asString.toLongOrNull() != PROTOCOL_VERSION.toLong()
    ) {
        throw ProtocolError("unsupported protocol version")
    }

    val packetType = ProtocolJson.jsonString(header.get("type"))
    if (packetType == null || packetType.isEmpty()) {
        throw ProtocolError("packet type must be a non-empty string")
    }

    val bodyElement = header.get("body")
    val body = when {
        bodyElement == null -> JsonObject()
        bodyElement is JsonObject -> bodyElement
        else -> throw ProtocolError("packet body must be an object")
    }

    val idElement = header.get("id")
    val packetId = when {
        idElement == null || idElement.isJsonNull -> null
        else -> ProtocolJson.jsonString(idElement)
            ?.takeIf { it.isNotEmpty() }
            ?: throw ProtocolError("packet id must be a non-empty string")
    }

    return Packet(packetType, body, payload, packetId)
}

internal fun writeUInt32(target: ByteArray, offset: Int, value: Long) {
    target[offset] = ((value ushr 24) and 0xFF).toByte()
    target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    target[offset + 3] = (value and 0xFF).toByte()
}

internal fun readUInt32(data: ByteArray, offset: Int): Long =
    ((data[offset].toLong() and 0xFF) shl 24) or
        ((data[offset + 1].toLong() and 0xFF) shl 16) or
        ((data[offset + 2].toLong() and 0xFF) shl 8) or
        (data[offset + 3].toLong() and 0xFF)