package org.bleconnect.app.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClipboardPolicyTest {
    @Test
    fun emptyTextIsNothingToSend() {
        assertEquals(
            ClipboardSendOutcome.NOTHING_TO_SEND,
            evaluateClipboardSend(null, sensitive = false, enabled = true, connected = true),
        )
        assertEquals(
            ClipboardSendOutcome.NOTHING_TO_SEND,
            evaluateClipboardSend("", sensitive = false, enabled = true, connected = true),
        )
        assertEquals(
            ClipboardSendOutcome.NOTHING_TO_SEND,
            evaluateClipboardSend("\n", sensitive = false, enabled = true, connected = true),
        )
        assertEquals(
            ClipboardSendOutcome.NOTHING_TO_SEND,
            evaluateClipboardSend("  \t\r\n", sensitive = false, enabled = true, connected = true),
        )
    }

    @Test
    fun sensitiveTextIsNeverSent() {
        assertEquals(
            ClipboardSendOutcome.SENSITIVE_SKIPPED,
            evaluateClipboardSend("secret", sensitive = true, enabled = true, connected = true),
        )
        // Privacy wins over every other rule.
        assertEquals(
            ClipboardSendOutcome.SENSITIVE_SKIPPED,
            evaluateClipboardSend("x".repeat(70_000), sensitive = true, enabled = false, connected = false),
        )
    }

    @Test
    fun oversizedTextIsReported() {
        val exactly = "a".repeat(64 * 1024)
        assertNull(evaluateClipboardSend(exactly, sensitive = false, enabled = true, connected = true))
        assertEquals(
            ClipboardSendOutcome.TOO_LARGE,
            evaluateClipboardSend(exactly + "a", sensitive = false, enabled = true, connected = true),
        )
        // The limit is UTF-8 bytes, not characters.
        val multiByte = "é".repeat(40_000) // 80_000 UTF-8 bytes
        assertEquals(
            ClipboardSendOutcome.TOO_LARGE,
            evaluateClipboardSend(multiByte, sensitive = false, enabled = true, connected = true),
        )
    }

    @Test
    fun pausedSyncIsReported() {
        assertEquals(
            ClipboardSendOutcome.PAUSED,
            evaluateClipboardSend("hello", sensitive = false, enabled = false, connected = true),
        )
    }

    @Test
    fun disconnectedPeerIsReported() {
        assertEquals(
            ClipboardSendOutcome.NOT_CONNECTED,
            evaluateClipboardSend("hello", sensitive = false, enabled = true, connected = false),
        )
    }

    @Test
    fun eligibleTextReturnsNull() {
        assertNull(
            evaluateClipboardSend("hello", sensitive = false, enabled = true, connected = true),
        )
    }
}
