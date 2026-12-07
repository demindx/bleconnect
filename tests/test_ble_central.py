import asyncio

import pytest

from bleconnect.adapters.linux.ble_central import (
    BleCentralLink,
    acquire_att_mtu,
)
from bleconnect.ble_protocol import (
    BLE_CLIPBOARD_CHARACTERISTIC_UUID,
    BLE_CONTROL_CHARACTERISTIC_UUID,
    MessageAssembler,
    decode_frame,
    encode_frame,
    encode_packet_chunks,
)
from bleconnect.messages import FIND_PHONE, control_packet
from bleconnect.protocol import Packet, ProtocolError


class FakeTransport:
    def __init__(self, mtu: int = 23) -> None:
        self._mtu = mtu
        self.connected = False
        self.writes: list[tuple[str, bytes]] = []
        self.notify: dict[str, callable] = {}
        self.disconnect_handler = None

    @property
    def mtu_size(self) -> int:
        return self._mtu

    async def connect(self) -> None:
        self.connected = True

    async def disconnect(self) -> None:
        self.connected = False

    async def write(self, characteristic: str, data: bytes) -> None:
        self.writes.append((characteristic, data))

    async def start_notify(self, characteristic, callback) -> None:
        self.notify[characteristic] = callback

    def set_disconnect_handler(self, handler) -> None:
        self.disconnect_handler = handler


def _assemble(writes: list[tuple[str, bytes]]) -> Packet:
    assembler = MessageAssembler()
    results = [assembler.add(decode_frame(data)) for _, data in writes]
    return results[-1]


def test_connect_subscribes_to_both_characteristics() -> None:
    async def scenario() -> None:
        transport = FakeTransport(mtu=517)
        link = BleCentralLink(transport)
        await link.connect()

        assert transport.connected is True
        assert link.mtu_size == 517
        assert set(transport.notify) == {
            BLE_CONTROL_CHARACTERISTIC_UUID,
            BLE_CLIPBOARD_CHARACTERISTIC_UUID,
        }

    asyncio.run(scenario())


def test_send_control_packet_is_chunked_on_control_characteristic() -> None:
    async def scenario() -> None:
        transport = FakeTransport(mtu=23)
        link = BleCentralLink(transport)
        await link.connect()
        packet = control_packet(FIND_PHONE, {"duration_s": 30, "volume": 1.0})

        await link.send(packet)

        assert transport.writes
        assert all(
            characteristic == BLE_CONTROL_CHARACTERISTIC_UUID
            for characteristic, _ in transport.writes
        )
        assert _assemble(transport.writes) == packet

    asyncio.run(scenario())


def test_send_clipboard_packet_uses_clipboard_characteristic() -> None:
    async def scenario() -> None:
        transport = FakeTransport(mtu=23)
        link = BleCentralLink(transport)
        await link.connect()
        packet = Packet("clipboard", {"text": "hello" * 20})

        await link.send(packet)

        assert all(
            characteristic == BLE_CLIPBOARD_CHARACTERISTIC_UUID
            for characteristic, _ in transport.writes
        )
        assert _assemble(transport.writes) == packet

    asyncio.run(scenario())


def test_receive_reassembles_frames_from_notifications() -> None:
    async def scenario() -> None:
        transport = FakeTransport(mtu=23)
        link = BleCentralLink(transport)
        await link.connect()
        packet = Packet("clipboard", {"text": "abcdefghijklmno"})
        frames = encode_packet_chunks(packet, 9, 23)
        callback = transport.notify[BLE_CLIPBOARD_CHARACTERISTIC_UUID]

        for frame in frames:
            callback(encode_frame(frame))

        assert await asyncio.wait_for(link.receive(), 1) == packet

    asyncio.run(scenario())


def test_disconnect_unblocks_receive() -> None:
    async def scenario() -> None:
        transport = FakeTransport()
        link = BleCentralLink(transport)
        await link.connect()

        transport.disconnect_handler()

        with pytest.raises(ConnectionError):
            await asyncio.wait_for(link.receive(), 1)

    asyncio.run(scenario())


def test_unsupported_packet_is_rejected() -> None:
    async def scenario() -> None:
        link = BleCentralLink(FakeTransport())
        await link.connect()
        with pytest.raises(ProtocolError):
            await link.send(Packet("file_offer", {}))

    asyncio.run(scenario())


def test_close_rejects_later_sends() -> None:
    async def scenario() -> None:
        link = BleCentralLink(FakeTransport())
        await link.connect()
        await link.close()
        with pytest.raises(ConnectionError):
            await link.send(control_packet(FIND_PHONE))

    asyncio.run(scenario())


def test_negotiated_mtu_reaches_the_chunker() -> None:
    async def scenario() -> None:
        transport = FakeTransport(mtu=517)
        link = BleCentralLink(transport)
        await link.connect()

        assert link.mtu_size == 517
        packet = Packet("clipboard", {"text": "z" * 600})
        await link.send(packet)

        frames = [decode_frame(data) for _, data in transport.writes]
        assert [len(frame.payload) for frame in frames] == [504, 96]
        assert b"".join(frame.payload for frame in frames).decode() == "z" * 600
        await link.close()

        # An unknown MTU keeps the safe default of ten payload bytes.
        default_transport = FakeTransport(mtu=23)
        default_link = BleCentralLink(default_transport)
        await default_link.connect()
        assert default_link.mtu_size == 23
        await default_link.send(packet)
        first = decode_frame(default_transport.writes[0][1])
        assert len(first.payload) == 10
        await default_link.close()

    asyncio.run(scenario())


def test_incomplete_reassembly_slot_expires() -> None:
    async def scenario() -> None:
        transport = FakeTransport(mtu=23)
        link = BleCentralLink(
            transport, expire_interval=0.02, reassembly_timeout=0.05
        )
        await link.connect()

        # Twelve bytes need two chunks; deliver only the first one.
        frames = encode_packet_chunks(
            Packet("clipboard", {"text": "abcdefghijkl"}), 1, 23
        )
        callback = transport.notify[BLE_CLIPBOARD_CHARACTERISTIC_UUID]
        callback(encode_frame(frames[0]))
        assert link._assembler.pending_count == 1

        await asyncio.sleep(0.1)
        assert link._assembler.pending_count == 0

        await link.close()
        leaked = [
            task
            for task in asyncio.all_tasks()
            if task is not asyncio.current_task() and not task.done()
        ]
        assert leaked == []

    asyncio.run(scenario())


def test_acquire_att_mtu_uses_the_backend_api_when_present() -> None:
    class Backend:
        def __init__(self) -> None:
            self.calls = 0

        async def _acquire_mtu(self) -> None:
            self.calls += 1

    class Client:
        def __init__(self, backend: Backend) -> None:
            self._backend = backend

    backend = Backend()
    asyncio.run(acquire_att_mtu(Client(backend)))
    assert backend.calls == 1

    # Backends without the API are a no-op.
    asyncio.run(acquire_att_mtu(object()))


def test_acquire_att_mtu_swallows_backend_failures() -> None:
    class Boom:
        async def _acquire_mtu(self) -> None:
            raise RuntimeError("not bonded")

    class Client:
        _backend = Boom()

    # Best effort: the default MTU stays in place instead of crashing.
    asyncio.run(acquire_att_mtu(Client()))
