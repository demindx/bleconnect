package org.bleconnect.app.rfcomm

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bleconnect.app.protocol.ERROR
import org.bleconnect.app.protocol.jsonObjectOf
import org.bleconnect.app.protocol.stringValue
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.state.AppState
import org.bleconnect.app.transfer.FileSink
import org.bleconnect.app.transfer.FileSinkFactory
import org.bleconnect.app.transfer.PacketLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferControllerTest {
    private class FakeLink : PacketLink {
        val incoming = Channel<Packet>(Channel.UNLIMITED)
        val closedSignal = CompletableDeferred<Unit>()
        private var closedFlag = false

        override val isClosed: Boolean
            get() = closedFlag

        override suspend fun send(packet: Packet) = Unit

        override suspend fun receive(): Packet = incoming.receive()

        override suspend fun close() {
            closedFlag = true
            incoming.close(IOException("link closed"))
            closedSignal.complete(Unit)
        }
    }

    private class UnusedSinkFactory : FileSinkFactory {
        override suspend fun create(name: String, size: Long): FileSink =
            throw UnsupportedOperationException("not used in these tests")
    }

    private fun controller(appState: AppState, link: FakeLink): TransferController =
        TransferController(
            appState = appState,
            sinkFactory = UnusedSinkFactory(),
            linkFactory = { link },
            sourceFactory = { _, _, _ -> throw UnsupportedOperationException("not used") },
        )

    private fun errorPacket(code: com.google.gson.JsonElement): Packet =
        Packet(ERROR, jsonObjectOf("code" to code))

    private fun errorPacket(code: String): Packet = errorPacket(stringValue(code))

    private suspend fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(10)
        }
    }

    @Test
    fun sessionEndingErrorClosesTheLinkAfterDelivery() = runBlocking {
        val link = FakeLink()
        val appState = AppState()
        val controller = controller(appState, link)

        controller.receiveFrom("AA:BB:CC:DD:EE:FF")
        link.incoming.send(errorPacket("protocol_error"))

        // The error is surfaced first...
        withTimeout(5_000) {
            while (appState.lastError.value != "protocol_error") delay(10)
        }
        // ...and then the link is closed (specification 9.3).
        withTimeout(5_000) { link.closedSignal.await() }
        assertTrue(link.isClosed)
        assertEquals("protocol_error", appState.lastError.value)

        controller.close()
    }

    @Test
    fun sessionEndingErrorUnsupportedVersionAlsoCloses() = runBlocking {
        val link = FakeLink()
        val appState = AppState()
        val controller = controller(appState, link)

        controller.receiveFrom("AA:BB:CC:DD:EE:FF")
        link.incoming.send(errorPacket("unsupported_version"))

        withTimeout(5_000) { link.closedSignal.await() }
        assertEquals("unsupported_version", appState.lastError.value)

        controller.close()
    }

    @Test
    fun otherErrorCodeKeepsTheLinkOpen() = runBlocking {
        val link = FakeLink()
        val appState = AppState()
        val controller = controller(appState, link)

        controller.receiveFrom("AA:BB:CC:DD:EE:FF")
        link.incoming.send(errorPacket("hash_mismatch"))

        waitUntil { appState.lastError.value == "hash_mismatch" }
        // Give the (must-not-run) close path a chance, then verify the link
        // is still alive and reporting the code (specification 9.3).
        delay(150)
        assertFalse(link.isClosed)
        assertEquals("hash_mismatch", appState.lastError.value)

        controller.close()
    }

    @Test
    fun nonStringErrorCodeClosesTheLinkWithProtocolError() = runBlocking {
        // A `code` that is not a string is a malformed message: coerced to
        // protocol_error, which ends the session and closes the RFCOMM link
        // after the delivery (specification 9.3).
        val link = FakeLink()
        val appState = AppState()
        val controller = controller(appState, link)

        controller.receiveFrom("AA:BB:CC:DD:EE:FF")
        link.incoming.send(
            errorPacket(com.google.gson.JsonPrimitive(42)),
        )

        withTimeout(5_000) {
            while (appState.lastError.value != "protocol_error") delay(10)
        }
        withTimeout(5_000) { link.closedSignal.await() }
        assertTrue(link.isClosed)
        assertEquals("protocol_error", appState.lastError.value)

        controller.close()
    }

    @Test
    fun unknownErrorCodeIsCoercedIntoTheVocabulary() = runBlocking {
        val link = FakeLink()
        val appState = AppState()
        val controller = controller(appState, link)

        controller.receiveFrom("AA:BB:CC:DD:EE:FF")
        link.incoming.send(errorPacket("brand_new_future_code"))

        waitUntil { appState.lastError.value != null }
        // A code outside specification 14 becomes transfer_failed, which is
        // not session-ending, so the link stays open.
        assertEquals("transfer_failed", appState.lastError.value)
        delay(100)
        assertFalse(link.isClosed)

        controller.close()
    }
}
