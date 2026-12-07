import asyncio

import pytest

from bleconnect.__main__ import _serve_rfcomm_peer
from bleconnect.application.file_transfer_service import (
    FileTransferService,
    TransferError,
    TransferState,
)
from bleconnect.application.pending_transfers import (
    ActivityLink,
    PendingTransferRegistry,
    run_pending_send,
    start_outgoing_transfer,
)
from bleconnect.messages import FILE_INCOMING, control_packet, file_packet
from bleconnect.protocol import Packet
from tests.support import MemoryFileSource, MemorySinkFactory, paired_links

ADDRESS = "aa:bb:cc:dd:ee:ff"


def test_registry_claims_pending_by_canonical_address() -> None:
    async def scenario() -> None:
        registry = PendingTransferRegistry()
        pending = registry.register(
            transfer_id="t-1",
            source=MemoryFileSource("a.txt", b"x"),
            address=ADDRESS,
        )

        with pytest.raises(TransferError) as error:
            registry.register(
                transfer_id="t-2",
                source=MemoryFileSource("b.txt", b"y"),
                address=ADDRESS,
            )
        assert error.value.code == "busy"

        assert registry.take("11:22:33:44:55:66") is None
        assert registry.take("AA:BB:CC:DD:EE:FF") is pending
        assert registry.take(ADDRESS) is None

        registry.register(
            transfer_id="t-3",
            source=MemoryFileSource("c.txt", b"z"),
            address=ADDRESS,
        )
        registry.abandon("t-3")
        assert registry.take(ADDRESS) is None

    asyncio.run(scenario())


def test_start_outgoing_transfer_sends_the_wake_hint() -> None:
    async def scenario() -> None:
        ble_link, phone_ble = paired_links()
        registry = PendingTransferRegistry()

        pending = await start_outgoing_transfer(
            control_link=ble_link,
            registry=registry,
            transfer_id="t-hint",
            source=MemoryFileSource("hi.txt", b"hello"),
            address=ADDRESS,
        )

        hint = await asyncio.wait_for(phone_ble.receive(), 1)
        assert hint == control_packet(FILE_INCOMING, {"transfer_id": "t-hint"})
        assert pending.transfer_id == "t-hint"
        # Still registered until the RFCOMM connection claims it.
        assert registry.take(ADDRESS) is pending

    asyncio.run(scenario())


def test_start_outgoing_transfer_abandons_the_pending_when_ble_fails() -> None:
    async def scenario() -> None:
        class FailingLink:
            async def send(self, packet: Packet) -> None:
                raise ConnectionError("BLE is gone")

            async def receive(self) -> Packet:
                raise AssertionError("not used")

            async def close(self) -> None:
                pass

        registry = PendingTransferRegistry()
        with pytest.raises(ConnectionError):
            await start_outgoing_transfer(
                control_link=FailingLink(),
                registry=registry,
                transfer_id="t-fail",
                source=MemoryFileSource("hi.txt", b"hello"),
                address=ADDRESS,
            )
        assert registry.take(ADDRESS) is None

    asyncio.run(scenario())


def test_pending_wait_times_out_when_the_peer_never_connects() -> None:
    async def scenario() -> None:
        registry = PendingTransferRegistry()
        pending = registry.register(
            transfer_id="t-wait",
            source=MemoryFileSource("a.txt", b"x"),
            address=ADDRESS,
        )

        with pytest.raises(TransferError) as error:
            await pending.wait(timeout=0.05)
        assert error.value.code == "timeout"

    asyncio.run(scenario())


def test_hint_and_offer_share_the_transfer_id_and_send_does_not_deadlock() -> None:
    """The full spec 9.4 flow: receive loop and send run concurrently."""

    async def scenario() -> None:
        ble_link, phone_ble = paired_links()
        registry = PendingTransferRegistry()
        pending = await start_outgoing_transfer(
            control_link=ble_link,
            registry=registry,
            transfer_id="t-42",
            source=MemoryFileSource("hi.txt", b"hello world"),
            address=ADDRESS,
        )
        hint = await asyncio.wait_for(phone_ble.receive(), 1)
        assert hint.body == {"transfer_id": "t-42"}

        # The phone opens RFCOMM; the callback consults the registry.
        server_link, phone = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF",
                server_link,
                MemorySinkFactory(),
                registry=registry,
                idle_timeout=5.0,
            )
        )

        offer = await asyncio.wait_for(phone.receive(), 1)
        assert offer.type == "file_offer"
        assert offer.body["transfer_id"] == "t-42"
        assert offer.body["name"] == "hi.txt"

        # The phone answers on the same link while the send is in progress;
        # a sequential implementation would deadlock here.
        await phone.send(
            file_packet(
                "file_accept", {"transfer_id": "t-42", "offset": 0}
            )
        )
        received = bytearray()
        while True:
            packet = await asyncio.wait_for(phone.receive(), 3)
            if packet.type == "file_chunk":
                assert packet.body["offset"] == len(received)
                received += packet.payload
            elif packet.type == "file_complete":
                break
            else:
                raise AssertionError(f"unexpected packet: {packet.type}")
        assert bytes(received) == b"hello world"
        await phone.send(
            file_packet("file_result", {"transfer_id": "t-42", "ok": True})
        )

        progress = await pending.wait(timeout=3)
        assert progress.state is TransferState.COMPLETED
        assert progress.transfer_id == "t-42"
        await asyncio.wait_for(handler, 3)

    asyncio.run(scenario())


