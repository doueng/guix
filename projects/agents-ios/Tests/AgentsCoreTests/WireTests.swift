import XCTest

@testable import AgentsCore

/// The bytes on the wire. The golden file is written by tools/check_contract.py from the
/// contract, by an encoder that shares nothing with this one; agents-gw is tested against the same file.
final class WireTests: XCTestCase {
    static let packets: [String: AmpPayload] = {
        let nonce = (0..<16).map { UInt8($0) }
        var hello = AmpHello(
            clientKey: hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"), timestampMs: 1_766_690_000_123,
            nonce: nonce, resumeInboxRev: 77, resumePane: 3, resumePaneGen: 1 << 40)
        hello.signature = hex(
            "58e3371d7888b2d3f4c1b72006a1e8838680eb15ec65a77f49377a80387bf01c"
                + "03fe25e0928b1086b352ec6aa93d2c942f1022f1c3eb9139fa9ea3cc022ccb00")
        let welcome = AmpWelcome(
            serverKey: hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"), connID: 0x1122_3344_5566_7788, nonce: nonce,
            signature: hex(
                "c3c49bb6f53c9fa700ec0ffe05d4f3a3ce05be8b8482ee62026189682427cf07"
                    + "47762cebdde1643df23188023437b373a60252eaebfd10d36ee31a0b8fb3d108"),
            serverTimeMs: 1_766_690_000_456)
        let header = PhoneDeltaHeader(
            pane: 81, gen: 0x0102_0304_0506_0708, cols: 120, rows: 40, cursorX: -1, cursorY: 39,
            flags: [.keyframe, .cursorVisible, .predictEchoOK], appKindRaw: AppKind.agy.rawValue, changedRows: 1)
        let frame = PhoneFrame.encode(
            header,
            rows: [RowDelta(row: 7, runs: [RowRun(fg: 0xFF3D_0F99, bg: 0, attrs: [.bold, .customBackground], text: Array("é/plan".utf8))])])
        return [
            "hello": .hello(hello),
            "welcome": .welcome(welcome),
            "ping": .ping(123_456_789),
            "pong": .pong(123_456_789),
            "term_input": .termInput(TermInput(pane: 81, seq: 1, flags: 1, bytes: Array("ls\r".utf8))),
            "term_ack": .termAck(pane: 81, gen: 99),
            "term_delta": .termDelta(appliedSeq: 5, frame: frame),
            "term_delta_frag": .termDeltaFrag(TermFragment(gen: 99, index: 1, total: 3, chunk: [1, 2, 3])),
            "term_sub": .termSub(pane: 81, wantKeyframe: true),
            "stream_data": .streamData(StreamData(stream: 1, offset: 1175, payload: AmpFrame(type: 0x31, flags: [.finalChunk], reqID: 9, body: Array("{}".utf8)).encoded())),
            "stream_ack": .streamAck(StreamAck(stream: 3, cumulative: 4096, sack: 0x8000_0000_0000_0005)),
        ]
    }()

    static func hex(_ s: String) -> [UInt8] {
        let digits = s.utf8.map { UInt8($0 < 58 ? $0 - 48 : $0 - 87) }
        return stride(from: 0, to: digits.count, by: 2).map { digits[$0] << 4 | digits[$0 + 1] }
    }

    static func golden() throws -> JSON {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "Fixtures/amp1-golden", withExtension: "json"))
        return try XCTUnwrap(JSON([UInt8](Data(contentsOf: url))))
    }

    func testGoldenFrames() throws {
        let frames = try Self.golden()["frames"].array
        XCTAssertFalse(frames.isEmpty)
        for g in frames {
            let name = g["name"].text, wire = Self.hex(g["hex"].text), flags = FrameFlags(rawValue: UInt8(try XCTUnwrap(g["flags"].int)))
            let want = AmpFrame(
                type: UInt8(try XCTUnwrap(g["type"].int)), flags: flags.subtracting(.compressed), reqID: UInt16(try XCTUnwrap(g["req"].int)),
                body: Self.hex(g["body"].text))
            var parser = AmpFrameParser()
            XCTAssertEqual(try parser.push(wire), [want], name)
            if !flags.contains(.compressed) { XCTAssertEqual(want.encoded(), wire, name) }
        }
    }

    func testGoldenAcks() throws {
        let acks = try Self.golden()["acks"].array
        XCTAssertFalse(acks.isEmpty)
        for g in acks {
            var receiver = StreamReceiver(stream: 2)
            for a in g["arrivals"].array.map({ $0.array.compactMap(\.int) }) {
                _ = receiver.receive(StreamData(stream: 2, offset: UInt32(a[0]), payload: [UInt8](repeating: 0, count: a[1])))
            }
            let want = StreamAck(stream: 2, cumulative: UInt32(try XCTUnwrap(g["cum"].int)), sack: try XCTUnwrap(UInt64(g["sack"].text, radix: 16)))
            XCTAssertEqual(receiver.ack, want)
        }
    }

    func testGoldenBiogate() throws {
        let g = try Self.golden()["biogate"]
        let challenge = try XCTUnwrap(BiogateChallenge(g["challenge"]))
        XCTAssertEqual(challenge.expiresMs, 1_766_690_060_000)
        XCTAssertEqual(challenge.signedBytes(approve: true), Self.hex(g["signed"].text))
        let answer = AmpRequest.biogate(challenge, approve: true, signature: Self.hex(g["answer"]["signature"].text))
        XCTAssertEqual(answer.body, g["answer"])
    }

    func testGoldenPackets() throws {
        let golden = try Self.golden()["packets"].array
        XCTAssertEqual(Set(golden.map { $0["name"].text }), Set(Self.packets.keys))
        XCTAssertEqual(Set(Self.packets.values.map(\.type)), Set(AmpPacketType.allCases))
        for g in golden {
            let packet = AmpPacket(connID: 0x1122_3344_5566_7788, seq: 42, payload: try XCTUnwrap(Self.packets[g["name"].text]))
            XCTAssertEqual(packet.encoded().map { String(format: "%02x", $0) }.joined(), g["hex"].text, g["name"].text)
            XCTAssertEqual(try packet.encoded().withUnsafeBytes { try AmpPacket(decoding: $0) }, packet)
        }
    }

    func testGoldenDroppedPacketsThrow() throws {
        let dropped = try Self.golden()["dropped"].array
        XCTAssertFalse(dropped.isEmpty)
        for g in dropped { XCTAssertThrowsError(try Self.hex(g.text).withUnsafeBytes { try AmpPacket(decoding: $0) }) }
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
