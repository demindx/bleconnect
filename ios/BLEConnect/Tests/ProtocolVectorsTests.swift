import XCTest
@testable import BLEConnect

final class ProtocolVectorsTests: XCTestCase {

    private func decodeHexPrefixed(_ raw: String) -> Data {
        precondition(raw.hasPrefix("hex:"), "expected hex: prefix, got \(raw)")
        let hex = String(raw.dropFirst(4))
        var data = Data(capacity: hex.count / 2)
        var idx = hex.startIndex
        while idx < hex.endIndex {
            let next = hex.index(idx, offsetBy: 2)
            let byte = UInt8(hex[idx..<next], radix: 16)!
            data.append(byte)
            idx = next
        }
        return data
    }

    private func loadVectors() throws -> [[String: Any]] {
        let thisFile = URL(fileURLWithPath: #filePath)
        let repoRoot = thisFile
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // BLEConnect
            .deletingLastPathComponent() // ios
            .deletingLastPathComponent() // repo root
        let vectorURL = repoRoot.appendingPathComponent("protocol/vectors/rfcomm_packets.json")
        let data = try Data(contentsOf: vectorURL)
        let root = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        return try XCTUnwrap(root["cases"] as? [[String: Any]])
    }

    func testAllGoldenRfcommVectorsDynamically() throws {
        let cases = try loadVectors()
        XCTAssertGreaterThanOrEqual(cases.count, 20, "expected all shared wire v2 vectors")

        for vector in cases {
            let name = try XCTUnwrap(vector["name"] as? String)
            let kind = try XCTUnwrap(vector["kind"] as? String)
            let inputs = try XCTUnwrap(vector["inputs"] as? [String: Any])
            let expected = try XCTUnwrap(vector["expected"] as? [String: Any])

            switch kind {
            case "rfcomm_roundtrip":
                let pktSpec = try XCTUnwrap(inputs["packet"] as? [String: Any])
                let type = try XCTUnwrap(pktSpec["type"] as? String)
                let body = try XCTUnwrap(pktSpec["body"] as? [String: Any])
                let payload = decodeHexPrefixed(try XCTUnwrap(pktSpec["payload"] as? String))
                let id = pktSpec["id"] as? String

                let packet = Packet(type: type, body: body, payload: payload, id: id)
                let encoded = try packet.encode()
                let decoded = try Packet.decode(encoded)
                XCTAssertEqual(decoded.type, type, "type mismatch in \(name)")
                XCTAssertEqual(decoded.payload, payload, "payload mismatch in \(name)")
                XCTAssertEqual(decoded.id, id, "id mismatch in \(name)")

                if let goldenFrameHex = expected["frame"] as? String {
                    let goldenBytes = decodeHexPrefixed(goldenFrameHex)
                    let decodedGolden = try Packet.decode(goldenBytes)
                    XCTAssertEqual(decodedGolden.type, type, "golden decode type mismatch in \(name)")
                    XCTAssertEqual(decodedGolden.payload, payload, "golden decode payload mismatch in \(name)")
                    XCTAssertEqual(decodedGolden.id, id, "golden decode id mismatch in \(name)")
                }

            case "rfcomm_decode_error":
                let rawHex = try XCTUnwrap((inputs["hex"] as? String) ?? (inputs["frame"] as? String))
                let rawFrame = decodeHexPrefixed(rawHex)
                XCTAssertThrowsError(try Packet.decode(rawFrame), "expected decode error in \(name)")

            case "rfcomm_encode_error":
                let pktSpec = try XCTUnwrap(inputs["packet"] as? [String: Any])
                let type = (pktSpec["type"] as? String) ?? ""
                let body = (pktSpec["body"] as? [String: Any]) ?? [:]
                let payload = (pktSpec["payload"] as? String).map(decodeHexPrefixed) ?? Data()
                let id = pktSpec["id"] as? String
                let packet = Packet(type: type, body: body, payload: payload, id: id)
                XCTAssertThrowsError(try packet.encode(), "expected encode error in \(name)")

            default:
                // Stream / framing boundary tests if added later.
                break
            }
        }
    }

    func testFrameAssemblerHandlesFragmentedBleChunks() throws {
        let p1 = Packet(type: Messages.ping, body: [:])
        let p2 = Packet(type: Messages.clipboard, body: ["text": "hello iOS"])
        var combined = try p1.encode()
        combined.append(try p2.encode())

        let assembler = FrameAssembler()
        var received: [Packet] = []
        // Feed 7 bytes at a time (simulating tiny BLE ATT MTU notifications).
        var offset = 0
        while offset < combined.count {
            let end = min(offset + 7, combined.count)
            received.append(contentsOf: try assembler.append(combined.subdata(in: offset..<end)))
            offset = end
        }
        XCTAssertEqual(received.count, 2)
        XCTAssertEqual(received[0].type, Messages.ping)
        XCTAssertEqual(received[1].type, Messages.clipboard)
        XCTAssertEqual(received[1].body["text"] as? String, "hello iOS")
    }
}
