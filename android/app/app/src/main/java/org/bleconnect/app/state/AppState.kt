package org.bleconnect.app.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.bleconnect.app.transfer.ClipboardSendOutcome
import org.bleconnect.app.transfer.TransferProgress

enum class ConnectionStatus { OFFLINE, CONNECTING, CONNECTED, ERROR }

data class BondedPeer(val address: String, val name: String)

data class RemoteCommand(val id: String, val name: String)

data class CommandFeedback(val commandId: String, val ok: Boolean, val message: String)

data class LogEntry(val timeMs: Long, val tag: String, val message: String)

/**
 * Pattern: Observer (StateFlow)
 * Where: state/AppState.kt (this file); collected by the Compose Material 3 UI
 *        and by service/BleConnectService.kt for the notification.
 * Why: the UI, the foreground service, and the RFCOMM session share one process,
 *      so coroutine flows deliver state without polling, without a Binder, and
 *      without an event bus.
 * Rejected alternative: binding the Activity to the service with a Binder -
 *     adds IPC machinery for a same-process app.
 */
class AppState {
    private val _connection = MutableStateFlow(ConnectionStatus.OFFLINE)
    val connection: StateFlow<ConnectionStatus> = _connection.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _clipboardEnabled = MutableStateFlow(true)
    val clipboardEnabled: StateFlow<Boolean> = _clipboardEnabled.asStateFlow()

    private val _notificationsEnabled = MutableStateFlow(true)
    val notificationsEnabled: StateFlow<Boolean> = _notificationsEnabled.asStateFlow()

    private val _mutedNotificationPackages = MutableStateFlow<Set<String>>(emptySet())
    val mutedNotificationPackages: StateFlow<Set<String>> = _mutedNotificationPackages.asStateFlow()

    private val _peerAddress = MutableStateFlow<String?>(null)
    val peerAddress: StateFlow<String?> = _peerAddress.asStateFlow()

    private val _peerName = MutableStateFlow<String?>(null)
    val peerName: StateFlow<String?> = _peerName.asStateFlow()

    private val _selectedPeerAddress = MutableStateFlow<String?>(null)
    val selectedPeerAddress: StateFlow<String?> = _selectedPeerAddress.asStateFlow()

    private val _bondedPeers = MutableStateFlow<List<BondedPeer>>(emptyList())
    val bondedPeers: StateFlow<List<BondedPeer>> = _bondedPeers.asStateFlow()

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

    private val _remoteCommands = MutableStateFlow<List<RemoteCommand>>(emptyList())
    val remoteCommands: StateFlow<List<RemoteCommand>> = _remoteCommands.asStateFlow()

    private val _lastCommandResult = MutableStateFlow<CommandFeedback?>(null)
    val lastCommandResult: StateFlow<CommandFeedback?> = _lastCommandResult.asStateFlow()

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

    fun setNotificationsEnabled(enabled: Boolean) {
        _notificationsEnabled.value = enabled
    }

    fun setMutedNotificationPackages(packages: Set<String>) {
        _mutedNotificationPackages.value = packages
    }

    fun setPeer(address: String?, name: String? = null) {
        _peerAddress.value = address
        _peerName.value = name
    }

    fun setSelectedPeer(address: String?) {
        _selectedPeerAddress.value = address
    }

    fun setBondedPeers(peers: List<BondedPeer>) {
        _bondedPeers.value = peers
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

    fun setError(code: String) {
        _lastError.value = code
    }

    fun clearError() {
        _lastError.value = null
    }

    fun setSessionReady(ready: Boolean) {
        _sessionReady.value = ready
    }

    fun setRemoteCommands(commands: List<RemoteCommand>) {
        _remoteCommands.value = commands
    }

    fun setCommandResult(feedback: CommandFeedback?) {
        _lastCommandResult.value = feedback
    }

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
