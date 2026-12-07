import asyncio

import pytest

from bleconnect.application.file_transfer_service import (
    FileTransferService,
    TransferError,
    TransferState,
)
from bleconnect.application.session import (
    PacketDispatcher,
    Session,
    SessionInfo,
)
from bleconnect.messages import PING, PONG, control_packet
from bleconnect.protocol import Packet
from tests.support import (
    MemoryFileSource,
    MemorySinkFactory,
    paired_links,
)


def _info() -> SessionInfo:
    return SessionInfo(
        app_version="0.1.0",
        device_name="linux-host",
        capabilities=("clipboard", "file", "find_phone"),
    )


def _hello_body(protocol: object) -> dict[str, object]:
    return {
        "protocol": protocol,
        "app_version": "0.42.0",
        "device_name": "Pixel",
        "capabilities": ["clipboard"],
    }


async def _wait_until(predicate, timeout: float = 1.0) -> None:
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    while not predicate():
        assert loop.time() < deadline, "condition was not met in time"
        await asyncio.sleep(0.01)


def test_dispatcher_routes_by_type() -> None:
    async def scenario() -> None:
        dispatcher = PacketDispatcher()
        received: list[Packet] = []

        async def handle(packet: Packet) -> None:
            received.append(packet)

        dispatcher.register("ping", handle)
        assert await dispatcher.dispatch(Packet("ping", {"ts": 1})) is True
        assert await dispatcher.dispatch(Packet("pong", {})) is False
        assert received == [Packet("ping", {"ts": 1})]

    asyncio.run(scenario())


def test_dispatcher_rejects_duplicate_registration() -> None:
    dispatcher = PacketDispatcher()
    dispatcher.register("ping", lambda packet: None)
    try:
        dispatcher.register("ping", lambda packet: None)
    except ValueError:
        return
    raise AssertionError("duplicate registration was accepted")


def test_session_dispatches_received_packet_and_stops() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        dispatcher = PacketDispatcher()
        received = asyncio.Event()
        packets: list[Packet] = []

        async def handle(packet: Packet) -> None:
            packets.append(packet)
            received.set()

        dispatcher.register("find_phone", handle)
        stop = asyncio.Event()
        session = Session(link, dispatcher, info=_info())
        task = asyncio.create_task(session.run(stop))

        probe = Packet("find_phone", {"duration_s": 7, "volume": 1.0})
        await peer.send(probe)
        await asyncio.wait_for(received.wait(), 1)
        stop.set()
        await asyncio.wait_for(task, 1)

        assert packets == [probe]

    asyncio.run(scenario())


def test_run_sends_hello_exactly_once() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        session = Session(link, PacketDispatcher(), info=_info())
        stop = asyncio.Event()
        task = asyncio.create_task(session.run(stop))

        hello = await asyncio.wait_for(peer.incoming.get(), 1)
        assert hello.type == "hello"
        await asyncio.sleep(0.05)
        assert peer.incoming.empty()

        stop.set()
        await asyncio.wait_for(task, 1)

    asyncio.run(scenario())


def test_hello_produces_hello_ack_with_the_same_members() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        dispatcher = PacketDispatcher()
        session = Session(link, dispatcher, info=_info())

        await dispatcher.dispatch(Packet("hello", _hello_body(1)))

        reply = await asyncio.wait_for(peer.incoming.get(), 1)
        assert reply.type == "hello_ack"
        assert list(reply.body) == [
            "protocol",
            "app_version",
            "device_name",
            "capabilities",
        ]
        assert reply.body == {
            "protocol": 1,
            "app_version": "0.1.0",
            "device_name": "linux-host",
            "capabilities": ["clipboard", "file", "find_phone"],
        }
        # Only receiving hello_ack marks the session ready, not answering.
        assert session.ready is False

    asyncio.run(scenario())


