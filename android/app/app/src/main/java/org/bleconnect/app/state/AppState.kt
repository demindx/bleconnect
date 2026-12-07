package org.bleconnect.app.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.bleconnect.app.transfer.ClipboardSendOutcome
import org.bleconnect.app.transfer.TransferProgress

enum class ConnectionStatus { OFFLINE, ADVERTISING, CONNECTED, ERROR }

data class LogEntry(val timeMs: Long, val tag: String, val message: String)

/**
 * Pattern: Observer (StateFlow)
 * Where: state/AppState.kt (this file); collected by the Compose UI and by
 *        service/BleConnectService.kt for the notification.
 * Why: the UI, the foreground service, and the session share one process, so
 *      coroutine flows deliver state without polling, without a Binder, and
 *      without an event bus; every writer is a single session thread.
 * Rejected alternative: binding the Activity to the service with a Binder or
 *     broadcasting updates - both add IPC machinery for a same-process app.
 */
class AppState {
    private val _connection = MutableStateFlow(ConnectionStatus.OFFLINE)
    val connection: StateFlow<ConnectionStatus> = _connection.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _clipboardEnabled = MutableStateFlow(true)
    val clipboardEnabled: StateFlow<Boolean> = _clipboardEnabled.asStateFlow()

    private val _peerAddress = MutableStateFlow<String?>(null)
    val peerAddress: StateFlow<String?> = _peerAddress.asStateFlow()

    private val _clipboardOutcome = MutableStateFlow<ClipboardSendOutcome?>(null)
    val clipboardOutcome: StateFlow<ClipboardSendOutcome?> = _clipboardOutcome.asStateFlow()

    private val _transfer = MutableStateFlow<TransferProgress?>(null)
    val transfer: StateFlow<TransferProgress?> = _transfer.asStateFlow()

    private val _findPhoneRinging = MutableStateFlow(false)
    val findPhoneRinging: StateFlow<Boolean> = _findPhoneRinging.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _sessionReady = MutableStateFlow(false)
    val sessionReady: StateFlow<Boolean> = _sessionReady.asStateFlow()

    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    val log: StateFlow<List<LogEntry>> = _log.asStateFlow()

    fun setConnection(status: ConnectionStatus) {
        _connection.value = status
    }

    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
    }

    fun setClipboardEnabled(enabled: Boolean) {
        _clipboardEnabled.value = enabled
    }

    fun setPeer(address: String?) {
        _peerAddress.value = address
    }

    fun setClipboardOutcome(outcome: ClipboardSendOutcome?) {
        _clipboardOutcome.value = outcome
    }

    fun setTransfer(progress: TransferProgress?) {
        _transfer.value = progress
    }

    fun setFindPhoneRinging(ringing: Boolean) {
        _findPhoneRinging.value = ringing
    }

    /** Surface a specification section 14 error code in the UI. */
    fun setError(code: String) {
        _lastError.value = code
    }

    fun clearError() {
        _lastError.value = null
    }

    fun setSessionReady(ready: Boolean) {
        _sessionReady.value = ready
    }

    /**
     * Append a log line. Callers must never pass clipboard text, file
     * contents, or file names (specification 15.2).
     */
    fun log(tag: String, message: String) {
        _log.update { current ->
            val next = current + LogEntry(System.currentTimeMillis(), tag, message)
            if (next.size > MAX_LOG_ENTRIES) next.drop(next.size - MAX_LOG_ENTRIES) else next
        }
    }

    companion object {
        private const val MAX_LOG_ENTRIES = 500
    }
}