def test_peer_rejection_surfaces_through_the_pending_future() -> None:
    async def scenario() -> None:
        registry = PendingTransferRegistry()
        pending = registry.register(
            transfer_id="t-reject",
            source=MemoryFileSource("big.bin", b"x"),
            address=ADDRESS,
        )
        server_link, phone = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF",
                server_link,
                MemorySinkFactory(),
                registry=registry,
                idle_timeout=5.0,
            )
        )

        offer = await asyncio.wait_for(phone.receive(), 1)
        await phone.send(
            file_packet(
                "file_reject",
                {
                    "transfer_id": offer.body["transfer_id"],
                    "reason": "file_too_large",
                },
            )
        )

        with pytest.raises(TransferError) as error:
            await pending.wait(timeout=3)
        assert error.value.code == "file_too_large"
        await asyncio.wait_for(handler, 3)

    asyncio.run(scenario())


def test_outgoing_packets_count_as_idle_activity() -> None:
    """A long transfer is not dropped while the peer only reads."""

    class SlowSource:
        def __init__(self, name: str, data: bytes, delay: float) -> None:
            self._name = name
            self._data = data
            self._delay = delay

        @property
        def name(self) -> str:
            return self._name

        @property
        def size(self) -> int:
            return len(self._data)

        async def read_chunks(self, chunk_size: int):
            for index in range(0, len(self._data), chunk_size):
                await asyncio.sleep(self._delay)
                yield self._data[index : index + chunk_size]

    async def scenario() -> None:
        registry = PendingTransferRegistry()
        registry.register(
            transfer_id="t-slow",
            source=SlowSource("slow.bin", b"0123456789" * 3, 0.2),
            address=ADDRESS,
        )
        server_link, phone = paired_links()
        # The stream takes ~0.6 s with 0.2 s gaps; only our outgoing
        # chunks keep the 0.4 s idle timer from firing.
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF",
                server_link,
                MemorySinkFactory(),
                registry=registry,
                idle_timeout=0.4,
            )
        )

        offer = await asyncio.wait_for(phone.receive(), 1)
        assert offer.body["transfer_id"] == "t-slow"
        await phone.send(
            file_packet(
                "file_accept", {"transfer_id": "t-slow", "offset": 0}
            )
        )
        received = bytearray()
        while True:
            packet = await asyncio.wait_for(phone.receive(), 5)
            if packet.type == "file_chunk":
                received += packet.payload
            elif packet.type == "file_complete":
                break
            else:
                raise AssertionError(f"unexpected packet: {packet.type}")
        assert bytes(received) == b"0123456789" * 3
        await phone.send(
            file_packet("file_result", {"transfer_id": "t-slow", "ok": True})
        )

        pending = registry.take(ADDRESS)
        assert pending is None  # claimed by the handler already
        await asyncio.wait_for(handler, 5)

    asyncio.run(scenario())


def test_activity_link_records_send_and_receive_timestamps() -> None:
    async def scenario() -> None:
        clock = [100.0]

        def fake_clock() -> float:
            return clock[0]

        inner_link, peer = paired_links()
        tracker = ActivityLink(inner_link, clock=fake_clock)
        assert tracker.idle_for() == 0.0

        clock[0] = 130.0
        assert tracker.idle_for() == 30.0

        await tracker.send(control_packet("find_phone_stop", {}))
        assert tracker.idle_for() == 0.0

        clock[0] = 140.0
        await peer.send(control_packet("find_phone_stop", {}))
        await tracker.receive()
        assert tracker.idle_for() == 0.0

        await tracker.close()
        assert inner_link.closed is True

    asyncio.run(scenario())


def test_run_pending_send_rejects_when_idle_timeout_expires() -> None:
    async def scenario() -> None:
        registry = PendingTransferRegistry()
        pending = registry.register(
            transfer_id="t-idle",
            source=MemoryFileSource("a.txt", b"x"),
            address=ADDRESS,
        )
        link, phone = paired_links()
        tracker = ActivityLink(link)
        transfers = FileTransferService(tracker, MemorySinkFactory())

        task = asyncio.create_task(
            run_pending_send(pending, tracker, transfers, idle_timeout=0.05)
        )
        offer = await asyncio.wait_for(phone.receive(), 1)
        # The phone accepts but then stays silent; no further outgoing
        # activity happens while send() waits for file_result, so the idle
        # timer must abort the transfer.
        await phone.send(
            file_packet(
                "file_accept", {"transfer_id": offer.body["transfer_id"], "offset": 0}
            )
        )
        # Chunk + complete are sent immediately, then the result wait starts.
        with pytest.raises(ConnectionError):
            await asyncio.wait_for(task, 3)

    asyncio.run(scenario())
