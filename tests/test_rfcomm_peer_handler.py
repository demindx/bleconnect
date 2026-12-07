import asyncio

from bleconnect.__main__ import _serve_rfcomm_peer
from bleconnect.messages import (
    ERROR,
    PING,
    PONG,
    control_packet,
    file_packet,
)
from tests.support import MemorySinkFactory, paired_links


async def _wait_until(predicate, timeout: float = 2.0) -> None:
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    while not predicate():
        assert loop.time() < deadline, "condition was not met in time"
        await asyncio.sleep(0.01)


def test_ping_is_answered_with_pong_carrying_the_same_ts() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF", link, MemorySinkFactory(), idle_timeout=0.5
            )
        )

        await peer.send(control_packet(PING, {"ts": 1234567890}))
        reply = await asyncio.wait_for(peer.receive(), 1)
        assert reply.type == PONG
        assert reply.body == {"ts": 1234567890}

        # A ping without ts is still answered with a pong.
        await peer.send(control_packet(PING, {}))
        reply = await asyncio.wait_for(peer.receive(), 1)
        assert reply.type == PONG
        assert reply.body == {}

        # The handler exits once the peer goes silent past the idle timeout.
        await asyncio.wait_for(handler, 3)

    asyncio.run(scenario())


def test_unknown_control_message_is_ignored() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF", link, MemorySinkFactory(), idle_timeout=0.5
            )
        )

        await peer.send(control_packet("find_phone_stop", {}))
        # The handler must ignore it: the next ping still gets its pong.
        await peer.send(control_packet(PING, {"ts": 2}))
        reply = await asyncio.wait_for(peer.receive(), 1)
        assert reply.type == PONG
        assert reply.body == {"ts": 2}

        await asyncio.wait_for(handler, 3)

    asyncio.run(scenario())


def test_error_aborts_the_active_transfer_with_the_code() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        sink_factory = MemorySinkFactory()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF", link, sink_factory, idle_timeout=0.5
            )
        )

        await peer.send(
            file_packet(
                "file_offer",
                {"transfer_id": "t-1", "name": "a.txt", "size": 10},
            )
        )
        accept = await asyncio.wait_for(peer.receive(), 1)
        assert accept.type == "file_accept"
        assert accept.body == {"transfer_id": "t-1", "offset": 0}

        await peer.send(
            file_packet("file_chunk", {"transfer_id": "t-1", "offset": 0}, b"0123")
        )
        await peer.send(control_packet(ERROR, {"code": "hash_mismatch"}))

        # The partial file is deleted and the abort travels back as
        # file_cancel carrying the same code.
        cancel = await asyncio.wait_for(peer.receive(), 1)
        assert cancel.type == "file_cancel"
        assert cancel.body == {"transfer_id": "t-1", "reason": "hash_mismatch"}

        sink = sink_factory.sinks[0]
        assert sink.aborted is True
        assert bytes(sink.data) == b""

        await asyncio.wait_for(handler, 3)

    asyncio.run(scenario())


def test_silent_peer_is_disconnected_after_the_idle_timeout() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF", link, MemorySinkFactory(), idle_timeout=0.05
            )
        )

        await asyncio.wait_for(handler, 2)

        assert link.closed is True
        assert peer.closed is False

    asyncio.run(scenario())


def test_peer_that_keeps_sending_packets_is_not_disconnected() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF", link, MemorySinkFactory(), idle_timeout=0.2
            )
        )

        # Five ping/pong rounds over ~0.5 s: each silent gap is below the
        # idle timeout, and the whole run exceeds it, so only per-packet
        # activity keeps the link open.
        for index in range(5):
            await peer.send(control_packet(PING, {"ts": index}))
            reply = await asyncio.wait_for(peer.receive(), 2)
            assert reply.type == PONG
            assert reply.body == {"ts": index}
            await asyncio.sleep(0.1)

        assert handler.done() is False
        assert link.closed is False

        # Silence after the last packet finally closes the link.
        await asyncio.wait_for(handler, 3)
        assert link.closed is True

    asyncio.run(scenario())


def test_ping_without_integer_ts_is_answered_with_empty_pong() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF", link, MemorySinkFactory(), idle_timeout=0.5
            )
        )

        for body in ({}, {"ts": "soon"}, {"ts": True}):
            await peer.send(control_packet(PING, body))
            reply = await asyncio.wait_for(peer.receive(), 1)
            assert reply.type == PONG
            assert reply.body == {}

        # The link stays open: a bad ts is never an error.
        await peer.send(control_packet(PING, {"ts": 7}))
        reply = await asyncio.wait_for(peer.receive(), 1)
        assert reply.body == {"ts": 7}

        await asyncio.wait_for(handler, 3)

    asyncio.run(scenario())


def test_session_ending_error_closes_the_rfcomm_link() -> None:
    async def scenario() -> None:
        for code in ("protocol_error", "unsupported_version"):
            link, peer = paired_links()
            handler = asyncio.create_task(
                _serve_rfcomm_peer(
                    "AA:BB:CC:DD:EE:FF",
                    link,
                    MemorySinkFactory(),
                    idle_timeout=5.0,
                )
            )

            await peer.send(control_packet(ERROR, {"code": code}))
            await asyncio.wait_for(handler, 2)

            assert link.closed is True

    asyncio.run(scenario())


def test_other_error_keeps_the_rfcomm_link_open() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF",
                link,
                MemorySinkFactory(),
                idle_timeout=0.5,
            )
        )

        await peer.send(control_packet(ERROR, {"code": "hash_mismatch"}))
        await asyncio.sleep(0.05)

        assert handler.done() is False
        assert link.closed is False

        # The connection keeps serving after a non-ending error.
        await peer.send(control_packet(PING, {"ts": 1}))
        reply = await asyncio.wait_for(peer.receive(), 1)
        assert reply.type == PONG
        assert link.closed is False

        # Only the idle timeout ends this connection.
        await asyncio.wait_for(handler, 3)

    asyncio.run(scenario())


def test_error_with_non_string_code_closes_the_rfcomm_link() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF", link, MemorySinkFactory(), idle_timeout=5.0
            )
        )

        # An unusable code is protocol_error, which ends the session.
        await peer.send(control_packet(ERROR, {"code": 5}))
        await asyncio.wait_for(handler, 2)

        assert link.closed is True

    asyncio.run(scenario())


def test_error_with_unknown_string_code_keeps_the_rfcomm_link_open() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        handler = asyncio.create_task(
            _serve_rfcomm_peer(
                "AA:BB:CC:DD:EE:FF", link, MemorySinkFactory(), idle_timeout=0.5
            )
        )

        await peer.send(control_packet(ERROR, {"code": "made_up_code"}))
        await asyncio.sleep(0.05)

        # transfer_failed does not end the session: still serving.
        assert handler.done() is False
        assert link.closed is False
        await peer.send(control_packet(PING, {"ts": 3}))
        reply = await asyncio.wait_for(peer.receive(), 1)
        assert reply.type == PONG
        assert link.closed is False

        await asyncio.wait_for(handler, 3)

    asyncio.run(scenario())
