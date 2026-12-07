"""Command-line entry point for BLEConnect."""

from __future__ import annotations

import argparse
import asyncio
import logging
import sys
import time
import uuid
from pathlib import Path

from . import __version__
from .application.file_transfer_service import (
    DEFAULT_MAX_FILE_SIZE,
    FileTransferService,
    TransferError,
    TransferProgress,
    validate_file_name,
)
from .application.pending_transfers import (
    ActivityLink,
    PendingTransferRegistry,
    run_pending_send,
    start_outgoing_transfer,
)
from .application.ports import FileSinkFactory, PacketLink
from .application.session import (
    SESSION_ENDING_ERROR_CODES,
    PacketDispatcher,
    Session,
)
from .messages import (
    ERROR,
    PING,
    PONG,
    coerce_incoming_error_code,
    control_packet,
    is_control,
    pong_body,
)
from .protocol import Packet

logger = logging.getLogger("bleconnect.cli")

DEFAULT_RFCOMM_IDLE_TIMEOUT = 60.0


def _log_transfer(progress: TransferProgress) -> None:
    # Spec 15.2: never log file names at info level; the transfer id and the
    # byte counts keep the progress line useful without exposing the name.
    logger.info(
        "transfer %s: %s %s/%s bytes",
        progress.transfer_id,
        progress.state.value,
        progress.transferred,
        progress.total,
    )


async def _reply_pong(link: PacketLink, packet: Packet) -> None:
    """Answer a ping with a pong echoing ts (spec 8.6); never an error."""
    await link.send(control_packet(PONG, pong_body(packet.body)))


async def _serve_rfcomm_peer(
    address: str,
    link: PacketLink,
    sink_factory: FileSinkFactory,
    *,
    registry: PendingTransferRegistry | None = None,
    idle_timeout: float = DEFAULT_RFCOMM_IDLE_TIMEOUT,
    max_bytes: int = DEFAULT_MAX_FILE_SIZE,
) -> None:
    """Serve one RFCOMM connection until it drops or goes idle (spec 9.1).

    When the registry holds a send addressed to this peer, the transfer runs
    concurrently with a receive loop; otherwise the connection only receives.
    The idle timer measures inactivity in either direction, so outgoing file
    traffic counts as activity and a long transfer is never dropped.
    """
    if idle_timeout <= 0:
        raise ValueError("idle_timeout must be positive")
    logger.info("RFCOMM connected: %s", address)
    tracker = ActivityLink(link)
    transfers = FileTransferService(
        tracker, sink_factory, max_bytes=max_bytes, on_progress=_log_transfer
    )
    pending = registry.take(address) if registry is not None else None
    if pending is not None:
        registry.bind_active(transfers)
        try:
            await run_pending_send(
                pending, tracker, transfers, idle_timeout=idle_timeout
            )
        except Exception as exc:
            # Already delivered through pending.wait(); log without failing
            # the connection handler a second time.
            logger.info("send to %s failed: %s", address, exc)
        finally:
            registry.unbind_active()
        return
    try:
        while True:
            remaining = idle_timeout - tracker.idle_for()
            if remaining <= 0:
                break
            try:
                packet = await asyncio.wait_for(tracker.receive(), remaining)
            except TimeoutError:
                logger.info(
                    "no packet for %.0f seconds; closing RFCOMM link to %s",
                    idle_timeout,
                    address,
                )
                break
            if is_control(packet.type):
                if packet.type == PING:
                    await _reply_pong(tracker, packet)
                elif packet.type == ERROR:
                    logger.warning(
                        "peer error (%s): code=%s message=%s",
                        address,
                        packet.body.get("code"),
                        packet.body.get("message"),
                    )
                    # Handle the frame first (abort/report), then close for
                    # the codes that mean the session cannot continue.
                    await transfers.handle_packet(packet)
                    code = coerce_incoming_error_code(packet.body.get("code"))
                    if code in SESSION_ENDING_ERROR_CODES:
                        logger.info(
                            "closing RFCOMM link to %s: %s",
                            address,
                            code,
                        )
                        break
                # Any other control message is ignored on purpose.
            else:
                await transfers.handle_packet(packet)
    except (ConnectionError, asyncio.IncompleteReadError, OSError) as exc:
        logger.info("RFCOMM disconnected (%s): %s", address, exc)
    finally:
        await transfers.close()