def test_hello_ack_marks_session_ready() -> None:
    async def scenario() -> None:
        link, _peer = paired_links()
        dispatcher = PacketDispatcher()
        session = Session(link, dispatcher, info=_info())
        assert session.ready is False

        await dispatcher.dispatch(Packet("hello_ack", _hello_body(1)))

        assert session.ready is True

    asyncio.run(scenario())


def _expect_greeting_rejection(body: dict[str, object], code: str) -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        dispatcher = PacketDispatcher()
        session = Session(link, dispatcher, info=_info())

        await dispatcher.dispatch(Packet("hello", body))

        reply = await asyncio.wait_for(peer.incoming.get(), 1)
        assert reply == Packet("error", {"code": code})
        assert link.closed is True
        assert session.ready is False

    asyncio.run(scenario())


def test_greeting_missing_protocol_answers_protocol_error_and_closes() -> None:
    _expect_greeting_rejection(
        {"app_version": "1.0", "device_name": "Pixel", "capabilities": []},
        "protocol_error",
    )


def test_greeting_non_integer_protocol_answers_protocol_error_and_closes() -> None:
    _expect_greeting_rejection(_hello_body("1"), "protocol_error")


def test_greeting_boolean_protocol_answers_protocol_error_and_closes() -> None:
    _expect_greeting_rejection(_hello_body(True), "protocol_error")


def test_greeting_unsupported_protocol_answers_unsupported_version_and_closes() -> None:
    for protocol in (2, 0):
        _expect_greeting_rejection(_hello_body(protocol), "unsupported_version")


def test_greeting_with_malformed_members_answers_protocol_error_and_closes() -> None:
    malformed = [
        {"protocol": 1},
        {"protocol": 1, "app_version": 7, "device_name": "P", "capabilities": []},
        {"protocol": 1, "app_version": "1.0", "device_name": None, "capabilities": []},
        {"protocol": 1, "app_version": "1.0", "device_name": "P", "capabilities": "clipboard"},
        {"protocol": 1, "app_version": "1.0", "device_name": "P", "capabilities": ["clipboard", 5]},
        # Malformed members take precedence over an unsupported version.
        {"protocol": 2, "app_version": 7, "device_name": "P", "capabilities": []},
    ]
    for body in malformed:
        _expect_greeting_rejection(body, "protocol_error")


def test_traffic_before_handshake_still_flows() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        session = Session(link, PacketDispatcher(), info=_info())

        stop = asyncio.Event()
        task = asyncio.create_task(session.run(stop))

        # The handshake starts with our hello, but is not a gate: a ping
        # arriving before hello_ack is dispatched and answered normally.
        hello = await asyncio.wait_for(peer.incoming.get(), 1)
        assert hello.type == "hello"
        assert session.ready is False

        await peer.send(control_packet(PING, {"ts": 99}))
        reply = await asyncio.wait_for(peer.incoming.get(), 1)
        assert reply == Packet("pong", {"ts": 99})
        assert session.ready is False

        await peer.send(Packet("hello_ack", _hello_body(1)))
        await _wait_until(lambda: session.ready)
        assert session.ready is True

        stop.set()
        await asyncio.wait_for(task, 1)

    asyncio.run(scenario())


def test_error_records_code_and_marks_session_failed() -> None:
    async def scenario() -> None:
        link, _peer = paired_links()
        dispatcher = PacketDispatcher()
        session = Session(link, dispatcher, info=_info())
        await dispatcher.dispatch(Packet("hello_ack", _hello_body(1)))
        assert session.ready is True

        await dispatcher.dispatch(
            Packet("error", {"code": "busy", "message": "other transfer"})
        )

        assert session.failed is True
        assert session.last_error == "busy"
        # Only session-ending codes clear the ready flag (spec 9.3).
        assert session.ready is True
        assert link.closed is False

    asyncio.run(scenario())


