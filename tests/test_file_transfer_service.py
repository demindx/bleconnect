import asyncio
import hashlib

import pytest

from bleconnect.application.file_transfer_service import (
    MAX_CANCELLED_RETENTION,
    FileTransferService,
    TransferError,
    TransferState,
)
from bleconnect.messages import (
    ERROR,
    ERROR_CODES,
    FILE_ACCEPT,
    FILE_CANCEL,
    FILE_REJECT,
    FILE_RESULT,
    control_packet,
    file_packet,
)
from tests.support import (
    MemoryFileSource,
    MemorySinkFactory,
    MutatingLink,
    QueueLink,
    paired_links,
)


async def _pump(
    link: QueueLink, service: FileTransferService, stop: asyncio.Event
) -> None:
    try:
        while not stop.is_set():
            packet = await link.receive()
            await service.handle_packet(packet)
    except asyncio.CancelledError:
        pass


async def _run_transfer(
    sender: FileTransferService,
    receiver: FileTransferService,
    sender_link: QueueLink,
    receiver_link: QueueLink,
    source: MemoryFileSource,
):
    stop = asyncio.Event()
    tasks = [
        asyncio.create_task(_pump(sender_link, sender, stop)),
        asyncio.create_task(_pump(receiver_link, receiver, stop)),
    ]
    try:
        return await asyncio.wait_for(sender.send(source), timeout=5)
    finally:
        stop.set()
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


def test_send_and_receive_file() -> None:
    async def scenario() -> None:
        sender_link, receiver_link = paired_links()
        sender_factory = MemorySinkFactory()
        receiver_factory = MemorySinkFactory()
        sender = FileTransferService(
            sender_link, sender_factory, chunk_size=1024
        )
        receiver = FileTransferService(
            receiver_link, receiver_factory, chunk_size=1024
        )
        source = MemoryFileSource("hello.txt", b"hello world" * 1000)

        progress = await _run_transfer(
            sender, receiver, sender_link, receiver_link, source
        )

        assert progress.state is TransferState.COMPLETED
        assert sender.state is TransferState.COMPLETED
        assert receiver.state is TransferState.COMPLETED
        assert len(receiver_factory.sinks) == 1
        sink = receiver_factory.sinks[0]
        assert bytes(sink.data) == source.data
        assert sink.finished is True
        assert sink.sha256 == hashlib.sha256(source.data).hexdigest()

    asyncio.run(scenario())


def test_empty_file_transfers() -> None:
    async def scenario() -> None:
        sender_link, receiver_link = paired_links()
        sender = FileTransferService(sender_link, MemorySinkFactory())
        receiver = FileTransferService(receiver_link, MemorySinkFactory())
        source = MemoryFileSource("empty.bin", b"")

        progress = await _run_transfer(
            sender, receiver, sender_link, receiver_link, source
        )

        assert progress.state is TransferState.COMPLETED
        assert receiver.state is TransferState.COMPLETED

    asyncio.run(scenario())


def test_receiver_rejects_file_over_limit() -> None:
    async def scenario() -> None:
        sender_link, receiver_link = paired_links()
        sender = FileTransferService(
            sender_link, MemorySinkFactory(), max_bytes=10_000
        )
        receiver_factory = MemorySinkFactory()
        receiver = FileTransferService(
            receiver_link, receiver_factory, max_bytes=100
        )
        source = MemoryFileSource("large.bin", b"x" * 500)

        with pytest.raises(TransferError) as error:
            await _run_transfer(
                sender, receiver, sender_link, receiver_link, source
            )

        assert error.value.code == "file_too_large"
        assert receiver_factory.sinks == []

    asyncio.run(scenario())


def test_sender_rejects_file_over_limit_before_sending() -> None:
    async def scenario() -> None:
        sender_link, _ = paired_links()
        sender = FileTransferService(
            sender_link, MemorySinkFactory(), max_bytes=10
        )
        source = MemoryFileSource("large.bin", b"x" * 20)

        with pytest.raises(TransferError) as error:
            await sender.send(source)

        assert error.value.code == "file_too_large"

    asyncio.run(scenario())