async def _ble_scan(args: argparse.Namespace) -> None:
    from .adapters.linux.ble_central import find_ble_service

    device = await find_ble_service(timeout=args.timeout)
    name = getattr(device, "name", None) or ""
    address = getattr(device, "address", "")
    print(f"{address} {name}".strip())


async def _ble_ping(args: argparse.Namespace) -> None:
    from .adapters.linux.ble_central import connect_ble_service

    link = await connect_ble_service(
        address=args.address, timeout=args.timeout
    )
    try:
        from .messages import PING, PONG, control_packet

        await link.send(control_packet(PING, {"ts": int(time.time() * 1000)}))
        while True:
            packet = await asyncio.wait_for(
                link.receive(), timeout=args.timeout
            )
            if packet.type == PONG:
                print(packet)
                return
    finally:
        await link.close()


async def _pair_command(args: argparse.Namespace) -> None:
    from .platform.linux import build_linux_pairing_service

    service = build_linux_pairing_service()
    if args.command == "discover":
        devices = await service.discover(args.timeout)
        for device in devices:
            paired = "paired" if device.paired else "new"
            print(f"{device.address}  {device.name}  [{paired}]")
    elif args.command == "pair":
        device = await service.pair_and_trust(args.address)
        print(f"trusted {device.address}  {device.name}")
    elif args.command == "forget":
        await service.forget(args.address)
        print(f"forgot {args.address.upper()}")


async def _rfcomm_server(args: argparse.Namespace) -> None:
    from .adapters.filesystem.file_sink import LocalFileSinkFactory
    from .adapters.linux.rfcomm import BluezRfcommServer
    from .adapters.linux.trusted_devices import JsonTrustedDevicesRepository

    trusted = JsonTrustedDevicesRepository()
    if not await trusted.list_trusted():
        logger.warning(
            "no trusted devices; run `bleconnect pair --address ...` first"
        )
    download_dir = Path(args.download_dir) if args.download_dir else (
        Path.home() / "Downloads" / "bleconnect"
    )
    sink_factory = LocalFileSinkFactory(download_dir)

    server = BluezRfcommServer(
        lambda address, link: _serve_rfcomm_peer(address, link, sink_factory),
        trusted,
    )
    await server.start(channel=args.channel, service_uuid=args.uuid)
    logger.info(
        "RFCOMM service registered; UUID=%s channel=%s downloads=%s",
        args.uuid,
        args.channel,
        download_dir,
    )
    try:
        await asyncio.Event().wait()
    finally:
        await server.close()


