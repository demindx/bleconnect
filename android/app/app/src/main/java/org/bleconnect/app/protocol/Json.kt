package org.bleconnect.app.protocol

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import com.google.gson.internal.bind.TypeAdapters
import java.io.StringReader
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/*
Pattern: Adapter (JSON library selection)
Where: protocol/Json.kt (this file)
Why: The wire contract requires byte-for-byte identity with Python's
     json.dumps(..., ensure_ascii=False, separators=(",", ":")). Gson is
     configured with HTML escaping disabled and null serialization enabled so
     its output matches Python's escaping exactly: short escapes for
     \b \f \n \r \t, \u00xx for other control characters, raw UTF-8 for
     non-ASCII text, and no escaping of < > &. Its tree model keeps parsed
     numbers as their original text (LazilyParsedNumber), so decoding a golden
     vector and re-encoding it reproduces the same bytes. Gson runs on a plain
     JVM, so the protocol layer stays unit testable without a device.
Rejected alternative: org.json - its Android classes are stubs in local unit
     tests and throw "Method ... not mocked". kotlinx.serialization - its
     default control-character escaping and number formatting differ from
     Python's json module and would require custom serializers to reproduce the
     byte-exact golden vectors.
*/

/** Strict UTF-8 decode; throws [CharacterCodingException] on invalid input. */
fun decodeUtf8Strict(data: ByteArray): String =
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(data))
        .toString()

internal object ProtocolJson {
    private val gson = GsonBuilder()
        .disableHtmlEscaping()
        .serializeNulls()
        .create()

    private val integerText = Regex("-?(0|[1-9][0-9]*)")

    /**
     * Encode a JSON tree exactly like Python's compact `json.dumps` with
     * `ensure_ascii=False` (no spaces, raw UTF-8 for non-ASCII characters).
     */
    fun encode(element: JsonElement): ByteArray {
        val out = StringWriter()
        val writer = JsonWriter(out)
        writer.setHtmlSafe(false)
        writer.setSerializeNulls(true)
        try {
            gson.toJson(element, JsonElement::class.java, writer)
            writer.flush()
        } catch (e: IllegalArgumentException) {
            throw ProtocolError("packet is not JSON serializable")
        }
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * Parse one strict JSON document like Python's `json.loads`: no lenient
     * extensions (unquoted names, single quotes, comments, NaN literals) and
     * no trailing data after the document. Returns null when the text is not
     * valid JSON.
     */
    fun parseOrNull(text: String): JsonElement? = try {
        val reader = JsonReader(StringReader(text))
        reader.setLenient(false)
        val element = TypeAdapters.JSON_ELEMENT.read(reader)
        if (reader.peek() == JsonToken.END_DOCUMENT) element else null
    } catch (e: Exception) {
        null
    }

    /** True when the primitive is a JSON integer, excluding booleans. */
    fun isJsonInteger(value: JsonElement?): Boolean {
        if (value == null || !value.isJsonPrimitive) return false
        val primitive = value.asJsonPrimitive
        if (!primitive.isNumber || primitive.isString) return false
        return integerText.matches(primitive.asString)
    }

    fun jsonString(value: JsonElement?): String? {
        if (value == null || !value.isJsonPrimitive) return null
        val primitive = value.asJsonPrimitive
        return if (primitive.isString) primitive.asString else null
    }
}