def test_hash_mismatch_aborts_received_file() -> None:
    async def scenario() -> None:
        sender_link, receiver_link = paired_links()
        sender = FileTransferService(
            MutatingLink(sender_link, "0" * 64), MemorySinkFactory()
        )
        receiver_factory = MemorySinkFactory()
        receiver = FileTransferService(receiver_link, receiver_factory)
        source = MemoryFileSource("bad.bin", b"payload")

        with pytest.raises(TransferError) as error:
            await _run_transfer(
                sender, receiver, sender_link, receiver_link, source
            )

        assert error.value.code == "hash_mismatch"
        sink = receiver_factory.sinks[0]
        assert sink.aborted is True
        assert sink.finished is False
        assert bytes(sink.data) == b""

    asyncio.run(scenario())


def test_error_packet_aborts_active_send_with_the_received_code() -> None:
    async def scenario() -> None:
        sender_link, peer = paired_links()
        sender = FileTransferService(sender_link, MemorySinkFactory())
        task = asyncio.create_task(
            sender.send(MemoryFileSource("photo.png", b"payload"))
        )
        offer = await asyncio.wait_for(peer.receive(), 1)
        assert offer.type == "file_offer"

        await peer.send(control_packet(ERROR, {"code": "hash_mismatch"}))
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )

        with pytest.raises(TransferError) as error:
            await asyncio.wait_for(task, 1)
        assert error.value.code == "hash_mismatch"
        assert sender.state is TransferState.FAILED
        assert sender.last_error == "hash_mismatch"

        # The aborted send cleared its abort state: a fresh transfer works.
        task2 = asyncio.create_task(
            sender.send(MemoryFileSource("next.txt", b"next"))
        )
        second_offer = await asyncio.wait_for(peer.receive(), 1)
        assert second_offer.body["name"] == "next.txt"
        transfer_id = second_offer.body["transfer_id"]
        await peer.send(
            file_packet(FILE_ACCEPT, {"transfer_id": transfer_id, "offset": 0})
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )
        chunk = await asyncio.wait_for(peer.receive(), 1)
        assert chunk.type == "file_chunk"
        complete = await asyncio.wait_for(peer.receive(), 1)
        assert complete.type == "file_complete"
        await peer.send(
            file_packet(FILE_RESULT, {"transfer_id": transfer_id, "ok": True})
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )
        progress = await asyncio.wait_for(task2, 1)
        assert progress.state is TransferState.COMPLETED

    asyncio.run(scenario())


def test_reject_reason_free_text_falls_back_to_a_wire_code() -> None:
    async def scenario() -> None:
        sender_link, peer = paired_links()
        sender = FileTransferService(sender_link, MemorySinkFactory())
        task = asyncio.create_task(sender.send(MemoryFileSource("a.txt", b"x")))
        offer = await asyncio.wait_for(peer.receive(), 1)
        await peer.send(
            file_packet(
                FILE_REJECT,
                {
                    "transfer_id": offer.body["transfer_id"],
                    "reason": "not on my phone today",
                },
            )
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )

        with pytest.raises(TransferError) as error:
            await asyncio.wait_for(task, 1)
        assert error.value.code == "rejected"

    asyncio.run(scenario())


def test_file_result_error_free_text_falls_back_to_a_wire_code() -> None:
    async def scenario() -> None:
        sender_link, peer = paired_links()
        sender = FileTransferService(sender_link, MemorySinkFactory())
        task = asyncio.create_task(sender.send(MemoryFileSource("a.txt", b"x")))
        offer = await asyncio.wait_for(peer.receive(), 1)
        transfer_id = offer.body["transfer_id"]
        await peer.send(
            file_packet(FILE_ACCEPT, {"transfer_id": transfer_id, "offset": 0})
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )
        await asyncio.wait_for(peer.receive(), 1)  # file_chunk
        await asyncio.wait_for(peer.receive(), 1)  # file_complete
        await peer.send(
            file_packet(
                FILE_RESULT,
                {"transfer_id": transfer_id, "ok": False, "error": "disk exploded"},
            )
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )

        with pytest.raises(TransferError) as error:
            await asyncio.wait_for(task, 1)
        assert error.value.code == "transfer_failed"

    asyncio.run(scenario())