async def _send_file(args: argparse.Namespace) -> None:
    from .adapters.filesystem.file_sink import LocalFileSinkFactory
    from .adapters.filesystem.file_source import LocalFileSource
    from .adapters.linux.ble_central import connect_ble_service
    from .adapters.linux.rfcomm import BluezRfcommServer
    from .adapters.linux.trusted_devices import (
        JsonTrustedDevicesRepository,
        is_trusted,
    )
    from .platform.linux import build_linux_session_info

    max_bytes = args.max_size_mib * 1024 * 1024
    source = LocalFileSource(args.path)
    validate_file_name(source.name)
    if source.size > max_bytes:
        raise TransferError(
            "file_too_large",
            f"{source.size} bytes exceeds the {max_bytes} byte limit",
        )

    trusted = JsonTrustedDevicesRepository()
    if not await is_trusted(trusted, args.address):
        raise ValueError(
            f"{args.address} is not trusted; "
            f"run `bleconnect pair --address {args.address}` first"
        )

    download_dir = (
        Path(args.download_dir)
        if args.download_dir
        else Path.home() / "Downloads" / "bleconnect"
    )
    sink_factory = LocalFileSinkFactory(download_dir)
    registry = PendingTransferRegistry()
    transfer_id = str(uuid.uuid4())

    async def handle_peer(address: str, link) -> None:
        await _serve_rfcomm_peer(
            address, link, sink_factory, registry=registry, max_bytes=max_bytes
        )

    server = BluezRfcommServer(handle_peer, trusted)
    ble = None
    session_task: asyncio.Task[None] | None = None
    stop_event = asyncio.Event()
    try:
        await server.start()
        ble = await connect_ble_service(
            address=args.address, timeout=args.timeout
        )
        session = Session(
            ble,
            PacketDispatcher(),
            info=build_linux_session_info(),
            on_error=registry.abort,
        )
        session_task = asyncio.create_task(session.run(stop_event))
        pending = await start_outgoing_transfer(
            control_link=ble,
            registry=registry,
            transfer_id=transfer_id,
            source=source,
            address=args.address,
        )
        progress = await pending.wait(timeout=args.connect_timeout)
    finally:
        registry.abandon(transfer_id)
        if session_task is not None:
            session_task.cancel()
            await asyncio.gather(session_task, return_exceptions=True)
        if ble is not None:
            await ble.close()
        await server.close()
    print(
        f"sent {progress.name} ({progress.total} bytes) "
        f"to {args.address} as transfer {progress.transfer_id}"
    )


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Bluetooth sharing companion")
    parser.add_argument(
        "--version", action="version", version=f"%(prog)s {__version__}"
    )
    subparsers = parser.add_subparsers(dest="command")

    scan = subparsers.add_parser("ble-scan", help="find the BLE peripheral")
    scan.add_argument("--timeout", type=float, default=10.0)

    ping = subparsers.add_parser("ble-ping", help="send a BLE ping")
    ping.add_argument("--address", default=None)
    ping.add_argument("--timeout", type=float, default=10.0)

    discover = subparsers.add_parser(
        "discover", help="discover Bluetooth devices via BlueZ"
    )
    discover.add_argument("--timeout", type=float, default=10.0)

    pair = subparsers.add_parser("pair", help="pair and trust a device")
    pair.add_argument("--address", required=True)

    forget = subparsers.add_parser("forget", help="forget a trusted device")
    forget.add_argument("--address", required=True)

    rfcomm = subparsers.add_parser(
        "rfcomm-server", help="accept RFCOMM file transfers"
    )
    rfcomm.add_argument("--channel", type=int, default=24)
    rfcomm.add_argument(
        "--uuid",
        default="d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10",
    )
    rfcomm.add_argument("--download-dir", default=None)

    send_file = subparsers.add_parser(
        "send-file", help="send a file to the Android peer"
    )
    send_file.add_argument("--address", required=True, help="trusted peer address")
    send_file.add_argument("--path", required=True, help="file to send")
    send_file.add_argument(
        "--timeout", type=float, default=10.0, help="BLE scan/connect timeout"
    )
    send_file.add_argument(
        "--connect-timeout",
        type=float,
        default=30.0,
        help="seconds to wait for the peer to open RFCOMM",
    )
    send_file.add_argument(
        "--max-size-mib",
        type=int,
        default=100,
        help="maximum file size in MiB",
    )
    send_file.add_argument(
        "--download-dir",
        default=None,
        help="directory for files received while waiting",
    )
    return parser


def main() -> None:
    parser = _build_parser()
    args = parser.parse_args()
    handlers = {
        "ble-scan": _ble_scan,
        "ble-ping": _ble_ping,
        "discover": _pair_command,
        "pair": _pair_command,
        "forget": _pair_command,
        "rfcomm-server": _rfcomm_server,
        "send-file": _send_file,
    }
    handler = handlers.get(args.command)
    if handler is None:
        parser.print_help()
        return

    logging.basicConfig(level=logging.INFO, format="%(levelname)s: %(message)s")
    try:
        asyncio.run(handler(args))
    except KeyboardInterrupt:
        pass
    except Exception as exc:
        print(f"error: {exc}", file=sys.stderr)
        raise SystemExit(1) from exc


if __name__ == "__main__":
    main()
