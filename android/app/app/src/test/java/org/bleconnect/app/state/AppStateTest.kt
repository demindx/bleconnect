package org.bleconnect.app.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateTest {
    @Test
    fun errorCodesAreSurfacedAndClearedForTheUi() {
        val state = AppState()
        assertNull(state.lastError.value)

        state.setError("hash_mismatch")
        assertEquals("hash_mismatch", state.lastError.value)

        state.clearError()
        assertNull(state.lastError.value)
    }

    @Test
    fun sessionReadyIsExposedToTheUi() {
        val state = AppState()
        assertTrue(!state.sessionReady.value)
        state.setSessionReady(true)
        assertTrue(state.sessionReady.value)
    }

    @Test
    fun errorCodesDoNotClearTheSessionReadyFlag() {
        // Specification: only the session-ending codes end the session, and
        // that happens through the link close - reporting an error alone
        // never flips the ready flag the interface shows.
        val state = AppState()
        state.setSessionReady(true)

        state.setError("hash_mismatch")
        assertTrue(state.sessionReady.value)
        state.clearError()
        assertTrue(state.sessionReady.value)

        state.setError("protocol_error")
        assertTrue(state.sessionReady.value)
    }

    @Test
    fun logNeverAcceptsMoreThanTheCap() {
        val state = AppState()
        for (index in 0 until 600) {
            state.log("test", "entry $index")
        }
        val entries = state.log.value
        assertEquals(500, entries.size)
        // Newest entries survive.
        assertEquals("entry 599", entries.last().message)
    }

    @Test
    fun connectionStatesRoundTrip() {
        val state = AppState()
        assertEquals(ConnectionStatus.OFFLINE, state.connection.value)
        state.setConnection(ConnectionStatus.ADVERTISING)
        assertEquals(ConnectionStatus.ADVERTISING, state.connection.value)
        state.setConnection(ConnectionStatus.CONNECTED)
        assertEquals(ConnectionStatus.CONNECTED, state.connection.value)
    }
}
