"""CLI surface checks for the documented command syntax."""

import logging

import pytest

from bleconnect.__main__ import _build_parser, _log_transfer
from bleconnect.application.file_transfer_service import (
    TransferDirection,
    TransferProgress,
    TransferState,
)


def test_send_file_syntax_is_documented_and_parsed() -> None:
    parser = _build_parser()
    args = parser.parse_args(
        [
            "send-file",
            "--address",
            "AA:BB:CC:DD:EE:FF",
            "--path",
            "/home/user/photo.jpg",
        ]
    )

    assert args.command == "send-file"
    assert args.address == "AA:BB:CC:DD:EE:FF"
    assert args.path == "/home/user/photo.jpg"
    assert args.timeout == 10.0
    assert args.connect_timeout == 30.0
    assert args.max_size_mib == 100
    assert args.download_dir is None


def test_send_file_requires_address_and_path() -> None:
    parser = _build_parser()
    with pytest.raises(SystemExit):
        parser.parse_args(["send-file"])
    with pytest.raises(SystemExit):
        parser.parse_args(["send-file", "--address", "AA:BB:CC:DD:EE:FF"])


def test_existing_commands_keep_their_syntax() -> None:
    parser = _build_parser()
    assert parser.parse_args(["ble-scan"]).command == "ble-scan"
    assert parser.parse_args(["rfcomm-server"]).command == "rfcomm-server"
    assert parser.parse_args(["pair", "--address", "AA:BB"]).command == "pair"


def test_transfer_progress_is_logged_without_the_file_name(caplog) -> None:
    progress = TransferProgress(
        "0f9e8d7c-1111-2222-3333-444455556666",
        "secret-report.pdf",
        TransferDirection.SEND,
        1024,
        4096,
        TransferState.SENDING,
    )

    with caplog.at_level(logging.INFO, logger="bleconnect.cli"):
        _log_transfer(progress)

    # Spec 15.2: never log file names at info level.
    assert "secret-report.pdf" not in caplog.text
    assert "0f9e8d7c-1111-2222-3333-444455556666" in caplog.text
    assert "sending" in caplog.text
    assert "1024/4096" in caplog.text
