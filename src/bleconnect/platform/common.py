"""Shared composition logic used by platform builders.

Pattern: Factory / Composition Root
Where: src/bleconnect/platform/common.py and platform/linux.py
Why: concrete adapters, the session and the facade are wired in exactly one
     place per platform, so application and presentation code receive ports
     through constructors and never import BlueZ, bleak or Qt.
Rejected alternative: services constructing their own adapters (platform
     imports would leak into the core) or a dependency-injection container
     (two composition roots do not justify the indirection).
"""

from __future__ import annotations

from ..application.clipboard_service import ClipboardService
from ..application.file_transfer_service import FileTransferService
from ..application.pairing_service import PairingService
from ..application.ports import ClipboardPort, ClipboardWatcher, PacketLink
from ..application.session import PacketDispatcher, Session, SessionInfo
from ..messages import CLIPBOARD
from ..presentation.app_controller import AppController


def build_app(
    *,
    control_link: PacketLink,
    clipboard: ClipboardPort,
    files: FileTransferService | None = None,
    pairing: PairingService | None = None,
    watcher: ClipboardWatcher | None = None,
    session_info: SessionInfo | None = None,
) -> AppController:
    """Assemble the core application from injected platform adapters."""
    clipboard_service = ClipboardService(clipboard, control_link)
    session: Session | None = None
    if session_info is not None:
        dispatcher = PacketDispatcher()
        dispatcher.register(CLIPBOARD, clipboard_service.handle_packet)
        session = Session(
            control_link,
            dispatcher,
            info=session_info,
            on_error=files.receive_error if files is not None else None,
        )
    return AppController(
        control_link,
        clipboard_service,
        files=files,
        pairing=pairing,
        watcher=watcher,
        session=session,
    )
