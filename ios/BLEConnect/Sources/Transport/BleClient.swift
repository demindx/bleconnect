import CoreBluetooth
import Foundation

struct DiscoveredPeer: Identifiable, Equatable {
    let id: UUID
    let name: String
    let rssi: Int
}

protocol BleClientDelegate: AnyObject {
    func bleClient(_ client: BleClient, didChangeBluetoothState ready: Bool, description: String)
    func bleClient(_ client: BleClient, didDiscover peers: [DiscoveredPeer])
    func bleClient(_ client: BleClient, didConnect peerName: String)
    func bleClient(_ client: BleClient, didDisconnect reason: String?)
    func bleClient(_ client: BleClient, didReceive packet: Packet)
    func bleClient(_ client: BleClient, didLog message: String)
}

/// CoreBluetooth GATT Central transport for BLEConnect on iOS.
/// Streams standard Wire v2 Packets over RX (Write Without Response) and TX (Notify)
/// characteristics under the BLEConnect service UUID, chunking to negotiated ATT MTU.
final class BleClient: NSObject {
    weak var delegate: BleClientDelegate?

    private var central: CBCentralManager!
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var discovered: [UUID: DiscoveredPeer] = [:]
    private var connectedPeripheral: CBPeripheral?
    private var rxChar: CBCharacteristic?
    private var txChar: CBCharacteristic?
    private let assembler = FrameAssembler()

    private let serviceUUID = CBUUID(string: WireProtocol.serviceUUID)
    private let rxUUID = CBUUID(string: WireProtocol.rxCharacteristicUUID)
    private let txUUID = CBUUID(string: WireProtocol.txCharacteristicUUID)

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: .main)
    }

    func startScan() {
        guard central.state == .poweredOn else {
            delegate?.bleClient(self, didLog: "Bluetooth is not powered on")
            return
        }
        discovered.removeAll()
        delegate?.bleClient(self, didDiscover: [])
        central.scanForPeripherals(
            withServices: [serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        delegate?.bleClient(self, didLog: "Scanning for BLEConnect PC over BLE...")
    }

    func stopScan() {
        if central.isScanning {
            central.stopScan()
        }
    }

    func connect(peerId: UUID) {
        guard let peripheral = peripherals[peerId] else { return }
        stopScan()
        assembler.reset()
        connectedPeripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
        delegate?.bleClient(self, didLog: "Connecting to \(peripheral.name ?? peerId.uuidString)...")
    }

    func disconnect() {
        if let peripheral = connectedPeripheral {
            central.cancelPeripheralConnection(peripheral)
        }
        cleanupConnection(reason: "disconnected by user")
    }

    func send(_ packet: Packet) {
        guard let peripheral = connectedPeripheral, let rx = rxChar else {
            delegate?.bleClient(self, didLog: "Cannot send \(packet.type): not connected")
            return
        }
        do {
            let frame = try packet.encode()
            let mtu = max(20, peripheral.maximumWriteValueLength(for: .withoutResponse))
            var offset = 0
            while offset < frame.count {
                let end = min(offset + mtu, frame.count)
                let chunk = frame.subdata(in: offset..<end)
                let writeType: CBCharacteristicWriteType =
                    rx.properties.contains(.writeWithoutResponse) ? .withoutResponse : .withResponse
                peripheral.writeValue(chunk, for: rx, type: writeType)
                offset = end
            }
        } catch {
            delegate?.bleClient(self, didLog: "Encode failed: \(error.localizedDescription)")
        }
    }

    private func cleanupConnection(reason: String?) {
        connectedPeripheral = nil
        rxChar = nil
        txChar = nil
        assembler.reset()
        delegate?.bleClient(self, didDisconnect: reason)
    }
}

extension BleClient: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        let (ready, desc): (Bool, String) = switch central.state {
        case .poweredOn: (true, "Bluetooth Ready")
        case .poweredOff: (false, "Bluetooth Off")
        case .unauthorized: (false, "Bluetooth Permission Denied")
        case .unsupported: (false, "BLE Unsupported")
        case .resetting: (false, "Bluetooth Resetting")
        default: (false, "Bluetooth Initializing")
        }
        delegate?.bleClient(self, didChangeBluetoothState: ready, description: desc)
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        peripherals[peripheral.identifier] = peripheral
        let name = peripheral.name
            ?? (advertisementData[CBAdvertisementDataLocalNameKey] as? String)
            ?? "BLEConnect PC"
        discovered[peripheral.identifier] = DiscoveredPeer(
            id: peripheral.identifier,
            name: name,
            rssi: RSSI.intValue
        )
        let sorted = discovered.values.sorted { $0.rssi > $1.rssi }
        delegate?.bleClient(self, didDiscover: sorted)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        cleanupConnection(reason: error?.localizedDescription ?? "connect failed")
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        cleanupConnection(reason: error?.localizedDescription)
    }
}

extension BleClient: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let services = peripheral.services else {
            cleanupConnection(reason: error?.localizedDescription ?? "service discovery failed")
            return
        }
        for service in services where service.uuid == serviceUUID {
            peripheral.discoverCharacteristics([rxUUID, txUUID], for: service)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil, let chars = service.characteristics else {
            cleanupConnection(reason: error?.localizedDescription ?? "characteristic discovery failed")
            return
        }
        for c in chars {
            if c.uuid == rxUUID { rxChar = c }
            if c.uuid == txUUID {
                txChar = c
                peripheral.setNotifyValue(true, for: c)
            }
        }
        if rxChar != nil && txChar != nil {
            delegate?.bleClient(self, didConnect: peripheral.name ?? "BLEConnect PC")
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, let data = characteristic.value, !data.isEmpty else { return }
        do {
            let packets = try assembler.append(data)
            for packet in packets {
                delegate?.bleClient(self, didReceive: packet)
            }
        } catch {
            delegate?.bleClient(self, didLog: "Decode error: \(error.localizedDescription)")
        }
    }
}
