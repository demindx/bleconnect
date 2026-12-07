"""Every error code the implementation emits must come from spec section 14."""

import inspect
import re

import bleconnect.application.file_transfer_service as file_transfer_service
from bleconnect.messages import (
    ERROR_CODES,
    coerce_error_code,
    coerce_incoming_error_code,
    is_error_code,
)

_SOURCE = inspect.getsource(file_transfer_service)


def test_transfer_error_literals_are_wire_codes() -> None:
    emitted = set(
        re.findall(r'TransferError\(\s*"([a-z0-9_]+)"', _SOURCE, flags=re.DOTALL)
    )
    assert emitted, "expected at least one literal TransferError code"
    assert emitted <= ERROR_CODES, sorted(emitted - ERROR_CODES)


def test_reject_and_cancel_reasons_are_wire_codes() -> None:
    emitted = set(
        re.findall(
            r'(?:_send_reject|_send_cancel|_abort_incoming)\('
            r'\s*[^,]+,\s*"([a-z0-9_]+)"',
            _SOURCE,
        )
    )
    assert emitted, "expected at least one literal reason code"
    assert emitted <= ERROR_CODES, sorted(emitted - ERROR_CODES)


def test_coerce_error_code_replaces_free_text() -> None:
    assert coerce_error_code("hash_mismatch", "transfer_failed") == "hash_mismatch"
    assert coerce_error_code("disk exploded", "transfer_failed") == "transfer_failed"
    assert coerce_error_code(None, "rejected") == "rejected"
    assert coerce_error_code(True, "cancelled") == "cancelled"
    assert is_error_code("timeout") is True
    assert is_error_code("because reasons") is False


def test_coerce_error_code_rejects_an_invalid_fallback() -> None:
    try:
        coerce_error_code("busy", "not_a_code")
    except ValueError:
        return
    raise AssertionError("an invalid fallback was accepted")


def test_error_codes_match_the_specification_groups() -> None:
    # docs/spec.md 14.1 transport and session codes.
    assert {"unsupported_version", "protocol_error", "timeout", "closed"} <= ERROR_CODES
    # docs/spec.md 14.2 file-transfer codes.
    assert {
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
    } <= ERROR_CODES


def test_incoming_error_code_coercion_split() -> None:
    # Known codes pass through, ending or not.
    assert coerce_incoming_error_code("hash_mismatch") == "hash_mismatch"
    assert coerce_incoming_error_code("busy") == "busy"
    assert coerce_incoming_error_code("protocol_error") == "protocol_error"
    # Non-string codes are malformed: protocol_error (session-ending).
    for bad in (5, None, True, 1.5, ["code"]):
        assert coerce_incoming_error_code(bad) == "protocol_error", bad
    # Unknown strings come from a newer peer: transfer_failed (never ends).
    assert coerce_incoming_error_code("made_up_code") == "transfer_failed"
    assert coerce_incoming_error_code("") == "transfer_failed"
    # Both fallbacks are codes of the spec 14 vocabulary.
    assert "transfer_failed" in ERROR_CODES
    assert "protocol_error" in ERROR_CODES
