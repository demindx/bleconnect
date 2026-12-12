import Foundation

/// Wire protocol v2 framing shared with Rust (`bleconnect-core`) and Kotlin (`android/app`).
/// Frame layout: `[4B header_len BE][UTF-8 JSON header][4B payload_len BE][raw payload]`.
enum WireProtocol {
    static let version: Int = 2
    static let serviceUUID = "d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10"
    static let rxCharacteristicUUID = "d37b4a31-8e74-4f36-9a01-7d3a8f7c2b10"
    static let txCharacteristicUUID = "d37b4a32-8e74-4f36-9a01-7d3a8f7c2b10"

    static let maxHeaderSize = 64 * 1024
    static let maxPayloadSize = 1024 * 1024
    static let maxClipboardBytes = 64 * 1024
}

enum ProtocolError: Error, LocalizedError, Equatable {
    case invalidFrame(String)
    case unsupportedVersion(Int)

    var errorDescription: String? {
        switch self {
        case .invalidFrame(let msg): return msg
        case .unsupportedVersion(let v): return "unsupported protocol version: \(v)"
        }
    }
}

struct Packet {
    let type: String
    let body: [String: Any]
    let payload: Data
    let id: String?

    init(type: String, body: [String: Any] = [:], payload: Data = Data(), id: String? = nil) {
        self.type = type
        self.body = body
        self.payload = payload
        self.id = id
    }

    func encode() throws -> Data {
        guard !type.isEmpty else {
            throw ProtocolError.invalidFrame("packet type must be non-empty")
        }
        if let id = id, id.isEmpty {
            throw ProtocolError.invalidFrame("packet id must be non-empty")
        }
        guard payload.count <= WireProtocol.maxPayloadSize else {
            throw ProtocolError.invalidFrame("payload size exceeds limit")
        }

        var header: [String: Any] = [
            "version": WireProtocol.version,
            "type": type,
            "body": body,
        ]
        if let id = id {
            header["id"] = id
        }

        guard JSONSerialization.isValidJSONObject(header) else {
            throw ProtocolError.invalidFrame("packet header is not valid JSON")
        }
        let headerData = try JSONSerialization.data(withJSONObject: header, options: [])
        guard !headerData.isEmpty && headerData.count <= WireProtocol.maxHeaderSize else {
            throw ProtocolError.invalidFrame("header size is outside allowed range")
        }

        var out = Data(capacity: 8 + headerData.count + payload.count)
        var headerLenBE = UInt32(headerData.count).bigEndian
        var payloadLenBE = UInt32(payload.count).bigEndian
        out.append(Data(bytes: &headerLenBE, count: 4))
        out.append(headerData)
        out.append(Data(bytes: &payloadLenBE, count: 4))
        out.append(payload)
        return out
    }

