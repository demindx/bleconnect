package org.bleconnect.app.session

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionHelpersTest {

    @Test
    fun truncateUtf16SafeNeverSplitsSurrogatePair() {
        val emoji = "\uD83D\uDE80" // rocket emoji (2 UTF-16 code units)
        val input = "A${emoji}B" // length = 4: [A, high, low, B]

        assertEquals("", truncateUtf16Safe(input, 0))
        assertEquals("A", truncateUtf16Safe(input, 1))
        // Cutting at 2 would leave a dangling high surrogate; must step back to 1.
        assertEquals("A", truncateUtf16Safe(input, 2))
        assertEquals("A$emoji", truncateUtf16Safe(input, 3))
        assertEquals(input, truncateUtf16Safe(input, 4))
        assertEquals(input, truncateUtf16Safe(input, 10))
    }

    @Test
    fun jsonBooleanSafelyRejectsNonBooleanElements() {
        assertEquals(true, jsonBoolean(JsonPrimitive(true)))
        assertEquals(false, jsonBoolean(JsonPrimitive(false)))
        assertNull(jsonBoolean(null))
        assertNull(jsonBoolean(JsonNull.INSTANCE))
        assertNull(jsonBoolean(JsonPrimitive("true")))
        assertNull(jsonBoolean(JsonPrimitive(1)))
        assertNull(jsonBoolean(JsonObject()))
        assertNull(jsonBoolean(JsonArray()))
    }
}