def test_reject_reason_wire_code_is_passed_through() -> None:
    async def scenario() -> None:
        sender_link, peer = paired_links()
        sender = FileTransferService(sender_link, MemorySinkFactory())
        task = asyncio.create_task(sender.send(MemoryFileSource("a.txt", b"x")))
        offer = await asyncio.wait_for(peer.receive(), 1)
        await peer.send(
            file_packet(
                FILE_REJECT,
                {"transfer_id": offer.body["transfer_id"], "reason": "file_too_large"},
            )
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )

        with pytest.raises(TransferError) as error:
            await asyncio.wait_for(task, 1)
        assert error.value.code == "file_too_large"

    asyncio.run(scenario())


async def _complete_send_with_result(
    sender: FileTransferService,
    sender_link: QueueLink,
    peer: QueueLink,
    ok_value: object,
) -> str:
    """Run one full send and return the error code of a failing result."""
    task = asyncio.create_task(sender.send(MemoryFileSource("a.txt", b"xyz")))
    offer = await asyncio.wait_for(peer.receive(), 1)
    transfer_id = offer.body["transfer_id"]
    await peer.send(
        file_packet(FILE_ACCEPT, {"transfer_id": transfer_id, "offset": 0})
    )
    await sender.handle_packet(await asyncio.wait_for(sender_link.receive(), 1))
    await asyncio.wait_for(peer.receive(), 1)  # file_chunk
    await asyncio.wait_for(peer.receive(), 1)  # file_complete
    await peer.send(
        file_packet(FILE_RESULT, {"transfer_id": transfer_id, "ok": ok_value})
    )
    await sender.handle_packet(
        await asyncio.wait_for(sender_link.receive(), 1)
    )
    with pytest.raises(TransferError) as error:
        await asyncio.wait_for(task, 1)
    return error.value.code


def test_file_accept_with_offset_zero_proceeds() -> None:
    async def scenario() -> None:
        sender_link, receiver_link = paired_links()
        sender = FileTransferService(
            sender_link, MemorySinkFactory(), chunk_size=1024
        )
        receiver = FileTransferService(receiver_link, MemorySinkFactory())
        source = MemoryFileSource("note.txt", b"payload-bytes")

        progress = await _run_transfer(
            sender, receiver, sender_link, receiver_link, source
        )

        assert progress.state is TransferState.COMPLETED

    asyncio.run(scenario())


def test_file_accept_with_nonzero_offset_aborts_with_invalid_offset() -> None:
    async def scenario() -> None:
        sender_link, peer = paired_links()
        sender = FileTransferService(sender_link, MemorySinkFactory())
        task = asyncio.create_task(sender.send(MemoryFileSource("a.txt", b"x")))
        offer = await asyncio.wait_for(peer.receive(), 1)
        await peer.send(
            file_packet(
                FILE_ACCEPT,
                {"transfer_id": offer.body["transfer_id"], "offset": 5},
            )
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )

        with pytest.raises(TransferError) as error:
            await asyncio.wait_for(task, 1)
        assert error.value.code == "invalid_offset"
        assert sender.state is TransferState.FAILED
        # No chunks and no cancellation frame were sent after the offer.
        assert peer.incoming.empty()
        # No pending response future was left behind: a fresh transfer works.
        task2 = asyncio.create_task(
            sender.send(MemoryFileSource("b.txt", b"next"))
        )
        second_offer = await asyncio.wait_for(peer.receive(), 1)
        transfer_id = second_offer.body["transfer_id"]
        await peer.send(
            file_packet(FILE_ACCEPT, {"transfer_id": transfer_id, "offset": 0})
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )
        await asyncio.wait_for(peer.receive(), 1)  # file_chunk
        await asyncio.wait_for(peer.receive(), 1)  # file_complete
        await peer.send(
            file_packet(FILE_RESULT, {"transfer_id": transfer_id, "ok": True})
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )
        progress = await asyncio.wait_for(task2, 1)
        assert progress.state is TransferState.COMPLETED

    asyncio.run(scenario())


def test_file_accept_without_offset_member_is_rejected() -> None:
    async def scenario() -> None:
        sender_link, peer = paired_links()
        sender = FileTransferService(sender_link, MemorySinkFactory())
        task = asyncio.create_task(sender.send(MemoryFileSource("a.txt", b"x")))
        offer = await asyncio.wait_for(peer.receive(), 1)
        await peer.send(
            file_packet(FILE_ACCEPT, {"transfer_id": offer.body["transfer_id"]})
        )
        await sender.handle_packet(
            await asyncio.wait_for(sender_link.receive(), 1)
        )

        with pytest.raises(TransferError) as error:
            await asyncio.wait_for(task, 1)
        assert error.value.code == "invalid_offset"
        assert sender.state is TransferState.FAILED
        assert peer.incoming.empty()

    asyncio.run(scenario())


