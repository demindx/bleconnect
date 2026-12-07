package org.bleconnect.app.transfer

import org.bleconnect.app.protocol.MAX_CLIPBOARD_BYTES

/**
 * Outcome of the "Send clipboard" button.
 *
 * The rules come from specification sections 4.3 and 10.1: empty text is
 * ignored, text over 64 KiB UTF-8 is ignored and reported, sensitive text is
 * never sent, paused synchronization sends nothing, and a link must be up.
 * [SENT] is never returned by [evaluateClipboardSend]; it is reported by the
 * session after it accepted an eligible text for transmission.
 */
/*
Pattern: Strategy (policy as a pure function)
Where: transfer/ClipboardPolicy.kt (this file); applied by
       session/SessionController.sendClipboard
Why: the four clipboard rules of specification 4.3/10.1 are pure predicates
     over the snapshot and the session state; keeping them in one free
     function makes every outcome (empty, sensitive, too large, paused,
     disconnected) unit testable without a ClipboardManager or a GATT link,
     and the UI can only ever see the resulting enum.
Rejected alternative: evaluating the rules inside SessionController - the
     outcomes would need a device to test and would drift from the
     specification wording.
 */
enum class ClipboardSendOutcome {
    SENT,
    NOTHING_TO_SEND,
    SENSITIVE_SKIPPED,
    TOO_LARGE,
    PAUSED,
    NOT_CONNECTED,
}

fun evaluateClipboardSend(
    text: String?,
    sensitive: Boolean,
    enabled: Boolean,
    connected: Boolean,
): ClipboardSendOutcome? {
    if (text.isNullOrEmpty()) return ClipboardSendOutcome.NOTHING_TO_SEND
    if (sensitive) return ClipboardSendOutcome.SENSITIVE_SKIPPED
    if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_BYTES) {
        return ClipboardSendOutcome.TOO_LARGE
    }
    if (!enabled) return ClipboardSendOutcome.PAUSED
    if (!connected) return ClipboardSendOutcome.NOT_CONNECTED
    return null
}