def test_error_hook_receives_the_code() -> None:
    async def scenario() -> None:
        link, _peer = paired_links()
        dispatcher = PacketDispatcher()
        seen: list[str] = []
        session = Session(
            link, dispatcher, info=_info(), on_error=seen.append
        )

        await dispatcher.dispatch(Packet("error", {"code": "invalid_offset"}))

        assert seen == ["invalid_offset"]
        assert session.failed is True
        assert session.last_error == "invalid_offset"

    asyncio.run(scenario())


def test_ble_error_aborts_the_active_transfer() -> None:
    async def scenario() -> None:
        ble_link, _ble_peer = paired_links()
        send_link, phone = paired_links()
        service = FileTransferService(send_link, MemorySinkFactory())
        dispatcher = PacketDispatcher()
        session = Session(
            ble_link, dispatcher, info=_info(), on_error=service.receive_error
        )

        task = asyncio.create_task(
            service.send(MemoryFileSource("doc.txt", b"x"))
        )
        offer = await asyncio.wait_for(phone.receive(), 1)
        assert offer.type == "file_offer"

        # The phone reports the failure over BLE while the send is active.
        await dispatcher.dispatch(Packet("error", {"code": "invalid_offset"}))

        with pytest.raises(TransferError) as error:
            await asyncio.wait_for(task, 1)
        assert error.value.code == "invalid_offset"
        assert service.state is TransferState.FAILED
        assert service.last_error == "invalid_offset"
        assert session.failed is True

    asyncio.run(scenario())


def test_session_answers_ping_with_matching_ts() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        dispatcher = PacketDispatcher()
        Session(link, dispatcher, info=_info())

        await dispatcher.dispatch(control_packet(PING, {"ts": 42}))
        reply = await asyncio.wait_for(peer.incoming.get(), 1)
        assert reply == Packet("pong", {"ts": 42})
        assert link.closed is False

    asyncio.run(scenario())


def test_session_answers_ping_without_integer_ts_with_empty_pong() -> None:
    async def scenario() -> None:
        for body in ({}, {"ts": "later"}, {"ts": True}):
            link, peer = paired_links()
            dispatcher = PacketDispatcher()
            Session(link, dispatcher, info=_info())

            await dispatcher.dispatch(control_packet(PING, body))

            reply = await asyncio.wait_for(peer.incoming.get(), 1)
            assert reply == Packet("pong", {})
            assert link.closed is False

    asyncio.run(scenario())


def test_heartbeat_pings_and_pong_keeps_the_link_alive() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        session = Session(
            link,
            PacketDispatcher(),
            info=_info(),
            ping_interval=0.05,
            pong_timeout=0.2,
        )
        stop = asyncio.Event()
        task = asyncio.create_task(session.run(stop))

        # run() announces itself with hello first.
        hello = await asyncio.wait_for(peer.receive(), 2)
        assert hello.type == "hello"

        # Six ping/pong rounds take longer than pong_timeout; answering
        # every ping keeps the link alive.
        for _ in range(6):
            ping = await asyncio.wait_for(peer.receive(), 2)
            assert ping.type == "ping"
            assert isinstance(ping.body["ts"], int)
            assert not isinstance(ping.body["ts"], bool)
            await peer.send(
                control_packet(PONG, {"ts": ping.body["ts"]})
            )

        assert session.failed is False
        assert link.closed is False

        stop.set()
        await asyncio.wait_for(task, 2)

    asyncio.run(scenario())


def test_heartbeat_marks_link_lost_without_pong() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        session = Session(
            link,
            PacketDispatcher(),
            info=_info(),
            ping_interval=0.05,
            pong_timeout=0.15,
        )
        stop = asyncio.Event()
        task = asyncio.create_task(session.run(stop))

        hello = await asyncio.wait_for(peer.receive(), 2)
        assert hello.type == "hello"
        first_ping = await asyncio.wait_for(peer.receive(), 2)
        assert first_ping.type == "ping"
        await asyncio.wait_for(task, 2)

        assert session.failed is True
        assert session.last_error == "timeout"
        assert session.ready is False
        assert link.closed is True
        leaked = [
            pending
            for pending in asyncio.all_tasks()
            if pending is not asyncio.current_task() and not pending.done()
        ]
        assert leaked == []

    asyncio.run(scenario())


