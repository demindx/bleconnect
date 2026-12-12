import AudioToolbox
import CryptoKit
import Foundation
import UIKit

struct RemoteCommandItem: Identifiable, Equatable {
    let id: String
    let name: String
}

struct LogItem: Identifiable {
    let id = UUID()
    let time: Date
    let message: String
}

@MainActor
final class SessionViewModel: ObservableObject {
    @Published var bluetoothReady = false
    @Published var bluetoothStatus = "Initializing..."
    @Published var isConnected = false
    @Published var peerName: String?
    @Published var discoveredPeers: [DiscoveredPeer] = []
    @Published var clipboardEnabled = true
    @Published var remoteCommands: [RemoteCommandItem] = []
    @Published var lastStatus: String?
    @Published var lastError: String?
    @Published var isRinging = false
    @Published var logs: [LogItem] = []

    private let bleClient = BleClient()
    private var ringTimer: Timer?
    private var lastSentClipboard: String?
    private var lastReceivedClipboard: String?

    init() {
        bleClient.delegate = self
        UIDevice.current.isBatteryMonitoringEnabled = true
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(batteryDidChange),
            name: UIDevice.batteryLevelDidChangeNotification,
            object: nil
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(batteryDidChange),
            name: UIDevice.batteryStateDidChangeNotification,
            object: nil
        )
    }

    func startScan() {
        bleClient.startScan()
    }

    func connect(to peer: DiscoveredPeer) {
        bleClient.connect(peerId: peer.id)
    }

    func disconnect() {
        bleClient.disconnect()
    }

    func sendClipboardFromPasteboard() {
        guard isConnected else {
            lastError = "Not connected to PC"
            return
        }
        guard clipboardEnabled else {
            lastStatus = "Clipboard sync is paused"
            return
        }
        guard let text = UIPasteboard.general.string, !text.isEmpty else {
            lastStatus = "Clipboard is empty"
            return
        }
        sendClipboardText(text)
    }

    func sendClipboardText(_ text: String) {
        guard text.utf8.count <= WireProtocol.maxClipboardBytes else {
            lastError = "Clipboard text exceeds 64 KB limit"
            return
        }
        lastSentClipboard = text
        bleClient.send(Packet(type: Messages.clipboard, body: ["text": text]))
        lastStatus = "Clipboard sent to PC"
        appendLog("Clipboard sent (\(text.utf8.count) bytes)")
    }

    func runCommand(_ cmd: RemoteCommandItem) {
        guard isConnected else { return }
        bleClient.send(Packet(type: Messages.commandRun, body: ["command_id": cmd.id]))
        lastStatus = "Sent command: \(cmd.name)"
        appendLog("command_run: \(cmd.id)")
    }

    func sendFile(url: URL) {
        guard isConnected else {
            lastError = "Not connected to PC"
            return
        }
        let accessing = url.startAccessingSecurityScopedResource()
        defer { if accessing { url.stopAccessingSecurityScopedResource() } }

        do {
            let data = try Data(contentsOf: url)
            let name = url.lastPathComponent
            let transferId = UUID().uuidString
            bleClient.send(Packet(
                type: Messages.fileOffer,
                body: [
                    "transfer_id": transferId,
                    "name": name,
                    "size": data.count,
                    "mime": "application/octet-stream",
                ]
            ))
            var offset = 0
            let chunkSize = 16 * 1024
            while offset < data.count {
                let end = min(offset + chunkSize, data.count)
                let chunk = data.subdata(in: offset..<end)
                bleClient.send(Packet(
                    type: Messages.fileChunk,
                    body: ["transfer_id": transferId, "offset": offset],
                    payload: chunk
                ))
                offset = end
            }
            let sha = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
            bleClient.send(Packet(
                type: Messages.fileComplete,
                body: ["transfer_id": transferId, "sha256": sha]
            ))
            lastStatus = "Sent \(name) (\(data.count) B)"
            appendLog("Sent file \(name)")
        } catch {
            lastError = "Failed to read file: \(error.localizedDescription)"
        }
    }

    func stopFindPhone() {
        ringTimer?.invalidate()
        ringTimer = nil
        isRinging = false
    }

    @objc private func batteryDidChange() {
        sendBatteryStatus()
    }

    private func sendBatteryStatus() {
        guard isConnected else { return }
        let rawLevel = UIDevice.current.batteryLevel
        guard rawLevel >= 0 else { return }
        let pct = Int((rawLevel * 100).rounded())
        let state = UIDevice.current.batteryState
        let charging = (state == .charging || state == .full)
        bleClient.send(Packet(
            type: Messages.battery,
            body: ["level": pct, "charging": charging]
        ))
    }

    private func startFindPhone(durationSeconds: Double) {
        stopFindPhone()
        isRinging = true
        AudioServicesPlayAlertSound(SystemSoundID(1005))
        let deadline = Date().addingTimeInterval(min(max(durationSeconds, 1), 30))
        ringTimer = Timer.scheduledTimer(withTimeInterval: 1.5, repeats: true) { [weak self] _ in
            Task { @MainActor in
                guard let self = self else { return }
                if Date() >= deadline {
                    self.stopFindPhone()
                } else {
                    AudioServicesPlayAlertSound(SystemSoundID(1005))
                }
            }
        }
    }

    private func appendLog(_ message: String) {
        logs.insert(LogItem(time: Date(), message: message), at: 0)
        if logs.count > 100 {
            logs.removeLast(logs.count - 100)
        }
    }
}

