"""Check the Python protocol implementation against the golden vectors.

The vector files are the shared wire contract with the Kotlin Android app:
missing, malformed, or stale vectors must fail loudly here.
"""

from __future__ import annotations

import importlib.util
import json
import re
from pathlib import Path
from typing import Any

import pytest

from bleconnect.adapters.filesystem.file_sink import sanitize_file_name
from bleconnect.ble_protocol import (
    BleFrame,
    MessageAssembler,
    chunk_size_for_mtu,
    decode_frame,
    encode_frame,
    encode_packet_chunks,
)
from bleconnect.protocol import Packet, ProtocolError, decode_packet, encode_packet

REPO_ROOT = Path(__file__).resolve().parents[1]
VECTORS_DIR = REPO_ROOT / "protocol" / "vectors"
GENERATOR_PATH = REPO_ROOT / "protocol" / "generate_vectors.py"

CASE_KEYS = ("name", "description", "kind", "inputs", "expected")
NAME_PATTERN = re.compile(r"^[a-z][a-z0-9_]*$")
HEX_PATTERN = re.compile(r"^hex:[0-9a-f]*$")

KNOWN_KINDS = frozenset(
    {
        "ble_encode_frame",
        "ble_decode_frame",
        "ble_decode_error",
        "ble_encode_chunks",
        "ble_chunk_size",
        "ble_reassemble",
        "ble_reassemble_error",
        "rfcomm_roundtrip",
        "rfcomm_decode_error",
    }
)


