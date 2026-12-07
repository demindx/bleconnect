"""Packet dispatch, session handshake, heartbeat, and the receive loop.

Pattern: State via dispatcher handlers
Where: src/bleconnect/application/session.py (Session handlers)
Why: the handshake, heartbeat, and error handling must run on both platforms
     without Bluetooth in tests; registering hello/hello_ack/ping/pong/error
     handlers on the application-level PacketDispatcher keeps version
     negotiation, liveness, and error reporting inside the application layer
     and reuses the one receive loop that already feeds clipboard packets.
Rejected alternative: a dedicated handshake state machine class with its own
     receive loop — it would duplicate Session.run and force the composition
     roots to wire two loops per link for a handful of message exchanges.
"""

from __future__ import annotations

import asyncio
import inspect
import time
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from enum import Enum

from ..messages import (
    ERROR,
    HELLO,
    HELLO_ACK,
    PING,
    PONG,
    coerce_incoming_error_code,
    control_packet,
    pong_body,
)
from ..protocol import Packet
from .ports import PacketLink

PacketHandler = Callable[[Packet], Awaitable[None] | None]
ErrorHook = Callable[[str], Awaitable[None] | None]

#: Codes that mean the session cannot continue: a received `error` carrying
#: one of them closes the link after the code is reported (spec 9.3).
SESSION_ENDING_ERROR_CODES = frozenset({"protocol_error", "unsupported_version"})

#: The supported BLE session protocol version (spec 8.6).
SESSION_PROTOCOL_VERSION = 1
#: Heartbeat cadence and liveness budget (spec 7.3).
PING_INTERVAL = 15.0
PONG_TIMEOUT = 45.0


class ConnectionState(Enum):
    STOPPED = "stopped"
    SCANNING = "scanning"
    CONNECTING = "connecting"
    CONNECTED = "connected"
    BACKOFF = "backoff"
    ERROR = "error"


def greeting_rejection_code(greeting: object) -> str | None:
    """Return the error code rejecting a greeting, or None when it is valid.

    All four members are required (spec 8.6): `protocol` is an integer
    (booleans do not count), `app_version` and `device_name` are strings, and
    `capabilities` is an array of strings. Any violation is a malformed
    greeting answered with `protocol_error`; only a well-formed greeting with
    a `protocol` other than the supported version yields
    `unsupported_version`.
    """
    if not isinstance(greeting, dict):
        return "protocol_error"
    protocol = greeting.get("protocol")
    if not isinstance(protocol, int) or isinstance(protocol, bool):
        return "protocol_error"
    if not isinstance(greeting.get("app_version"), str):
        return "protocol_error"
    if not isinstance(greeting.get("device_name"), str):
        return "protocol_error"
    capabilities = greeting.get("capabilities")
    if not isinstance(capabilities, list) or not all(
        isinstance(capability, str) for capability in capabilities
    ):
        return "protocol_error"
    if protocol != SESSION_PROTOCOL_VERSION:
        return "unsupported_version"
    return None


@dataclass(frozen=True)
class SessionInfo:
    """The local identity announced by the session handshake (spec 8.6)."""

    app_version: str
    device_name: str
    capabilities: tuple[str, ...]

    def __post_init__(self) -> None:
        if not isinstance(self.app_version, str) or not self.app_version:
            raise ValueError("app_version must be a non-empty string")
        if not isinstance(self.device_name, str) or not self.device_name:
            raise ValueError("device_name must be a non-empty string")
        if not isinstance(self.capabilities, tuple):
            object.__setattr__(self, "capabilities", tuple(self.capabilities))
        if not self.capabilities or not all(
            isinstance(capability, str) and capability
            for capability in self.capabilities
        ):
            raise ValueError("capabilities must be non-empty strings")

    def body(self) -> dict[str, object]:
        """Return the hello body with the required member order (spec 8.8)."""
        return {
            "protocol": SESSION_PROTOCOL_VERSION,
            "app_version": self.app_version,
            "device_name": self.device_name,
            "capabilities": list(self.capabilities),
        }


class PacketDispatcher:
    """Route packets by type without coupling services to a transport."""

    def __init__(self) -> None:
        self._handlers: dict[str, PacketHandler] = {}

    def register(self, packet_type: str, handler: PacketHandler) -> None:
        if not packet_type:
            raise ValueError("packet type must not be empty")
        if packet_type in self._handlers:
            raise ValueError(f"handler already registered for {packet_type}")
        self._handlers[packet_type] = handler

    def unregister(self, packet_type: str) -> None:
        self._handlers.pop(packet_type, None)

    async def dispatch(self, packet: Packet) -> bool:
        handler = self._handlers.get(packet.type)
        if handler is None:
            return False
        result = handler(packet)
        if inspect.isawaitable(result):
            await result
        return True