def test_session_ending_error_closes_the_link() -> None:
    async def scenario() -> None:
        for code in ("protocol_error", "unsupported_version"):
            link, _peer = paired_links()
            dispatcher = PacketDispatcher()
            hook_saw_closed: list[bool] = []
            session = Session(
                link,
                dispatcher,
                info=_info(),
                on_error=lambda error_code: hook_saw_closed.append(link.closed),
            )
            await dispatcher.dispatch(Packet("hello_ack", _hello_body(1)))
            assert session.ready is True

            await dispatcher.dispatch(Packet("error", {"code": code}))

            assert session.failed is True
            assert session.last_error == code
            assert session.ready is False
            # The hook ran (so its frames were transmitted) before the close.
            assert hook_saw_closed == [False]
            assert link.closed is True

    asyncio.run(scenario())


def test_other_error_codes_keep_the_link_open() -> None:
    async def scenario() -> None:
        for code in ("busy", "hash_mismatch", "timeout"):
            link, _peer = paired_links()
            dispatcher = PacketDispatcher()
            session = Session(link, dispatcher, info=_info())

            await dispatcher.dispatch(Packet("error", {"code": code}))

            assert session.failed is True
            assert session.last_error == code
            assert link.closed is False

    asyncio.run(scenario())


def test_error_with_non_string_code_is_protocol_error_and_closes() -> None:
    async def scenario() -> None:
        for bad_code in (5, None, True, 3.14):
            link, _peer = paired_links()
            dispatcher = PacketDispatcher()
            session = Session(link, dispatcher, info=_info())
            await dispatcher.dispatch(Packet("hello_ack", _hello_body(1)))

            await dispatcher.dispatch(Packet("error", {"code": bad_code}))

            # A non-string code is a malformed message (spec 14).
            assert session.last_error == "protocol_error", bad_code
            assert session.failed is True
            assert session.ready is False
            assert link.closed is True

    asyncio.run(scenario())


def test_error_with_unknown_string_code_keeps_the_link_open() -> None:
    async def scenario() -> None:
        for unknown in ("disk exploded", "future_code_from_newer_peer"):
            link, _peer = paired_links()
            dispatcher = PacketDispatcher()
            session = Session(link, dispatcher, info=_info())
            await dispatcher.dispatch(Packet("hello_ack", _hello_body(1)))

            await dispatcher.dispatch(Packet("error", {"code": unknown}))

            # An unknown string comes from a newer peer: reported as
            # transfer_failed, never session-ending (spec 14).
            assert session.last_error == "transfer_failed", unknown
            assert session.failed is True
            assert session.ready is True
            assert link.closed is False

    asyncio.run(scenario())


def test_pong_without_matching_ts_is_ignored() -> None:
    async def scenario() -> None:
        clock = [1000.0]
        link, _peer = paired_links()
        dispatcher = PacketDispatcher()
        session = Session(link, dispatcher, info=_info(), clock=lambda: clock[0])
        session._outstanding_ping_ts = 111

        clock[0] = 1001.0
        await dispatcher.dispatch(control_packet(PONG, {"ts": 222}))
        assert session._last_pong == 1000.0  # mismatched ts: ignored

        await dispatcher.dispatch(control_packet(PONG, {"ts": True}))
        assert session._last_pong == 1000.0  # non-integer ts: ignored

        await dispatcher.dispatch(control_packet(PONG, {"ts": 111}))
        assert session._last_pong == 1001.0  # matching ts: accepted
        assert session._outstanding_ping_ts is None

        clock[0] = 1002.0
        await dispatcher.dispatch(control_packet(PONG, {"ts": 111}))
        assert session._last_pong == 1001.0  # no outstanding ping: ignored

    asyncio.run(scenario())