    static func decode(_ data: Data) throws -> Packet {
        guard data.count >= 8 else {
            throw ProtocolError.invalidFrame("frame is too short")
        }
        let headerLen = Int(readUInt32BE(data, offset: 0))
        guard headerLen > 0 && headerLen <= WireProtocol.maxHeaderSize else {
            throw ProtocolError.invalidFrame("header length \(headerLen) out of range")
        }
        guard data.count >= 4 + headerLen + 4 else {
            throw ProtocolError.invalidFrame("truncated header")
        }

        let headerSlice = data.subdata(in: 4..<(4 + headerLen))
        let payloadLenOffset = 4 + headerLen
        let payloadLen = Int(readUInt32BE(data, offset: payloadLenOffset))
        guard payloadLen >= 0 && payloadLen <= WireProtocol.maxPayloadSize else {
            throw ProtocolError.invalidFrame("payload length \(payloadLen) out of range")
        }
        let payloadStart = payloadLenOffset + 4
        let expectedTotal = payloadStart + payloadLen
        guard data.count == expectedTotal else {
            throw ProtocolError.invalidFrame("frame length mismatch: got \(data.count), expected \(expectedTotal)")
        }

        let parsed: Any
        do {
            parsed = try JSONSerialization.jsonObject(with: headerSlice, options: [])
        } catch {
            throw ProtocolError.invalidFrame("header is not valid JSON")
        }
        guard let obj = parsed as? [String: Any] else {
            throw ProtocolError.invalidFrame("header must be a JSON object")
        }
        // Reject booleans masquerading as NSNumber(1/0) for version.
        guard let versionNum = obj["version"] as? NSNumber,
              CFGetTypeID(versionNum) != CFBooleanGetTypeID() else {
            throw ProtocolError.invalidFrame("version must be an integer")
        }
        let versionDouble = versionNum.doubleValue
        guard versionDouble.rounded() == versionDouble else {
            throw ProtocolError.invalidFrame("version must be an integer")
        }
        let version = versionNum.intValue
        guard version == WireProtocol.version else {
            throw ProtocolError.unsupportedVersion(version)
        }
        guard let type = obj["type"] as? String, !type.isEmpty else {
            throw ProtocolError.invalidFrame("type must be a non-empty string")
        }
        guard let body = obj["body"] as? [String: Any] else {
            throw ProtocolError.invalidFrame("body must be a JSON object")
        }

        let id: String?
        if let rawId = obj["id"], !(rawId is NSNull) {
            guard let strId = rawId as? String, !strId.isEmpty else {
                throw ProtocolError.invalidFrame("id must be a non-empty string")
            }
            id = strId
        } else {
            id = nil
        }

        let payload = payloadLen > 0
            ? data.subdata(in: payloadStart..<(payloadStart + payloadLen))
            : Data()
        return Packet(type: type, body: body, payload: payload, id: id)
    }

    private static func readUInt32BE(_ data: Data, offset: Int) -> UInt32 {
        let b0 = UInt32(data[data.startIndex + offset]) << 24
        let b1 = UInt32(data[data.startIndex + offset + 1]) << 16
        let b2 = UInt32(data[data.startIndex + offset + 2]) << 8
        let b3 = UInt32(data[data.startIndex + offset + 3])
        return b0 | b1 | b2 | b3
    }
}

/// Streaming reassembler for incoming BLE GATT chunks -> complete wire v2 Packets.
final class FrameAssembler {
    private var buffer = Data()

    func append(_ chunk: Data) throws -> [Packet] {
        buffer.append(chunk)
        var packets: [Packet] = []

        while buffer.count >= 4 {
            let headerLen = Int(
                (UInt32(buffer[buffer.startIndex]) << 24)
                    | (UInt32(buffer[buffer.startIndex + 1]) << 16)
                    | (UInt32(buffer[buffer.startIndex + 2]) << 8)
                    | UInt32(buffer[buffer.startIndex + 3])
            )
            guard headerLen > 0 && headerLen <= WireProtocol.maxHeaderSize else {
                buffer.removeAll()
                throw ProtocolError.invalidFrame("invalid header length \(headerLen)")
            }
            guard buffer.count >= 4 + headerLen + 4 else { break }

            let payloadLenOffset = 4 + headerLen
            let payloadLen = Int(
                (UInt32(buffer[buffer.startIndex + payloadLenOffset]) << 24)
                    | (UInt32(buffer[buffer.startIndex + payloadLenOffset + 1]) << 16)
                    | (UInt32(buffer[buffer.startIndex + payloadLenOffset + 2]) << 8)
                    | UInt32(buffer[buffer.startIndex + payloadLenOffset + 3])
            )
            guard payloadLen >= 0 && payloadLen <= WireProtocol.maxPayloadSize else {
                buffer.removeAll()
                throw ProtocolError.invalidFrame("invalid payload length \(payloadLen)")
            }
            let totalLen = payloadLenOffset + 4 + payloadLen
            guard buffer.count >= totalLen else { break }

            let frame = buffer.subdata(in: 0..<totalLen)
            buffer.removeSubrange(0..<totalLen)
            packets.append(try Packet.decode(frame))
        }
        return packets
    }

    func reset() {
        buffer.removeAll()
    }
}