def test_file_result_non_boolean_ok_is_a_failure_with_a_wire_code() -> None:
    async def scenario() -> None:
        for ok_value in (1, "true", None):
            sender_link, peer = paired_links()
            sender = FileTransferService(sender_link, MemorySinkFactory())
            code = await _complete_send_with_result(
                sender, sender_link, peer, ok_value
            )
            assert code in ERROR_CODES, (ok_value, code)
            assert code == "transfer_failed"
            assert sender.state is TransferState.FAILED

    asyncio.run(scenario())


def test_send_rejects_invalid_names_before_touching_the_link() -> None:
    async def scenario() -> None:
        for name in ("", ".", "..", "a/b.txt", "tab\tname", "x" * 256):
            sender_link, peer = paired_links()
            sender = FileTransferService(sender_link, MemorySinkFactory())
            with pytest.raises(TransferError) as error:
                await sender.send(MemoryFileSource(name, b"x"))
            assert error.value.code == "invalid_name", name
            assert peer.incoming.empty(), name

    asyncio.run(scenario())


def test_immediate_answer_during_offer_send_does_not_wait() -> None:
    """The waiter is armed before the offer goes on the wire (spec 9.4)."""

    async def scenario() -> None:
        class ImmediateAnswerLink(QueueLink):
            async def send(self, packet) -> None:
                await super().send(packet)
                if packet.type == "file_offer":
                    self.incoming.put_nowait(
                        file_packet(
                            FILE_ACCEPT,
                            {
                                "transfer_id": packet.body["transfer_id"],
                                "offset": 0,
                            },
                        )
                    )
                    # Yield so the pump resolves the future while send() is
                    # still in flight; an unarmed waiter would lose it.
                    await asyncio.sleep(0)
                elif packet.type == "file_complete":
                    self.incoming.put_nowait(
                        file_packet(
                            FILE_RESULT,
                            {
                                "transfer_id": packet.body["transfer_id"],
                                "ok": True,
                            },
                        )
                    )
                    await asyncio.sleep(0)

        sender_link = ImmediateAnswerLink()
        peer = QueueLink()
        sender_link.connect(peer)
        peer.connect(sender_link)
        sender = FileTransferService(sender_link, MemorySinkFactory())
        stop = asyncio.Event()

        async def pump() -> None:
            try:
                while not stop.is_set():
                    packet = await sender_link.receive()
                    await sender.handle_packet(packet)
            except (ConnectionError, asyncio.CancelledError):
                pass

        pump_task = asyncio.create_task(pump())
        try:
            progress = await asyncio.wait_for(
                sender.send(MemoryFileSource("fast.txt", b"payload")), 2
            )
        finally:
            stop.set()
            pump_task.cancel()
            await asyncio.gather(pump_task, return_exceptions=True)

        assert progress.state is TransferState.COMPLETED

    asyncio.run(scenario())


def test_cancelled_transfer_ids_are_bounded() -> None:
    async def scenario() -> None:
        sender_link, _peer = paired_links()
        sender = FileTransferService(sender_link, MemorySinkFactory())

        total = MAX_CANCELLED_RETENTION * 3
        for index in range(total):
            await sender.handle_packet(
                file_packet(
                    FILE_CANCEL,
                    {"transfer_id": f"ghost-{index}", "reason": "cancelled"},
                )
            )

        assert len(sender._cancelled) == MAX_CANCELLED_RETENTION
        assert f"ghost-{total - 1}" in sender._cancelled
        assert "ghost-0" not in sender._cancelled

    asyncio.run(scenario())


def test_receive_error_coercion_split() -> None:
    async def scenario() -> None:
        sender_link, _peer = paired_links()
        service = FileTransferService(sender_link, MemorySinkFactory())

        await service.receive_error("hash_mismatch")
        assert service.last_error == "hash_mismatch"

        await service.receive_error("made_up_code")
        assert service.last_error == "transfer_failed"

        await service.receive_error(5)
        assert service.last_error == "protocol_error"

    asyncio.run(scenario())