extension SessionViewModel: BleClientDelegate {
    nonisolated func bleClient(_ client: BleClient, didChangeBluetoothState ready: Bool, description: String) {
        Task { @MainActor in
            self.bluetoothReady = ready
            self.bluetoothStatus = description
            self.appendLog(description)
        }
    }

    nonisolated func bleClient(_ client: BleClient, didDiscover peers: [DiscoveredPeer]) {
        Task { @MainActor in
            self.discoveredPeers = peers
        }
    }

    nonisolated func bleClient(_ client: BleClient, didConnect peerName: String) {
        Task { @MainActor in
            self.isConnected = true
            self.peerName = peerName
            self.lastError = nil
            self.appendLog("Connected to \(peerName)")
            client.send(Packet(
                type: Messages.hello,
                body: [
                    "device_name": UIDevice.current.name,
                    "app_version": "0.5.2-ios-exp",
                ]
            ))
            self.sendBatteryStatus()
        }
    }

    nonisolated func bleClient(_ client: BleClient, didDisconnect reason: String?) {
        Task { @MainActor in
            self.isConnected = false
            self.peerName = nil
            self.appendLog("Disconnected: \(reason ?? "closed")")
        }
    }

    nonisolated func bleClient(_ client: BleClient, didReceive packet: Packet) {
        Task { @MainActor in
            switch packet.type {
            case Messages.helloAck:
                self.appendLog("Session ready (hello_ack)")
                self.sendBatteryStatus()

            case Messages.ping:
                client.send(Packet(type: Messages.pong, body: [:]))

            case Messages.clipboard:
                guard self.clipboardEnabled,
                      let text = packet.body["text"] as? String,
                      !text.isEmpty,
                      text != self.lastSentClipboard,
                      text != self.lastReceivedClipboard else { return }
                self.lastReceivedClipboard = text
                UIPasteboard.general.string = text
                self.lastStatus = "Clipboard received from PC"
                self.appendLog("Clipboard received (\(text.utf8.count) B)")

            case Messages.commandsSync:
                guard let arr = packet.body["commands"] as? [[String: Any]] else { return }
                self.remoteCommands = arr.compactMap { item in
                    guard let id = item["id"] as? String,
                          let name = item["name"] as? String,
                          !id.isEmpty, !name.isEmpty else { return nil }
                    return RemoteCommandItem(id: id, name: name)
                }
                self.appendLog("Synced \(self.remoteCommands.count) PC commands")

            case Messages.commandResult:
                let ok = (packet.body["ok"] as? Bool) ?? false
                let msg = (packet.body["message"] as? String) ?? (ok ? "OK" : "Failed")
                self.lastStatus = msg
                self.appendLog("command_result: \(msg)")

            case Messages.findPhone:
                let duration = (packet.body["duration_seconds"] as? Double) ?? 15.0
                self.startFindPhone(durationSeconds: duration)
                self.appendLog("Find phone triggered")

            case Messages.stopFindPhone:
                self.stopFindPhone()
                self.appendLog("Find phone stopped")

            default:
                self.appendLog("Received \(packet.type)")
            }
        }
    }

    nonisolated func bleClient(_ client: BleClient, didLog message: String) {
        Task { @MainActor in
            self.appendLog(message)
        }
    }
}
