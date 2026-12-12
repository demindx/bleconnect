import SwiftUI
import UniformTypeIdentifiers

private let cobaltAccent = Color(red: 0x41 / 255.0, green: 0x5F / 255.0, blue: 0x91 / 255.0)

struct ContentView: View {
    @ObservedObject var vm: SessionViewModel
    @State private var quickClipboard = ""
    @State private var showFileImporter = false

    var body: some View {
        TabView {
            overviewTab
                .tabItem {
                    Label("Overview", systemImage: "dot.radiowaves.left.and.right")
                }

            commandsTab
                .tabItem {
                    Label("Commands", systemImage: "terminal")
                }

            filesTab
                .tabItem {
                    Label("Files", systemImage: "folder")
                }

            settingsTab
                .tabItem {
                    Label("Settings", systemImage: "gearshape")
                }
        }
        .tint(cobaltAccent)
        .fileImporter(
            isPresented: $showFileImporter,
            allowedContentTypes: [.item],
            allowsMultipleSelection: false
        ) { result in
            if case .success(let urls) = result, let first = urls.first {
                vm.sendFile(url: first)
            }
        }
    }

    private var overviewTab: some View {
        NavigationStack {
            List {
                Section("Connection (BLE Experimental)") {
                    HStack {
                        Circle()
                            .fill(vm.isConnected ? Color.green : Color.orange)
                            .frame(width: 10, height: 10)
                        VStack(alignment: .leading) {
                            Text(vm.isConnected ? "Connected" : vm.bluetoothStatus)
                                .font(.headline)
                            Text(vm.peerName ?? "No PC connected")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        if vm.isConnected {
                            Button("Disconnect", role: .destructive) { vm.disconnect() }
                        } else {
                            Button("Scan") { vm.startScan() }
                                .buttonStyle(.borderedProminent)
                                .disabled(!vm.bluetoothReady)
                        }
                    }
                    if !vm.isConnected && !vm.discoveredPeers.isEmpty {
                        ForEach(vm.discoveredPeers) { peer in
                            Button {
                                vm.connect(to: peer)
                            } label: {
                                HStack {
                                    Text(peer.name)
                                    Spacer()
                                    Text("\(peer.rssi) dBm")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }

                Section("Clipboard") {
                    Toggle("Clipboard sync", isOn: $vm.clipboardEnabled)
                    Button("Send iPhone clipboard to PC") {
                        vm.sendClipboardFromPasteboard()
                    }
                    .disabled(!vm.isConnected)

                    HStack {
                        TextField("Quick text to PC...", text: $quickClipboard)
                        Button("Send") {
                            let text = quickClipboard
                            quickClipboard = ""
                            vm.sendClipboardText(text)
                        }
                        .disabled(!vm.isConnected || quickClipboard.isEmpty)
                    }
                }

                if vm.isRinging {
                    Section("Find Phone") {
                        Button("Stop ringing", role: .destructive) {
                            vm.stopFindPhone()
                        }
                    }
                }

                if let status = vm.lastStatus {
                    Section("Status") {
                        Text(status).font(.footnote)
                    }
                }
                if let error = vm.lastError {
                    Section("Error") {
                        Text(error).font(.footnote).foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle("BLEConnect")
        }
    }

    private var commandsTab: some View {
        NavigationStack {
            List {
                if vm.remoteCommands.isEmpty {
                    Text("No PC commands synced yet. Connect to your PC to receive commands.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(vm.remoteCommands) { cmd in
                        HStack {
                            Text(cmd.name)
                            Spacer()
                            Button("Run") { vm.runCommand(cmd) }
                                .buttonStyle(.bordered)
                                .disabled(!vm.isConnected)
                        }
                    }
                }
            }
            .navigationTitle("PC Commands")
        }
    }

    private var filesTab: some View {
        NavigationStack {
            List {
                Section("Send File to PC") {
                    Button {
                        showFileImporter = true
                    } label: {
                        Label("Pick file to send", systemImage: "arrow.up.doc")
                    }
                    .disabled(!vm.isConnected)
                }
                Section("Note") {
                    Text("Experimental BLE GATT build for iOS. Apple restricts Bluetooth Classic RFCOMM to MFi hardware.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Files")
        }
    }

    private var settingsTab: some View {
        NavigationStack {
            List {
                Section("Protocol") {
                    LabeledContent("Wire Version", value: "v\(WireProtocol.version)")
                    LabeledContent("Transport", value: "CoreBluetooth BLE GATT")
                }
                Section("Activity Log") {
                    if vm.logs.isEmpty {
                        Text("No events yet.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(vm.logs.prefix(40)) { entry in
                            Text(entry.message)
                                .font(.caption.monospaced())
                        }
                    }
                }
            }
            .navigationTitle("Settings")
        }
    }
}