class Session:
    """Receive packets from one link, handshake, and keep the link alive."""

    def __init__(
        self,
        link: PacketLink,
        dispatcher: PacketDispatcher,
        *,
        info: SessionInfo,
        on_error: ErrorHook | None = None,
        ping_interval: float = PING_INTERVAL,
        pong_timeout: float = PONG_TIMEOUT,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if ping_interval <= 0 or pong_timeout <= 0:
            raise ValueError("heartbeat intervals must be positive")
        self._link = link
        self._dispatcher = dispatcher
        self._info = info
        self._on_error_hook = on_error
        self._ping_interval = ping_interval
        self._pong_timeout = pong_timeout
        self._clock = clock
        self._ready = False
        self._failed = False
        self._last_error: str | None = None
        self._hello_sent = False
        self._last_ping = clock()
        self._last_pong = clock()
        self._outstanding_ping_ts: int | None = None
        dispatcher.register(HELLO, self._on_hello)
        dispatcher.register(HELLO_ACK, self._on_hello_ack)
        dispatcher.register(PING, self._on_ping)
        dispatcher.register(PONG, self._on_pong)
        dispatcher.register(ERROR, self._on_error)

    @property
    def ready(self) -> bool:
        """True once the peer confirmed the handshake with hello_ack."""
        return self._ready

    @property
    def failed(self) -> bool:
        """True once the peer reported an error or the link was lost."""
        return self._failed

    @property
    def last_error(self) -> str | None:
        """The wire error code reported by the peer or by the lost link."""
        return self._last_error

    async def send(self, packet: Packet) -> None:
        await self._link.send(packet)

    async def run(self, stop_event: asyncio.Event) -> None:
        await self._send_hello_once()
        try:
            while not stop_event.is_set():
                receive_task = asyncio.create_task(self._link.receive())
                stop_task = asyncio.create_task(stop_event.wait())
                beat_task = asyncio.create_task(self._wait_for_beat())
                try:
                    done, pending = await asyncio.wait(
                        {receive_task, stop_task, beat_task},
                        return_when=asyncio.FIRST_COMPLETED,
                    )
                except asyncio.CancelledError:
                    for task in (receive_task, stop_task, beat_task):
                        task.cancel()
                    await asyncio.gather(
                        receive_task, stop_task, beat_task,
                        return_exceptions=True,
                    )
                    raise
                for task in pending:
                    task.cancel()
                await asyncio.gather(*pending, return_exceptions=True)

                if stop_task in done:
                    return
                if receive_task in done:
                    await self._dispatcher.dispatch(receive_task.result())
                if beat_task in done:
                    if beat_task.result() == "lost":
                        self._ready = False
                        self._failed = True
                        self._last_error = "timeout"
                        await self.close()
                        return
                    self._last_ping = self._clock()
                    # ts is epoch milliseconds (spec 8.6); the injected
                    # monotonic clock is only used for scheduling. The
                    # outstanding ts is armed before the send so a fast pong
                    # cannot be ignored.
                    ping_ts = int(time.time() * 1000)
                    self._outstanding_ping_ts = ping_ts
                    await self.send(control_packet(PING, {"ts": ping_ts}))
        except (ConnectionError, asyncio.IncompleteReadError, OSError):
            # A closed link ends the session quietly (for example after a
            # greeting rejection or a lost heartbeat).
            return

    async def close(self) -> None:
        await self._link.close()

    async def _send_hello_once(self) -> None:
        if self._hello_sent:
            return
        self._hello_sent = True
        await self.send(control_packet(HELLO, self._info.body()))

    async def _on_hello(self, packet: Packet) -> None:
        rejection = greeting_rejection_code(packet.body)
        if rejection is not None:
            await self._reject_greeting(rejection)
            return
        await self.send(control_packet(HELLO_ACK, self._info.body()))

    async def _on_hello_ack(self, packet: Packet) -> None:
        rejection = greeting_rejection_code(packet.body)
        if rejection is not None:
            await self._reject_greeting(rejection)
            return
        self._ready = True

    async def _reject_greeting(self, code: str) -> None:
        await self.send(control_packet(ERROR, {"code": code}))
        await self.close()

    async def _on_ping(self, packet: Packet) -> None:
        """Answer a ping with a pong echoing ts (spec 8.6); never an error."""
        await self.send(control_packet(PONG, pong_body(packet.body)))

    async def _on_pong(self, packet: Packet) -> None:
        """Accept only a pong that matches the outstanding ping (spec 8.6)."""
        if self._outstanding_ping_ts is None:
            return
        ts = packet.body.get("ts")
        if (
            not isinstance(ts, int)
            or isinstance(ts, bool)
            or ts != self._outstanding_ping_ts
        ):
            return
        self._outstanding_ping_ts = None
        self._last_pong = self._clock()

    async def _on_error(self, packet: Packet) -> None:
        """Record a peer error and abort the active transfer (spec 8.6).

        An unusable code is protocol_error, matching the Android side. Only
        the session-ending codes clear the ready flag or close the link; any
        other code is reported and the session keeps running (spec 9.3).
        The hook (and any frame it transmits, such as file_cancel) runs
        before the link closes.
        """
        code = coerce_incoming_error_code(packet.body.get("code"))
        self._failed = True
        self._last_error = code
        ends_session = code in SESSION_ENDING_ERROR_CODES
        if ends_session:
            self._ready = False
        if self._on_error_hook is not None:
            result = self._on_error_hook(code)
            if inspect.isawaitable(result):
                await result
        if ends_session:
            await self.close()

    def _next_beat_in(self) -> float:
        now = self._clock()
        next_ping = self._last_ping + self._ping_interval
        lost_at = self._last_pong + self._pong_timeout
        return max(0.0, min(next_ping, lost_at) - now)

    async def _wait_for_beat(self) -> str:
        """Sleep until the next heartbeat deadline and report the action."""
        delay = self._next_beat_in()
        if delay > 0:
            await asyncio.sleep(delay)
        if self._clock() - self._last_pong >= self._pong_timeout:
            return "lost"
        return "ping"
