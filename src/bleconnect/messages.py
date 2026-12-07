"""Shared message type names and packet helpers."""

from __future__ import annotations

from typing import Any

from .protocol import Packet

CLIPBOARD = "clipboard"
HELLO = "hello"
HELLO_ACK = "hello_ack"
PING = "ping"
PONG = "pong"
FIND_PHONE = "find_phone"
FIND_PHONE_STOP = "find_phone_stop"
FILE_INCOMING = "file_incoming"
ERROR = "error"

FILE_OFFER = "file_offer"
FILE_ACCEPT = "file_accept"
FILE_REJECT = "file_reject"
FILE_CHUNK = "file_chunk"
FILE_COMPLETE = "file_complete"
FILE_RESULT = "file_result"
FILE_CANCEL = "file_cancel"

CONTROL_TYPES = frozenset(
    {
        HELLO,
        HELLO_ACK,
        PING,
        PONG,
        FIND_PHONE,
        FIND_PHONE_STOP,
        FILE_INCOMING,
        ERROR,
    }
)

FILE_TYPES = frozenset(
    {
        FILE_OFFER,
        FILE_ACCEPT,
        FILE_REJECT,
        FILE_CHUNK,
        FILE_COMPLETE,
        FILE_RESULT,
        FILE_CANCEL,
    }
)

# The wire codes from docs/spec.md section 14. `reason` and `error` members
# always carry one of these; free-form text belongs only to `error.message`.
ERROR_CODES = frozenset(
    {
        # 14.1 transport and session codes
        "unsupported_version",
        "protocol_error",
        "timeout",
        "closed",
        # 14.2 file-transfer codes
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
    }
)


def is_error_code(value: object) -> bool:
    """Return True when value is a wire error code from section 14."""
    return isinstance(value, str) and value in ERROR_CODES


def pong_body(ping_body: object) -> dict[str, object]:
    """Return the pong body echoing ts when the ping's ts is an integer.

    A missing or non-integer ts yields a pong without ts; that is never an
    error and must not close the link (spec 8.6).
    """
    if not isinstance(ping_body, dict):
        return {}
    ts = ping_body.get("ts")
    if not isinstance(ts, int) or isinstance(ts, bool):
        return {}
    return {"ts": ts}


def coerce_error_code(value: object, fallback: str) -> str:
    """Return value when it is a wire error code, otherwise the fallback."""
    if fallback not in ERROR_CODES:
        raise ValueError(f"fallback is not a wire error code: {fallback}")
    return value if is_error_code(value) else fallback


def coerce_incoming_error_code(value: object) -> str:
    """Map a received `error.code` onto the vocabulary of spec 14.

    A non-string code is a malformed message and becomes `protocol_error`
    (session-ending, the link closes). A string that is not in the vocabulary
    comes from a newer peer and becomes `transfer_failed`, which never ends
    the session: an unknown code must not close a working link.
    """
    if not isinstance(value, str):
        return "protocol_error"
    return coerce_error_code(value, "transfer_failed")


def clipboard_packet(text: str) -> Packet:
    return Packet(CLIPBOARD, {"text": text})


def control_packet(packet_type: str, body: dict[str, Any] | None = None) -> Packet:
    if packet_type not in CONTROL_TYPES:
        raise ValueError(f"not a control message type: {packet_type}")
    return Packet(packet_type, body or {})


def file_packet(
    packet_type: str, body: dict[str, Any], payload: bytes = b""
) -> Packet:
    if packet_type not in FILE_TYPES:
        raise ValueError(f"not a file message type: {packet_type}")
    return Packet(packet_type, body, payload)


def is_control(packet_type: str) -> bool:
    return packet_type in CONTROL_TYPES


def is_file(packet_type: str) -> bool:
    return packet_type in FILE_TYPES
