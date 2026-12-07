"""Pending outgoing transfer waiting for the peer to open RFCOMM (spec 9.4).

Pattern: Registry + concurrent send/receive
Where: src/bleconnect/application/pending_transfers.py
Why: the BLE `file_incoming` wake hint and the incoming RFCOMM connection
     arrive at different times on different transports, so the send must be
     registered before the hint and claimed when the connection lands; the
     send itself must race a receive loop because `file_accept` and
     `file_result` arrive on the same link while `send()` waits for them.
Rejected alternative: running the receive loop before or after `send()` —
     `send()` blocks waiting for `file_accept`, so sequential execution
     deadlocks; embedding the pending state inside `BluezRfcommServer` would
     hide it in an adapter and make it untestable without BlueZ.
"""

from __future__ import annotations

import asyncio
import time
from collections.abc import Callable
from dataclasses import dataclass

from ..messages import FILE_INCOMING, control_packet
from ..protocol import Packet
from .file_transfer_service import (
    FileTransferService,
    TransferError,
    TransferProgress,
)
from .ports import FileSource, PacketLink

DEFAULT_CONNECT_TIMEOUT = 30.0


@dataclass
class PendingTransfer:
    """One outgoing transfer not yet claimed by an RFCOMM connection."""

    transfer_id: str
    source: FileSource
    address: str
    result: asyncio.Future[TransferProgress]

    async def wait(self, timeout: float = DEFAULT_CONNECT_TIMEOUT) -> TransferProgress:
        """Return the transfer result, or fail when the peer never connects."""
        try:
            return await asyncio.wait_for(self.result, timeout)
        except TimeoutError as exc:
            raise TransferError(
                "timeout", "the peer did not open an RFCOMM connection"
            ) from exc


class PendingTransferRegistry:
    """Hold the registered send and the active transfer for one peer."""

    def __init__(self) -> None:
        self._pending: dict[str, PendingTransfer] = {}
        self._active: FileTransferService | None = None

    def register(
        self, *, transfer_id: str, source: FileSource, address: str
    ) -> PendingTransfer:
        if not isinstance(transfer_id, str) or not transfer_id:
            raise ValueError("transfer_id must be a non-empty string")
        if not isinstance(address, str) or not address:
            raise ValueError("address must be a non-empty string")
        if self._pending:
            raise TransferError("busy", "another outgoing transfer is pending")
        pending = PendingTransfer(
            transfer_id,
            source,
            address.upper(),
            asyncio.get_running_loop().create_future(),
        )
        self._pending[transfer_id] = pending
        return pending

    def take(self, address: str) -> PendingTransfer | None:
        """Claim the registered send when the named peer connects."""
        target = address.upper()
        for transfer_id, pending in tuple(self._pending.items()):
            if pending.address == target:
                del self._pending[transfer_id]
                return pending
        return None

    def abandon(self, transfer_id: str) -> None:
        """Drop a registered send that will never start."""
        self._pending.pop(transfer_id, None)

    def bind_active(self, transfers: FileTransferService) -> None:
        """Publish the service that owns the running send."""
        if self._active is not None:
            raise TransferError("busy", "a transfer is already active")
        self._active = transfers

    def unbind_active(self) -> None:
        self._active = None

    async def abort(self, code: object) -> None:
        """Abort the active send with a wire error code (spec 8.6, 9.3)."""
        if self._active is not None:
            await self._active.receive_error(code)


async def start_outgoing_transfer(
    *,
    control_link: PacketLink,
    registry: PendingTransferRegistry,
    transfer_id: str,
    source: FileSource,
    address: str,
) -> PendingTransfer:
    """Register the send, then wake the peer with `file_incoming` (spec 9.4)."""
    pending = registry.register(
        transfer_id=transfer_id, source=source, address=address
    )
    try:
        await control_link.send(
            control_packet(FILE_INCOMING, {"transfer_id": transfer_id})
        )
    except BaseException:
        registry.abandon(transfer_id)
        raise
    return pending


class ActivityLink:
    """PacketLink decorator that records the last send/receive activity.

    The RFCOMM idle timer (spec 9.1) must count outgoing packets too, so a
    long transfer is not dropped while the peer only reads.
    """

    def __init__(
        self,
        inner: PacketLink,
        *,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._inner = inner
        self._clock = clock
        self.last_activity = clock()

    def idle_for(self) -> float:
        return self._clock() - self.last_activity

    async def send(self, packet: Packet) -> None:
        await self._inner.send(packet)
        self.last_activity = self._clock()

    async def receive(self) -> Packet:
        packet = await self._inner.receive()
        self.last_activity = self._clock()
        return packet

    async def close(self) -> None:
        await self._inner.close()


async def run_pending_send(
    pending: PendingTransfer,
    link: ActivityLink,
    transfers: FileTransferService,
    *,
    idle_timeout: float | None = None,
) -> TransferProgress:
    """Run the send while concurrently reading `file_accept`/`file_result`."""
    send_task = asyncio.create_task(
        transfers.send(pending.source, transfer_id=pending.transfer_id)
    )
    receive_task = asyncio.create_task(
        _receive_while_sending(link, transfers, idle_timeout)
    )
    try:
        done, _ = await asyncio.wait(
            {send_task, receive_task}, return_when=asyncio.FIRST_COMPLETED
        )
        if send_task in done:
            progress = send_task.result()
        else:
            await receive_task  # raises the receive-side failure
            raise ConnectionError("RFCOMM link closed while sending")
    except BaseException as exc:
        if not pending.result.done():
            pending.result.set_exception(exc)
            # Retrieve now: an abandoned future must not warn at GC.
            pending.result.exception()
        raise
    else:
        if not pending.result.done():
            pending.result.set_result(progress)
        return progress
    finally:
        send_task.cancel()
        receive_task.cancel()
        await asyncio.gather(send_task, receive_task, return_exceptions=True)
        await transfers.close()


async def _receive_while_sending(
    link: ActivityLink,
    transfers: FileTransferService,
    idle_timeout: float | None,
) -> None:
    while True:
        if idle_timeout is None:
            packet = await link.receive()
        else:
            remaining = idle_timeout - link.idle_for()
            if remaining <= 0:
                raise ConnectionError(
                    "RFCOMM link had no activity during the transfer"
                )
            try:
                packet = await asyncio.wait_for(link.receive(), remaining)
            except TimeoutError as exc:
                raise ConnectionError(
                    "RFCOMM link had no activity during the transfer"
                ) from exc
        await transfers.handle_packet(packet)
