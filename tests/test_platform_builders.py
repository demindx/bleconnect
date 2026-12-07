import asyncio

from bleconnect import __version__
from bleconnect.platform.linux import build_linux_app, build_linux_session_info
from bleconnect.presentation.app_controller import AppController
from tests.support import MemoryClipboard, paired_links


def test_linux_builder_returns_controller() -> None:
    async def scenario() -> None:
        link, _ = paired_links()
        controller = build_linux_app(
            control_link=link, clipboard=MemoryClipboard("hello")
        )
        assert isinstance(controller, AppController)
        await controller.stop()

    asyncio.run(scenario())


def test_linux_builder_performs_handshake_on_start() -> None:
    async def scenario() -> None:
        link, peer = paired_links()
        controller = build_linux_app(
            control_link=link, clipboard=MemoryClipboard("hello")
        )

        await controller.start()
        hello = await asyncio.wait_for(peer.incoming.get(), 1)

        assert hello.type == "hello"
        assert list(hello.body) == [
            "protocol",
            "app_version",
            "device_name",
            "capabilities",
        ]
        assert hello.body["protocol"] == 1
        assert hello.body["app_version"] == __version__
        assert hello.body["device_name"] == build_linux_session_info().device_name
        assert hello.body["capabilities"] == ["clipboard", "file", "find_phone"]

        await controller.stop()

    asyncio.run(scenario())