def _load_generator() -> Any:
    spec = importlib.util.spec_from_file_location("bleconnect_vector_generator", GENERATOR_PATH)
    assert spec is not None and spec.loader is not None, (
        f"missing vector generator: {GENERATOR_PATH}"
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


GENERATOR = _load_generator()


def _load_document(filename: str) -> dict[str, Any]:
    path = VECTORS_DIR / filename
    assert path.is_file(), f"missing vector file: {path} (run uv run python protocol/generate_vectors.py)"
    text = path.read_text(encoding="utf-8")
    try:
        document = json.loads(text)
    except json.JSONDecodeError as exc:
        raise AssertionError(f"malformed vector file {path}: {exc}") from exc

    assert isinstance(document, dict), f"{path}: top level must be an object"
    assert document.get("format_version") == 1, f"{path}: unsupported format_version"
    cases = document.get("cases")
    assert isinstance(cases, list) and cases, f"{path}: cases must be a non-empty list"

    names: list[str] = []
    for index, vector_case in enumerate(cases):
        assert isinstance(vector_case, dict), f"{path}: case {index} must be an object"
        assert set(vector_case) == set(CASE_KEYS), (
            f"{path}: case {index} keys must be exactly {CASE_KEYS}, got {sorted(vector_case)}"
        )
        name = vector_case["name"]
        assert isinstance(name, str) and NAME_PATTERN.match(name), (
            f"{path}: case {index} has a non-snake_case name: {name!r}"
        )
        assert name not in names, f"{path}: duplicate case name: {name}"
        names.append(name)
        assert isinstance(vector_case["description"], str) and vector_case["description"]
        assert isinstance(vector_case["kind"], str)
        assert vector_case["kind"] in KNOWN_KINDS, (
            f"{path}: unknown kind {vector_case['kind']!r} in case {name}"
        )
        assert isinstance(vector_case["inputs"], dict)
        assert isinstance(vector_case["expected"], dict)
    return document


def _load_file_name_document() -> dict[str, Any]:
    path = VECTORS_DIR / "file_names.json"
    assert path.is_file(), f"missing vector file: {path} (run uv run python protocol/generate_vectors.py)"
    text = path.read_text(encoding="utf-8")
    try:
        document = json.loads(text)
    except json.JSONDecodeError as exc:
        raise AssertionError(f"malformed vector file {path}: {exc}") from exc
    assert isinstance(document, dict), f"{path}: top level must be an object"
    assert document.get("format_version") == 1, f"{path}: unsupported format_version"
    cases = document.get("cases")
    assert isinstance(cases, list) and cases, f"{path}: cases must be a non-empty list"
    names: list[str] = []
    for index, vector_case in enumerate(cases):
        assert isinstance(vector_case, dict), f"{path}: case {index} must be an object"
        assert set(vector_case) == set(CASE_KEYS), (
            f"{path}: case {index} keys must be exactly {CASE_KEYS}"
        )
        name = vector_case["name"]
        assert isinstance(name, str) and NAME_PATTERN.match(name), (
            f"{path}: case {index} has a non-snake_case name: {name!r}"
        )
        assert name not in names, f"{path}: duplicate case name: {name}"
        names.append(name)
        assert isinstance(vector_case["description"], str) and vector_case["description"]
        assert vector_case["kind"] == "sanitize_file_name", name
        inputs = vector_case["inputs"]
        assert isinstance(inputs, dict) and isinstance(inputs.get("name"), str), name
        expected = vector_case["expected"]
        assert isinstance(expected, dict) and expected.get("outcome") in (
            "accepted",
            "rejected",
        ), name
        if expected["outcome"] == "accepted":
            assert isinstance(expected.get("name"), str), name
        else:
            assert set(expected) == {"outcome"}, name
    return document


BLE_DOCUMENT = _load_document("ble_frames.json")
RFCOMM_DOCUMENT = _load_document("rfcomm_packets.json")
FILE_NAME_DOCUMENT = _load_file_name_document()


def _cases(document: dict[str, Any], kind: str) -> list[dict[str, Any]]:
    selected = [vector_case for vector_case in document["cases"] if vector_case["kind"] == kind]
    assert selected, f"no cases with kind {kind!r}"
    return selected


def _ids(cases: list[dict[str, Any]]) -> list[str]:
    return [vector_case["name"] for vector_case in cases]


def _unhex(value: Any) -> bytes:
    assert isinstance(value, str) and HEX_PATTERN.match(value), f"bad hex value: {value!r}"
    return bytes.fromhex(value[4:])


def _hex(data: bytes) -> str:
    return "hex:" + data.hex()


def _frame_obj(frame: BleFrame) -> dict[str, Any]:
    return GENERATOR.frame_obj(frame)


def _packet_obj(packet: Packet) -> dict[str, Any]:
    return GENERATOR.packet_obj(packet)


def _packet(data: dict[str, Any]) -> Packet:
    return Packet(data["type"], data["body"], _unhex(data["payload"]), data["id"])


def _frame(data: dict[str, Any]) -> BleFrame:
    return BleFrame(
        frame_type=data["frame_type"],
        message_id=data["message_id"],
        chunk_index=data["chunk_index"],
        chunk_count=data["chunk_count"],
        payload=_unhex(data["payload"]),
    )


BLE_ENCODE_FRAME_CASES = _cases(BLE_DOCUMENT, "ble_encode_frame")
BLE_DECODE_FRAME_CASES = _cases(BLE_DOCUMENT, "ble_decode_frame")
BLE_DECODE_ERROR_CASES = _cases(BLE_DOCUMENT, "ble_decode_error")
BLE_CHUNK_SIZE_CASES = _cases(BLE_DOCUMENT, "ble_chunk_size")
BLE_ENCODE_CHUNKS_CASES = _cases(BLE_DOCUMENT, "ble_encode_chunks")
BLE_REASSEMBLE_CASES = _cases(BLE_DOCUMENT, "ble_reassemble")
BLE_REASSEMBLE_ERROR_CASES = _cases(BLE_DOCUMENT, "ble_reassemble_error")
RFCOMM_ROUNDTRIP_CASES = _cases(RFCOMM_DOCUMENT, "rfcomm_roundtrip")
RFCOMM_DECODE_ERROR_CASES = _cases(RFCOMM_DOCUMENT, "rfcomm_decode_error")


def _result_obj(packet: Packet | None) -> dict[str, Any] | None:
    return None if packet is None else _packet_obj(packet)


def test_every_case_kind_is_exercised() -> None:
    used = {vector_case["kind"] for vector_case in BLE_DOCUMENT["cases"]}
    used |= {vector_case["kind"] for vector_case in RFCOMM_DOCUMENT["cases"]}
    assert used == KNOWN_KINDS, (
        "kind coverage drift: "
        f"untested={sorted(used - KNOWN_KINDS)} unused={sorted(KNOWN_KINDS - used)}"
    )


@pytest.mark.parametrize(
    "vector_case",
    FILE_NAME_DOCUMENT["cases"],
    ids=[vector_case["name"] for vector_case in FILE_NAME_DOCUMENT["cases"]],
)
def test_file_name_sanitizer_matches_vectors(vector_case: dict[str, Any]) -> None:
    expected = vector_case["expected"]
    if expected["outcome"] == "rejected":
        with pytest.raises(ValueError):
            sanitize_file_name(vector_case["inputs"]["name"])
    else:
        assert sanitize_file_name(vector_case["inputs"]["name"]) == expected["name"]


@pytest.mark.parametrize("case", BLE_ENCODE_FRAME_CASES, ids=_ids(BLE_ENCODE_FRAME_CASES))
def test_ble_encode_frame(case: dict[str, Any]) -> None:
    frame = _frame(case["inputs"]["frame"])
    assert _hex(encode_frame(frame)) == case["expected"]["frame"]


@pytest.mark.parametrize("case", BLE_DECODE_FRAME_CASES, ids=_ids(BLE_DECODE_FRAME_CASES))
def test_ble_decode_frame(case: dict[str, Any]) -> None:
    frame = decode_frame(_unhex(case["inputs"]["hex"]))
    assert _frame_obj(frame) == case["expected"]["frame"]


@pytest.mark.parametrize("case", BLE_DECODE_ERROR_CASES, ids=_ids(BLE_DECODE_ERROR_CASES))
def test_ble_decode_error(case: dict[str, Any]) -> None:
    with pytest.raises(ProtocolError):
        decode_frame(_unhex(case["inputs"]["hex"]))


@pytest.mark.parametrize("case", BLE_CHUNK_SIZE_CASES, ids=_ids(BLE_CHUNK_SIZE_CASES))
def test_ble_chunk_size(case: dict[str, Any]) -> None:
    assert chunk_size_for_mtu(case["inputs"]["mtu"]) == case["expected"]["chunk_size"]


@pytest.mark.parametrize("case", BLE_ENCODE_CHUNKS_CASES, ids=_ids(BLE_ENCODE_CHUNKS_CASES))
def test_ble_encode_chunks(case: dict[str, Any]) -> None:
    inputs = case["inputs"]
    frames = encode_packet_chunks(
        _packet(inputs["packet"]), inputs["message_id"], inputs["mtu"]
    )
    assert [_hex(encode_frame(frame)) for frame in frames] == case["expected"]["frames"]


@pytest.mark.parametrize("case", BLE_REASSEMBLE_CASES, ids=_ids(BLE_REASSEMBLE_CASES))
def test_ble_reassemble(case: dict[str, Any]) -> None:
    assembler = MessageAssembler()
    results = [
        _result_obj(assembler.add(decode_frame(_unhex(raw))))
        for raw in case["inputs"]["frames"]
    ]
    assert results == case["expected"]["results"]


@pytest.mark.parametrize("case", BLE_REASSEMBLE_ERROR_CASES, ids=_ids(BLE_REASSEMBLE_ERROR_CASES))
def test_ble_reassemble_error(case: dict[str, Any]) -> None:
    assembler = MessageAssembler()
    with pytest.raises(ProtocolError):
        for raw in case["inputs"]["frames"]:
            assembler.add(decode_frame(_unhex(raw)))


@pytest.mark.parametrize("case", RFCOMM_ROUNDTRIP_CASES, ids=_ids(RFCOMM_ROUNDTRIP_CASES))
def test_rfcomm_roundtrip(case: dict[str, Any]) -> None:
    packet = _packet(case["inputs"]["packet"])
    frame = _unhex(case["expected"]["frame"])
    assert encode_packet(packet) == frame
    assert decode_packet(frame) == _packet(case["expected"]["packet"])


@pytest.mark.parametrize("case", RFCOMM_DECODE_ERROR_CASES, ids=_ids(RFCOMM_DECODE_ERROR_CASES))
def test_rfcomm_decode_error(case: dict[str, Any]) -> None:
    with pytest.raises(ProtocolError):
        decode_packet(_unhex(case["inputs"]["hex"]))


def test_vector_files_match_regeneration() -> None:
    for filename, document in (
        ("ble_frames.json", GENERATOR.ble_document()),
        ("rfcomm_packets.json", GENERATOR.rfcomm_document()),
        ("file_names.json", GENERATOR.file_name_document()),
    ):
        path = VECTORS_DIR / filename
        regenerated = GENERATOR.dumps_document(document)
        on_disk = path.read_text(encoding="utf-8")
        assert on_disk == regenerated, (
            f"{path} is not byte-identical to regeneration; "
            "run: uv run python protocol/generate_vectors.py"
        )
