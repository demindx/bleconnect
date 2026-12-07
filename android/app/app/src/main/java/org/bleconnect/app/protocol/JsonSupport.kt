package org.bleconnect.app.protocol

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

// Small helpers for building protocol message bodies with explicit JSON
// value types. Kept next to the wire codec because message bodies are part
// of the wire contract.

fun jsonObjectOf(vararg members: Pair<String, JsonElement>): JsonObject =
    JsonObject().apply {
        for ((key, value) in members) {
            add(key, value)
        }
    }

fun stringValue(value: String): JsonElement = JsonPrimitive(value)

fun longValue(value: Long): JsonElement = JsonPrimitive(value)

fun intValue(value: Int): JsonElement = JsonPrimitive(value)

fun booleanValue(value: Boolean): JsonElement = JsonPrimitive(value)

/** String member of a JSON value, or null when absent or not a string. */
fun jsonString(value: JsonElement?): String? = ProtocolJson.jsonString(value)

/**
 * Integer member of a JSON value, or null when absent or not an integer.
 * Out-of-range integers saturate to [Long.MAX_VALUE]/[Long.MIN_VALUE] so the
 * caller can apply its own limit checks, matching Python's arbitrary-precision
 * integers for the comparisons that matter (size limits).
 */
fun jsonInteger(value: JsonElement?): Long? {
    if (value == null || !value.isJsonPrimitive) return null
    val primitive = value.asJsonPrimitive
    if (!primitive.isNumber || primitive.isString) return null
    val text = primitive.asString
    if (!INT_TEXT.matches(text)) return null
    return text.toLongOrNull()
        ?: if (text.startsWith("-")) Long.MIN_VALUE else Long.MAX_VALUE
}

private val INT_TEXT = Regex("-?(0|[1-9][0-9]*)")

/**
 * One RFCOMM file message: validates the type like Python's
 * `messages.file_packet` helper.
 */
fun filePacket(type: String, body: JsonObject, payload: ByteArray = ByteArray(0)): Packet {
    if (type !in FILE_TYPES) {
        throw ProtocolError("not a file message type: $type")
    }
    return Packet(type, body, payload)
}
