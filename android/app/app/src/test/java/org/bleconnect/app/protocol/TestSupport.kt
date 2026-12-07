package org.bleconnect.app.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.fail

/** Decode a hex string into bytes for wire-level expectations. */
fun hex(text: String): ByteArray {
    require(text.length % 2 == 0) { "hex text must have an even length" }
    return ByteArray(text.length / 2) { index ->
        text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}

/** Assert that [block] throws [ProtocolError], optionally with an exact message. */
fun assertProtocolError(expectedMessage: String? = null, block: () -> Unit) {
    try {
        block()
    } catch (error: ProtocolError) {
        if (expectedMessage != null) {
            assertEquals(expectedMessage, error.message)
        }
        return
    }
    fail("expected ProtocolError to be thrown")
}
