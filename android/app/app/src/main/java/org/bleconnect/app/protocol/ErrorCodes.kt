package org.bleconnect.app.protocol

import com.google.gson.JsonElement

/*
Pattern: Single source of truth for the wire vocabulary
Where: protocol/ErrorCodes.kt (this file); used by
       transfer/FileTransferMachine.kt, session/ControlDispatcher.kt, and
       rfcomm/TransferController.kt
Why: specification 14 fixes nineteen codes that may appear on the wire, and
     9.3 requires every code received from a peer to be coerced into that
     vocabulary before it is used or forwarded - otherwise a newer peer could
     push free text or an unknown code back onto the wire. One mirrored set
     plus one coercion helper keeps all three entry points identical to the
     Python `coerce_error_code` reference.
Rejected alternative: checking strings ad hoc at each call site - the
     vocabulary would drift per site and an unknown code would eventually be
     forwarded.
 */

/** The nineteen wire error codes of specification 14 (14.1 and 14.2). */
val ERROR_CODES: Set<String> = setOf(
    // 14.1 transport and session codes
    "unsupported_version",
    "protocol_error",
    "timeout",
    "closed",
    // 14.2 file-transfer codes
    "busy",
    "file_too_large",
    "invalid_offer",
    "invalid_size",
    "invalid_name",
    "invalid_offset",
    "invalid_chunk",
    "empty_chunk",
    "size_mismatch",
    "hash_mismatch",
    "storage_error",
    "unknown_transfer",
    "rejected",
    "cancelled",
    "transfer_failed",
)

/** Codes after which the session cannot continue (specification 9.3/14.1). */
val SESSION_ENDING_ERROR_CODES: Set<String> = setOf(
    "protocol_error",
    "unsupported_version",
)

/** True when [value] is a wire error code from specification 14. */
fun isErrorCode(value: Any?): Boolean = value is String && value in ERROR_CODES

/**
 * Return [value] when it is a wire error code, otherwise [fallback].
 * Mirrors Python's `messages.coerce_error_code`; [fallback] must itself be a
 * wire code.
 *
 * Used for the `reason` of a rejection (fallback `rejected`) and the
 * `error` member of a `file_result` (fallback `transfer_failed`), per
 * specification 9.3.
 */
fun coerceErrorCode(value: String?, fallback: String): String {
    require(fallback in ERROR_CODES) { "fallback is not a wire error code: $fallback" }
    return if (value != null && value in ERROR_CODES) value else fallback
}

/**
 * Coerce the `code` member of an `error` message (specification 8.6 and 14).
 *
 * - A member that is not a string (missing, null, number, boolean, object)
 *   is a malformed message: it becomes `protocol_error`, which is
 *   session-ending and closes the link.
 * - A string outside the vocabulary means the peer is newer than this
 *   implementation: it becomes `transfer_failed`, which does not end the
 *   session - an unknown code must never close a working link.
 * - A known string passes through, and only `protocol_error` and
 *   `unsupported_version` close the link.
 */
fun coerceErrorCodeMember(value: JsonElement?): String {
    if (value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isString) {
        return "protocol_error"
    }
    val text = value.asJsonPrimitive.asString
    return if (text in ERROR_CODES) text else "transfer_failed"
}
