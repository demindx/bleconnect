#!/usr/bin/env python3
"""Linux-side BLE test client for the BLEConnect Android app.

Uses the shared Python reference implementation of the wire protocol: framed
characteristic values, the hello/hello_ack handshake, ping/pong, and a
clipboard frame.
"""

from __future__ import annotations

import argparse
import asyncio
import time

from bleak import BleakClient, BleakScanner

from bleconnect.ble_protocol import (
    MessageAssembler,
    decode_frame,
    encode_frame,
    encode_packet_chunks,
)
from bleconnect.messages import (
    CLIPBOARD,
    HELLO,
    HELLO_ACK,
    PING,
    PONG,
    clipboard_packet,
    control_packet,
)
from bleconnect.platform.linux import build_linux_session_info
from bleconnect.protocol import Packet, ProtocolError

SERVICE_UUID = "d37b4a31-8e74-4f36-9a01-7d3a8f7c2b10"
INFO_UUID = "d37b4a32-8e74-4f36-9a01-7d3a8f7c2b10"
CONTROL_UUID = "d37b4a33-8e74-4f36-9a01-7d3a8f7c2b10"
CLIPBOARD_UUID = "d37b4a34-8e74-4f36-9a01-7d3a8f7c2b10"


def _has_service(device, advertisement) -> bool:
    service_uuids = advertisement.service_uuids or []
    return SERVICE_UUID.lower() in {str(uuid).lower() for uuid in service_uuids}


async def _find(timeout: float):
    return await BleakScanner.find_device_by_filter(_has_service, timeout=timeout)


async def _wait_for(
    inbox: asyncio.Queue[Packet], wanted: str, timeout: float
) -> Packet | None:
    """Return the next packet of the wanted type, printing anything else."""
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    while True:
        remaining = deadline - loop.time()
        if remaining <= 0:
            return None
        try:
            packet = await asyncio.wait_for(inbox.get(), remaining)
        except TimeoutError:
            return None
        if packet.type == wanted:
            return packet
        print(f"waiting for {wanted}, got: {packet}")


async def _run(args) -> int:
    device = args.address or await _find(args.timeout)
    if device is None:
        print("BLEConnect Android app was not found. Is the service running and advertising?")
        return 1

    print(f"Connecting to {device}")
    async with BleakClient(device) as client:
        info = await client.read_gatt_char(INFO_UUID)
        print("info:", bytes(info).decode("utf-8", errors="replace"))

        inbox: asyncio.Queue[Packet] = asyncio.Queue()
        assembler = MessageAssembler()

        def on_frame(data: bytes) -> None:
            try:
                packet = assembler.add(decode_frame(data))
            except ProtocolError as exc:
                print(f"dropped frame: {exc}")
                return
            if packet is not None:
                inbox.put_nowait(packet)

        await client.start_notify(
            CONTROL_UUID, lambda _sender, data: on_frame(bytes(data))
        )
        await client.start_notify(
            CLIPBOARD_UUID, lambda _sender, data: on_frame(bytes(data))
        )

        mtu = getattr(client, "mtu_size", None) or 23
        message_id = 0

        async def write(packet: Packet) -> None:
            nonlocal message_id
            characteristic = (
                CLIPBOARD_UUID if packet.type == CLIPBOARD else CONTROL_UUID
            )
            for frame in encode_packet_chunks(packet, message_id, mtu):
                message_id = (message_id + 1) & 0xFFFFFFFF
                await client.write_gatt_char(
                    characteristic, encode_frame(frame), response=True
                )

        # Handshake: hello once, expect hello_ack (spec 8.6).
        await write(control_packet(HELLO, build_linux_session_info().body()))
        hello_ack = await _wait_for(inbox, HELLO_ACK, args.timeout)
        if hello_ack is None:
            print("warning: no hello_ack received; continuing anyway")
        else:
            print("handshake ok:", hello_ack.body)

        await write(control_packet(PING, {"ts": int(time.time() * 1000)}))
        pong = await _wait_for(inbox, PONG, args.timeout)
        if pong is None:
            print("warning: no pong received")
        else:
            print("pong:", pong.body)

        await write(clipboard_packet(args.text))
        print("sent clipboard text")

        try:
            packet = await asyncio.wait_for(inbox.get(), args.wait)
            print("notification:", packet)
        except TimeoutError:
            pass

    print("done")
    return 0


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "text",
        nargs="?",
        default="BLEConnect test clipboard from Linux",
        help="clipboard text to write",
    )
    parser.add_argument("--timeout", type=float, default=15.0)
    parser.add_argument("--wait", type=float, default=1.5)
    parser.add_argument("--address", default=None, help="skip scan and connect directly")
    args = parser.parse_args()
    raise SystemExit(asyncio.run(_run(args)))


if __name__ == "__main__":
    main()
