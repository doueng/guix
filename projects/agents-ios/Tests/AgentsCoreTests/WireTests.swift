import XCTest

@testable import AgentsCore

/// The bytes on the wire. The golden file is written by tools/check_contract.py from the frozen
/// contract, by an encoder that shares nothing with this one.
final class WireTests: XCTestCase {
    static let packets: [String: AmpPayload] = {
        let key = (0..<32).map { UInt8($0) }, nonce = (0..<16).map { UInt8(0xA0 + $0) }, sig = (0..<64).map { UInt8(0x40 + $0) }
        var hello = AmpHello(
            clientKey: key, timestampMs: 1_766_700_000_123, nonce: nonce, resumeInboxRev: 77, resumePane: 3, resumePaneGen: 1 << 40)
        hello.signature = sig
        let header = PhoneDeltaHeader(
            pane: 81, gen: 0x0102_0304_0506_0708, cols: 120, rows: 40, cursorX: -1, cursorY: 39,
            flags: [.keyframe, .cursorVisible, .predictEchoOK], appKindRaw: AppKind.agy.rawValue, changedRows: 1)
        let frame = PhoneFrame.encode(
            header,
            rows: [RowDelta(row: 7, runs: [RowRun(fg: 0xFF3D_0F99, bg: 0, attrs: [.bold, .customBackground], text: Array("é/plan".utf8))])])
        return [
            "hello": .hello(hello),
            "welcome": .welcome(AmpWelcome(serverKey: key, connID: 0xDEAD_BEEF_0000_0001, nonce: nonce, signature: sig, serverTimeMs: 1_766_700_000_200)),
            "ping": .ping(123_456_789),
            "pong": .pong(123_456_789),
            "term_input": .termInput(TermInput(pane: 81, seq: 1, flags: 1, bytes: Array("ls\r".utf8))),
            "term_ack": .termAck(pane: 81, gen: 99),
            "term_delta": .termDelta(appliedSeq: 5, frame: frame),
            "term_delta_frag": .termDeltaFrag(TermFragment(gen: 99, index: 1, total: 3, chunk: [1, 2, 3])),
            "term_sub": .termSub(pane: 81, wantKeyframe: true),
            "stream_data": .streamData(StreamData(stream: 1, offset: 1024, flags: 1, payload: AmpFrame(type: 0x31, flags: [.finalChunk], reqID: 9, body: Array("{}".utf8)).encoded())),
            "stream_ack": .streamAck(StreamAck(stream: 3, cumulative: 4096, sack: 0x8000_0000_0000_0005)),
        ]
    }()

    func testGoldenVectors() throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "Fixtures/amp1-golden", withExtension: "json"))
        let golden = try XCTUnwrap(JSON([UInt8](Data(contentsOf: url))))["packets"].array
        XCTAssertEqual(Set(golden.map { $0["name"].text }), Set(Self.packets.keys))
        XCTAssertEqual(Set(Self.packets.values.map(\.type)), Set(AmpPacketType.allCases))
        for g in golden {
            let packet = AmpPacket(connID: 0x1122_3344_5566_7788, seq: 42, payload: try XCTUnwrap(Self.packets[g["name"].text]))
            XCTAssertEqual(packet.encoded().map { String(format: "%02x", $0) }.joined(), g["hex"].text, g["name"].text)
            XCTAssertEqual(try packet.encoded().withUnsafeBytes { try AmpPacket(decoding: $0) }, packet)
        }
    }

    /// Damaged datagrams throw; they never trap or read outside the packet.
    func testDamagedPacketsNeverTrap() {
        let valid = Self.packets.values.map { AmpPacket(connID: 9, seq: 1, payload: $0).encoded() }.sorted { $0.count < $1.count }
        property("damaged packets", trials: 3000, reaches: ["refused", "decoded", "grid took a damaged frame"]) { rng -> [Int] in
            (0..<rng.int(1...6)).map { _ in rng.int(0...1 << 24) }
        } check: { edits, seed, reach in
            var rng = Rng(state: seed)
            var bytes = rng.pick(valid)
            for e in edits where !bytes.isEmpty {
                let at = e % bytes.count
                switch e >> 20 % 4 {
                case 0: bytes.removeSubrange(at...)
                case 1: bytes.insert(UInt8(truncatingIfNeeded: e >> 8), at: at)
                default: bytes[max(at, min(bytes.count - 1, 4))] ^= UInt8(truncatingIfNeeded: e >> 8)
                }
            }
            guard let p = try? bytes.withUnsafeBytes({ try AmpPacket(decoding: $0) }) else { return reach("refused") }
            reach("decoded")
            guard case .termDelta(_, let frame) = p.payload else { return }
            var grid = TermGrid(pane: 81)
            if (try? grid.apply(frame)) == .changed { reach("grid took a damaged frame") }
            try require(grid.cells.count == grid.cols * grid.rows, "grid is \(grid.cells.count) cells for \(grid.cols)x\(grid.rows)")
        }
    }

    func testLZ4RoundTripAndGarbage() {
        property("lz4", trials: 1200, reaches: ["shrank", "garbage refused", "overlapping match"]) { rng -> [[UInt8]] in
            (0..<rng.int(0...30)).map { _ in
                rng.chance(0.5) ? Array(repeating: UInt8(rng.int(0...3)), count: rng.int(1...300)) : rng.bytes(1...40)
            }
        } check: { parts, seed, reach in
            let plain = parts.flatMap { $0 }
            var packed = LZ4.compress(plain)
            reach("shrank", if: packed.count < plain.count)
            reach("overlapping match", if: parts.contains { $0.count > 100 && Set($0).count == 1 })
            try require(try packed.withUnsafeBytes { try LZ4.decompress($0, limit: plain.count) } == plain, "round trip lost bytes")
            var rng = Rng(state: seed)
            for _ in 0..<4 where !packed.isEmpty { packed[rng.int(0...packed.count - 1)] ^= UInt8(rng.int(1...255)) }
            if let out = try? packed.withUnsafeBytes({ try LZ4.decompress($0, limit: 4096) }) {
                try require(out.count <= 4096, "went past the limit")
            } else { reach("garbage refused") }
        }
    }

    /// Frames come out whole however the stream is cut.
    func testFramesSurviveAnyCut() {
        property("frame cuts", trials: 500, reaches: ["compressed", "split header"]) { rng -> [[UInt8]] in
            (0..<rng.int(1...8)).map { _ in rng.chance(0.4) ? Array(repeating: 65, count: rng.int(500...3000)) : rng.bytes(0...90) }
        } check: { bodies, seed, reach in
            var rng = Rng(state: seed), parser = AmpFrameParser(), got: [AmpFrame] = []
            let sent = bodies.enumerated().map { AmpFrame(type: 0x02, reqID: UInt16($0.offset), body: $0.element) }
            var wire = sent.flatMap { $0.encoded() }[...]
            reach("compressed", if: wire.count < bodies.map(\.count).reduce(0, +))
            while !wire.isEmpty {
                let n = min(wire.count, rng.chance(0.3) ? rng.int(1...7) : rng.int(1...1024))
                reach("split header", if: n < 8)
                got += try parser.push(Array(wire.prefix(n)))
                wire = wire.dropFirst(n)
            }
            try require(got.map(\.body) == bodies && got.map(\.reqID) == sent.map(\.reqID), "got \(got.count) of \(sent.count) frames")
        }
    }
}
