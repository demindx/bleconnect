"""Generate the golden wire vectors shared by Python and Kotlin.

Regenerate the checked-in files with:

    uv run python protocol/generate_vectors.py

Regeneration must be byte-identical: cases carry no timestamps, no random
values, and a stable key order. ``tests/test_protocol_vectors.py`` fails when
a checked-in vector file differs from this script's output.

Expected values come from the Python reference implementation; the cases that
mirror `docs/spec.md` section 8/9 examples are written as literals in this
script so a change in framing behavior shows up as a test failure.
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from bleconnect.ble_protocol import (
    FRAME_TYPE_CLIPBOARD,
    FRAME_TYPE_CONTROL,
    BleFrame,
    encode_frame,
    encode_packet_chunks,
)
from bleconnect.protocol import Packet, encode_packet

VECTORS_DIR = Path(__file__).resolve().parent / "vectors"
BLE_FILENAME = "ble_frames.json"
RFCOMM_FILENAME = "rfcomm_packets.json"
FILE_NAME_FILENAME = "file_names.json"

FORMAT_VERSION = 1

# Spec 19.2 control payload, byte for byte.
FIND_PHONE_JSON = b'{"type":"find_phone","body":{"duration_s":30,"volume":1.0}}'
CLIPBOARD_400 = "0123456789" * 40
CLIPBOARD_21 = "abcdefghijklmnopqrstu"
CLIPBOARD_16 = "abcdefghijklmnop"
TRANSFER_ID = "8e4b7c1e-6f11-4f6e-9f3a-1c2d3e4f5a6b"
# Free-form text is only legal in `error.message` (spec 9.3); this value pins
# the escaping of quotes, tab, newline, backslash, and a control character.
ERROR_MESSAGE = 'bad "name"\twith \x01 control\nand\\slash'


def hex_bytes(data: bytes) -> str:
    """Render bytes as the lowercase ``hex:0102`` vector encoding."""
    return "hex:" + data.hex()


def frame_obj(frame: BleFrame) -> dict[str, Any]:
    """Render a frame as the vector JSON representation."""
    return {
        "frame_type": frame.frame_type,
        "message_id": frame.message_id,
        "chunk_index": frame.chunk_index,
        "chunk_count": frame.chunk_count,
        "payload": hex_bytes(frame.payload),
    }


def packet_obj(packet: Packet) -> dict[str, Any]:
    """Render a packet as the vector JSON representation."""
    return {
        "type": packet.type,
        "body": packet.body,
        "payload": hex_bytes(packet.payload),
        "id": packet.id,
    }


def case(
    name: str,
    description: str,
    kind: str,
    inputs: dict[str, Any],
    expected: dict[str, Any],
) -> dict[str, Any]:
    return {
        "name": name,
        "description": description,
        "kind": kind,
        "inputs": inputs,
        "expected": expected,
    }


def _error_expected() -> dict[str, Any]:
    return {"error": "ProtocolError"}


def _ble_cases() -> list[dict[str, Any]]:
    header_frame = BleFrame(FRAME_TYPE_CLIPBOARD, 0x01020304, 5, 6, b"hi")
    spec_clipboard_header = bytes.fromhex("01020000000700000001")
    spec_control_header = bytes.fromhex("01010000000800000001")

    hello_packet = Packet(
        "hello",
        {
            "protocol": 1,
            "app_version": "0.1.0",
            "device_name": "Ünï",
            "capabilities": ["clipboard", "file"],
        },
    )
    clipboard_400 = Packet("clipboard", {"text": CLIPBOARD_400})
    clipboard_21 = Packet("clipboard", {"text": CLIPBOARD_21})
    clipboard_16 = Packet("clipboard", {"text": CLIPBOARD_16})
    find_phone_packet = Packet("find_phone", {"duration_s": 30, "volume": 1.0})

    hello_frames = encode_packet_chunks(hello_packet, 9, 517)
    frames_400_mtu100 = encode_packet_chunks(clipboard_400, 42, 100)
    frames_400_mtu113 = encode_packet_chunks(clipboard_400, 43, 113)
    frames_21 = encode_packet_chunks(clipboard_21, 5, 23)
    frames_16 = encode_packet_chunks(clipboard_16, 6, 23)
    control_frames = encode_packet_chunks(find_phone_packet, 11, 23)
    missing_frames = encode_packet_chunks(clipboard_21, 7, 23)

    return [
        case(
            "ble_header_layout_byte_order",
            "10-byte header with every field non-zero; multi-byte integers are big-endian (spec 8.4).",
            "ble_encode_frame",
            {"frame": frame_obj(header_frame)},
            {"frame": "hex:010201020304000500066869"},
        ),
        case(
            "ble_spec_example_clipboard_header",
            "Spec 19.1 single-chunk clipboard header for message_id 7 with an empty payload.",
            "ble_encode_frame",
            {
                "frame": frame_obj(
                    BleFrame(FRAME_TYPE_CLIPBOARD, 7, 0, 1, b"")
                )
            },
            {"frame": hex_bytes(spec_clipboard_header)},
        ),
        case(
            "ble_spec_example_control_header",
            "Spec 19.2 control header plus the exact find_phone JSON payload (spec 8.6).",
            "ble_encode_frame",
            {
                "frame": frame_obj(
                    BleFrame(FRAME_TYPE_CONTROL, 8, 0, 1, FIND_PHONE_JSON)
                )
            },
            {"frame": hex_bytes(spec_control_header + FIND_PHONE_JSON)},
        ),
        case(
            "ble_decode_frame_fields",
            "Decoding reads version, type, message_id, chunk_index, and chunk_count from fixed offsets (spec 8.4).",
            "ble_decode_frame",
            {"hex": "hex:0101deadbeef000100037b7d"},
            {
                "frame": {
                    "frame_type": 1,
                    "message_id": 0xDEADBEEF,
                    "chunk_index": 1,
                    "chunk_count": 3,
                    "payload": "hex:7b7d",
                }
            },
        ),
        case(
            "ble_chunk_size_mtu_23",
            "MTU 23 (also the unknown-MTU default) fits a 10-byte payload: 23 - 3 - 10 (spec 8.5).",
            "ble_chunk_size",
            {"mtu": 23},
            {"chunk_size": 10},
        ),
        case(
            "ble_chunk_size_mtu_100",
            "Chunk payload for MTU 100 is min(512, 100 - 3 - 10) = 87 bytes (spec 8.5).",
            "ble_chunk_size",
            {"mtu": 100},
            {"chunk_size": 87},
        ),
        case(
            "ble_chunk_size_mtu_517",
            "Chunk payload for the target MTU 517 is min(512, 517 - 3 - 10) = 504 bytes (spec 8.5).",
            "ble_chunk_size",
            {"mtu": 517},
            {"chunk_size": 504},
        ),
        case(
            "ble_chunk_size_capped_at_512",
            "Chunk payload never exceeds the 512-byte cap regardless of MTU (spec 8.5).",
            "ble_chunk_size",
            {"mtu": 1000},
            {"chunk_size": 512},
        ),
        case(
            "ble_control_json_compact_raw_utf8",
            "Control JSON uses compact separators without spaces and raw UTF-8 for non-ASCII text (spec 8.6).",
            "ble_encode_chunks",
            {
                "packet": packet_obj(hello_packet),
                "message_id": 9,
                "mtu": 517,
            },
            {"frames": [hex_bytes(encode_frame(f)) for f in hello_frames]},
        ),
        case(
            "ble_clipboard_chunks_mtu_100",
            "400-byte clipboard text split into 87-byte chunks at MTU 100: five frames, last one 52 bytes (spec 8.5).",
            "ble_encode_chunks",
            {
                "packet": packet_obj(clipboard_400),
                "message_id": 42,
                "mtu": 100,
            },
            {"frames": [hex_bytes(encode_frame(f)) for f in frames_400_mtu100]},
        ),
        case(
            "ble_clipboard_spec_chunk_count_example",
            "Spec 8.5 example: 400-byte text with a 100-byte chunk payload (MTU 113) uses chunk_count = 4.",
            "ble_encode_chunks",
            {
                "packet": packet_obj(clipboard_400),
                "message_id": 43,
                "mtu": 113,
            },
            {"frames": [hex_bytes(encode_frame(f)) for f in frames_400_mtu113]},
        ),
        case(
            "ble_reassemble_clipboard_multi_chunk",
            "Three clipboard chunks reassemble in order into one clipboard packet; earlier frames yield nothing (spec 8.7).",
            "ble_reassemble",
            {"frames": [hex_bytes(encode_frame(f)) for f in frames_21]},
            {"results": [None, None, packet_obj(clipboard_21)]},
        ),
        case(
            "ble_reassemble_control_multi_chunk",
            "A find_phone control message split across six frames reassembles into the control packet (spec 8.7).",
            "ble_reassemble",
            {"frames": [hex_bytes(encode_frame(f)) for f in control_frames]},
            {
                "results": [None] * 5 + [packet_obj(find_phone_packet)],
            },
        ),
        case(
            "ble_duplicate_message_id_ignored",
            "Replaying the frames of a completed message_id yields no further packet (spec 8.5).",
            "ble_reassemble",
            {
                "frames": [
                    hex_bytes(encode_frame(f)) for f in frames_16 + frames_16
                ]
            },
            {"results": [None, packet_obj(clipboard_16), None, None]},
        ),
        case(
            "ble_missing_chunk_never_completes",
            "Chunk 1 never arrives: feeding three frames with only two distinct indexes must not complete the message (spec 8.7).",
            "ble_reassemble",
            {
                "frames": [
                    hex_bytes(encode_frame(missing_frames[0])),
                    hex_bytes(encode_frame(missing_frames[2])),
                    hex_bytes(encode_frame(missing_frames[2])),
                ]
            },
            {"results": [None, None, None]},
        ),
        case(
            "ble_frame_too_short",
            "A value shorter than the 10-byte header is rejected (spec 8.4).",
            "ble_decode_error",
            {"hex": "hex:0102000000070000"},
            _error_expected(),
        ),
        case(
            "ble_unknown_frame_version",
            "Frame version 2 is unknown and the frame is dropped with an error (spec 8.4).",
            "ble_decode_error",
            {"hex": "hex:020100000007000000016869"},
            _error_expected(),
        ),
        case(
            "ble_unknown_frame_type",
            "Frame type 9 is unknown and the frame is dropped with an error (spec 8.4).",
            "ble_decode_error",
            {"hex": "hex:010900000007000000016869"},
            _error_expected(),
        ),
        case(
            "ble_payload_over_chunk_limit",
            "A 513-byte payload exceeds the 512-byte chunk payload limit (spec 8.5).",
            "ble_decode_error",
            {"hex": hex_bytes(bytes.fromhex("01020000000700000001") + b"\x00" * 513)},
            _error_expected(),
        ),
        case(
            "ble_chunk_index_not_below_count",
            "chunk_index 2 is not below chunk_count 2, so the frame is invalid (spec 8.4).",
            "ble_decode_error",
            {"hex": "hex:010200000007000200026162"},
            _error_expected(),
        ),
        case(
            "ble_chunk_count_below_one",
            "chunk_count 0 violates the rule that chunk_count is at least 1 (spec 8.4).",
            "ble_decode_error",
            {"hex": "hex:010200000007000000006162"},
            _error_expected(),
        ),
        case(
            "ble_inconsistent_chunk_metadata",
            "Two frames with the same message_id but different chunk_count are rejected during reassembly (spec 8.7).",
            "ble_reassemble_error",
            {
                "frames": [
                    "hex:010200000005000000026162",
                    "hex:010200000005000000036162",
                ]
            },
            _error_expected(),
        ),
    ]


def _rfcomm_cases() -> list[dict[str, Any]]:
    ping_packet = Packet("ping", {})
    chunk_packet = Packet(
        "file_chunk",
        {"transfer_id": TRANSFER_ID, "offset": 0},
        bytes.fromhex("0001027f80feff"),
    )
    accept_packet = Packet(
        "file_accept",
        {"transfer_id": TRANSFER_ID, "offset": 0},
        id="req-1",
    )

    ping_frame = encode_packet(ping_packet)
    error_header = b'{"version":2,"type":"error","body":{}}'
    payload_over_frame = (
        len(error_header).to_bytes(4, "big")
        + error_header
        + (0x00100001).to_bytes(4, "big")
    )

    return [
        case(
            "rfcomm_roundtrip_empty_payload",
            "Control frame with payload length 0 encodes and decodes losslessly (spec 9.2).",
            "rfcomm_roundtrip",
            {"packet": packet_obj(ping_packet)},
            {
                "frame": hex_bytes(ping_frame),
                "packet": packet_obj(ping_packet),
            },
        ),
        case(
            "rfcomm_roundtrip_binary_payload",
            "file_chunk frame with raw binary payload round-trips byte for byte (spec 9.3).",
            "rfcomm_roundtrip",
            {"packet": packet_obj(chunk_packet)},
            {
                "frame": hex_bytes(encode_packet(chunk_packet)),
                "packet": packet_obj(chunk_packet),
            },
        ),
        case(
            "rfcomm_roundtrip_with_id",
            "Optional header id field survives encoding and decoding (spec 9.2).",
            "rfcomm_roundtrip",
            {"packet": packet_obj(accept_packet)},
            {
                "frame": hex_bytes(encode_packet(accept_packet)),
                "packet": packet_obj(accept_packet),
            },
        ),
        case(
            "rfcomm_zero_header_size",
            "Header length 0 is rejected (spec 9.2: header length bounds).",
            "rfcomm_decode_error",
            {"hex": "hex:0000000000000000"},
            _error_expected(),
        ),
        case(
            "rfcomm_header_over_limit",
            "Header length 65537 exceeds the 64 KiB limit and is rejected (spec 9.2).",
            "rfcomm_decode_error",
            {"hex": "hex:0001000100000000"},
            _error_expected(),
        ),
        case(
            "rfcomm_payload_over_limit",
            "Payload length 1048577 exceeds the 1 MiB limit and is rejected (spec 9.2).",
            "rfcomm_decode_error",
            {"hex": hex_bytes(payload_over_frame)},
            _error_expected(),
        ),
        case(
            "rfcomm_trailing_bytes",
            "Extra bytes after a complete frame are rejected (spec 9.2).",
            "rfcomm_decode_error",
            {"hex": hex_bytes(ping_frame + b"\x00")},
            _error_expected(),
        ),
        *_file_message_cases(),
    ]


def _file_message_cases() -> list[dict[str, Any]]:
    """RFCOMM file-message cases (spec 9.3), pinned byte for byte."""
    offer_packet = Packet(
        "file_offer",
        {
            "transfer_id": TRANSFER_ID,
            "name": "screenshot.png",
            "size": 245760,
            "mime": "image/png",
        },
    )
    non_ascii_offer_packet = Packet(
        "file_offer",
        {
            "transfer_id": TRANSFER_ID,
            "name": "naïve фото.jpg",
            "size": 1234567,
            "mime": "image/jpeg",
        },
        id="offer-1",
    )
    accept_packet = Packet(
        "file_accept", {"transfer_id": TRANSFER_ID, "offset": 0}
    )
    reject_packet = Packet(
        "file_reject", {"transfer_id": TRANSFER_ID, "reason": "invalid_name"}
    )
    error_packet = Packet(
        "error", {"code": "protocol_error", "message": ERROR_MESSAGE}
    )
    chunk_packet = Packet(
        "file_chunk",
        {"transfer_id": TRANSFER_ID, "offset": 0},
        bytes.fromhex("ff0080c3280d0a1b"),
    )
    complete_packet = Packet(
        "file_complete",
        {
            "transfer_id": TRANSFER_ID,
            "sha256": (
                "b94d27b9934d3e08a52e52d7da7dabfac"
                "484efe37a5380ee9088f7ace2efcde9"
            ),
        },
    )
    result_failed_packet = Packet(
        "file_result",
        {"transfer_id": TRANSFER_ID, "ok": False, "error": "hash_mismatch"},
    )
    result_ok_packet = Packet(
        "file_result", {"transfer_id": TRANSFER_ID, "ok": True}
    )
    cancel_packet = Packet(
        "file_cancel", {"transfer_id": TRANSFER_ID, "reason": "cancelled"}
    )

    def roundtrip(name: str, description: str, packet: Packet) -> dict[str, Any]:
        return case(
            name,
            description,
            "rfcomm_roundtrip",
            {"packet": packet_obj(packet)},
            {
                "frame": hex_bytes(encode_packet(packet)),
                "packet": packet_obj(packet),
            },
        )

    spec_offer_header = (
        b'{"version":2,"type":"file_offer","body":{"transfer_id":'
        b'"8e4b7c1e-6f11-4f6e-9f3a-1c2d3e4f5a6b","name":"screenshot.png",'
        b'"size":245760,"mime":"image/png"}}'
    )
    return [
        case(
            "rfcomm_file_offer",
            "Spec 19.3 file_offer: transfer_id, name, size, mime in table order (spec 9.3).",
            "rfcomm_roundtrip",
            {"packet": packet_obj(offer_packet)},
            {
                "frame": hex_bytes(
                    len(spec_offer_header).to_bytes(4, "big")
                    + spec_offer_header
                    + b"\x00\x00\x00\x00"
                ),
                "packet": packet_obj(offer_packet),
            },
        ),
        roundtrip(
            "rfcomm_file_offer_non_ascii_name",
            "file_offer with a non-ASCII UTF-8 name and the optional top-level id member (spec 9.2, 9.3).",
            non_ascii_offer_packet,
        ),
        roundtrip(
            "rfcomm_file_accept_offset",
            "file_accept carries transfer_id and offset; offset is 0 in MVP (spec 9.3).",
            accept_packet,
        ),
        roundtrip(
            "rfcomm_file_reject_reason_code",
            "file_reject reason carries a section 14 code, never free text (spec 9.3, 14).",
            reject_packet,
        ),
        roundtrip(
            "rfcomm_error_message_escaped",
            "RFCOMM error frame whose message pins escaping of quote, tab, control char, newline, and backslash (spec 9.3, 8.8).",
            error_packet,
        ),
        roundtrip(
            "rfcomm_file_chunk_binary_payload",
            "file_chunk payload is raw bytes that are not valid UTF-8 (spec 9.3).",
            chunk_packet,
        ),
        roundtrip(
            "rfcomm_file_complete_sha256",
            "file_complete carries the lowercase hex SHA-256 of the sent bytes (spec 9.3).",
            complete_packet,
        ),
        roundtrip(
            "rfcomm_file_result_failure",
            "file_result with ok false carries an error code from section 14 (spec 9.3).",
            result_failed_packet,
        ),
        roundtrip(
            "rfcomm_file_result_success",
            "file_result with ok true omits the error member, which is required only on failure (spec 9.3).",
            result_ok_packet,
        ),
        roundtrip(
            "rfcomm_file_cancel_reason",
            "file_cancel reason carries a section 14 code (spec 9.3).",
            cancel_packet,
        ),
    ]


def ble_document() -> dict[str, Any]:
    """Build the complete BLE vector document."""
    return {
        "format_version": FORMAT_VERSION,
        "transport": "ble",
        "spec_section": "docs/spec.md section 8 (BLE Protocol)",
        "cases": _ble_cases(),
    }


def file_name_document() -> dict[str, Any]:
    """Build the file-name sanitizer vector document (spec 9.6)."""
    return {
        "format_version": FORMAT_VERSION,
        "spec_section": "docs/spec.md section 9.6 (File Name Rules)",
        "cases": _file_name_cases(),
    }


def _file_name_case(
    name: str, description: str, probe: str, expected: dict[str, Any]
) -> dict[str, Any]:
    return case(name, description, "sanitize_file_name", {"name": probe}, expected)


def _accepted(probe: str, sanitized: str) -> dict[str, Any]:
    return {"outcome": "accepted", "name": sanitized}


def _file_name_cases() -> list[dict[str, Any]]:
    # Every expectation below is written from docs/spec.md 9.6 by hand, not
    # derived from the implementation output.
    long_name = "a" * 260 + ".txt"
    long_no_extension = "b" * 300
    long_twenty_char_extension = "c" * 260 + "." + "e" * 20
    long_twenty_one_char_extension = "d" * 260 + "." + "f" * 21
    multibyte_boundary_name = "ф" * 130
    return [
        _file_name_case(
            "file_name_normal_with_extension",
            "A normal name with an extension is accepted unchanged.",
            "report.pdf",
            _accepted("report.pdf", "report.pdf"),
        ),
        _file_name_case(
            "file_name_leading_dot",
            "Leading and trailing dots are trimmed (spec 9.6).",
            ".hidden",
            _accepted(".hidden", "hidden"),
        ),
        _file_name_case(
            "file_name_trailing_dot",
            "A trailing dot is trimmed before the name is accepted.",
            "photo.jpg.",
            _accepted("photo.jpg.", "photo.jpg"),
        ),
        _file_name_case(
            "file_name_dots_both_ends",
            "Dots at both ends are trimmed, the inner name survives.",
            "..archive.tar..",
            _accepted("..archive.tar..", "archive.tar"),
        ),
        _file_name_case(
            "file_name_only_dots",
            "A name consisting only of dots trims to empty and is rejected.",
            "...",
            {"outcome": "rejected"},
        ),
        _file_name_case(
            "file_name_only_whitespace",
            "Whitespace is trimmed first, leaving nothing to accept.",
            "   ",
            {"outcome": "rejected"},
        ),
        _file_name_case(
            "file_name_whitespace_only_after_dots_trimmed",
            "Dots trim away first and the remaining single space is whitespace only, so it is rejected.",
            ". .",
            {"outcome": "rejected"},
        ),
        _file_name_case(
            "file_name_dots_and_spaces_after_dots_trimmed",
            "Only whitespace remains after dot trimming for this input too.",
            ".. ..",
            {"outcome": "rejected"},
        ),
        _file_name_case(
            "file_name_mixed_dots_and_whitespace_only",
            "A remainder consisting only of dots and whitespace, in the mixed form, is rejected (spec 9.6).",
            ". . .",
            {"outcome": "rejected"},
        ),
        _file_name_case(
            "file_name_dots_and_spaces_inside_real_text",
            "Dots and spaces inside real text stay valid.",
            "a . b",
            _accepted("a . b", "a . b"),
        ),
        _file_name_case(
            "file_name_path_separator",
            "Only the final path component is used.",
            "photos/report.pdf",
            _accepted("photos/report.pdf", "report.pdf"),
        ),
        _file_name_case(
            "file_name_backslash_separator",
            "A backslash is a path separator too and reduces the name to its final component.",
            "dir\\file.txt",
            _accepted("dir\\file.txt", "file.txt"),
        ),
        _file_name_case(
            "file_name_path_traversal",
            "Traversal segments collapse to the final component.",
            "../../etc/passwd",
            _accepted("../../etc/passwd", "passwd"),
        ),
        _file_name_case(
            "file_name_nul_character",
            "A NUL character is non-printable and is removed.",
            "bad\x00name.txt",
            _accepted("bad\x00name.txt", "badname.txt"),
        ),
        _file_name_case(
            "file_name_control_character",
            "A tab character is non-printable and is removed.",
            "tab\tname.txt",
            _accepted("tab\tname.txt", "tabname.txt"),
        ),
        _file_name_case(
            "file_name_zero_width_joiner",
            "The zero-width joiner U+200D is a format character and is removed.",
            "emoji\u200Dfamily.txt",
            _accepted("emoji\u200Dfamily.txt", "emojifamily.txt"),
        ),
        _file_name_case(
            "file_name_byte_order_mark",
            "The byte order mark U+FEFF is non-printable and is removed.",
            "\ufeffreport.pdf",
            _accepted("\ufeffreport.pdf", "report.pdf"),
        ),
        _file_name_case(
            "file_name_line_separator",
            "The line separator U+2028 is non-printable and is removed.",
            "line\u2028sep.txt",
            _accepted("line\u2028sep.txt", "linesep.txt"),
        ),
        _file_name_case(
            "file_name_non_ascii",
            "Non-ASCII names survive byte for byte within the length limit.",
            "naïve foto.txt",
            _accepted("naïve foto.txt", "naïve foto.txt"),
        ),
        _file_name_case(
            "file_name_over_255_with_short_extension",
            "A name over 255 UTF-8 bytes keeps its one-to-twenty character extension.",
            long_name,
            _accepted(long_name, "a" * 251 + ".txt"),
        ),
        _file_name_case(
            "file_name_over_255_without_extension",
            "Without an extension the name is shortened at a UTF-8 boundary.",
            long_no_extension,
            _accepted(long_no_extension, "b" * 255),
        ),
        _file_name_case(
            "file_name_over_255_extension_exactly_twenty_chars",
            "An extension of exactly twenty characters is preserved by the limit.",
            long_twenty_char_extension,
            _accepted(
                long_twenty_char_extension, "c" * 234 + "." + "e" * 20
            ),
        ),
        _file_name_case(
            "file_name_over_255_extension_twenty_one_chars",
            "A twenty-one character extension is not preserved; the whole name is cut.",
            long_twenty_one_char_extension,
            _accepted(long_twenty_one_char_extension, "d" * 255),
        ),
        _file_name_case(
            "file_name_truncated_at_multibyte_boundary",
            "A byte cut through a multi-byte character shortens at the character boundary.",
            multibyte_boundary_name,
            _accepted(multibyte_boundary_name, "ф" * 127),
        ),
    ]


def rfcomm_document() -> dict[str, Any]:
    """Build the complete RFCOMM vector document."""
    return {
        "format_version": FORMAT_VERSION,
        "transport": "rfcomm",
        "spec_section": "docs/spec.md section 9 (RFCOMM File Protocol)",
        "cases": _rfcomm_cases(),
    }


def dumps_document(document: dict[str, Any]) -> str:
    """Serialize a vector document deterministically as UTF-8 JSON text."""
    return json.dumps(document, ensure_ascii=False, indent=2) + "\n"


def main() -> None:
    """Write all vector files."""
    VECTORS_DIR.mkdir(parents=True, exist_ok=True)
    (VECTORS_DIR / BLE_FILENAME).write_text(
        dumps_document(ble_document()), encoding="utf-8"
    )
    (VECTORS_DIR / RFCOMM_FILENAME).write_text(
        dumps_document(rfcomm_document()), encoding="utf-8"
    )
    (VECTORS_DIR / FILE_NAME_FILENAME).write_text(
        dumps_document(file_name_document()), encoding="utf-8"
    )
    print(f"wrote {VECTORS_DIR / BLE_FILENAME}")
    print(f"wrote {VECTORS_DIR / RFCOMM_FILENAME}")
    print(f"wrote {VECTORS_DIR / FILE_NAME_FILENAME}")


if __name__ == "__main__":
    main()
