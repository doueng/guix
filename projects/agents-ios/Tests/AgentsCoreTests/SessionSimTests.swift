import XCTest

@testable import AgentsCore

/// A line-editing shell on one pane.
private struct Shell {
    static let cols = 24, rows = 6
    var typed: [UInt8] = []
    var screen = [[UInt8]](repeating: [], count: rows)
    var y = 0
    var gen: UInt64 = 1
    var echoes = true

    mutating func put(_ byte: UInt8) {
        typed.append(byte)
        guard echoes else { return }
        switch byte {
        case 13:
            if y == Self.rows - 1 { screen.removeFirst(); screen.append([]) } else { y += 1 }
        case 127: if !screen[y].isEmpty { screen[y].removeLast() }
        default:
            if screen[y].count == Self.cols { put(13); typed.removeLast() }
            screen[y].append(byte)
        }
        gen += 1
    }
}

/// The laptop as the contract describes it, kept as small as the promises need: two panes of which
/// the phone follows one, per-client input deduplication, and the two directions of stream 0.
private struct Laptop {
    var connID: UInt64 = 0
    var bootedConn: UInt64 = 100
    var lastSeq: UInt32 = 0
    /// What Kaj has counted before the phone launches or after a restart: it may remember an earlier launch of the app.
    var countedBefore: UInt32 = 0
    var shells: [UInt16: Shell] = [1: Shell(), 2: Shell()]
    var pane: UInt16 = 1
    var shell: Shell {
        get { shells[pane]! }
        set { shells[pane] = newValue }
    }
    var seq: UInt32 = 0
    var keyframeDue = false
    var confirmDue = false
    var sender = StreamSender(stream: 0)
    var receiver = StreamReceiver(stream: 0)
    var parser = AmpFrameParser()
    var commands: [String] = []

    mutating func packet(_ p: AmpPayload) -> [UInt8] {
        seq += 1
        return AmpPacket(connID: connID, seq: seq, payload: p).encoded()
    }

    /// The whole screen, in two fragments when `split`.
    mutating func frame(keyframe: Bool, split: Bool) -> [[UInt8]] {
        let s = shell
        let h = PhoneDeltaHeader(
            pane: pane, gen: s.gen, cols: UInt16(Shell.cols), rows: UInt16(Shell.rows), cursorX: Int16(s.screen[s.y].count),
            cursorY: Int16(s.y), flags: PhoneFlags([.cursorVisible]).union(keyframe ? .keyframe : []).union(s.echoes ? .predictEchoOK : []))
        let rows = s.screen.enumerated().map { RowDelta(row: UInt16($0.offset), runs: [RowRun(fg: 1, bg: 2, text: $0.element)]) }
        let body = PhoneFrame.encode(h, rows: rows)
        guard split else { return [packet(.termDelta(appliedSeq: lastSeq, frame: body))] }
        var w = ByteWriter()
        w.write(lastSeq)
        w.write(contentsOf: body)
        let half = w.bytes.count / 2
        return [w.bytes[..<half], w.bytes[half...]].enumerated().map {
            packet(.termDeltaFrag(TermFragment(gen: s.gen, index: UInt8($0.offset), total: 2, chunk: Array($0.element))))
        }
    }

    mutating func receive(_ bytes: [UInt8]) throws -> [[UInt8]] {
        let p = try bytes.withUnsafeBytes { try AmpPacket(decoding: $0) }
        switch p.payload {
        case .hello(let h):
            if connID == 0 || p.connID != connID {
                bootedConn += 1
                connID = bootedConn
                (sender, receiver, parser) = (StreamSender(stream: 0), StreamReceiver(stream: 0), AmpFrameParser())
                seq = 0
            }
            return [packet(.welcome(AmpWelcome(serverKey: Array(repeating: 9, count: 32), connID: connID, nonce: h.nonce,
                signature: Array(repeating: 0, count: 64), serverTimeMs: 0)))]
        case _ where p.connID != connID: return []
        case .ping(let t): return [packet(.pong(t))]
        case .termSub(let to, _): (pane, keyframeDue) = (to, true)
        case .termInput(let i):
            guard i.pane == pane else { return [] }
            // Input that changes nothing on the screen sends no frame, so only its repeat is confirmed (kaj's owes_confirm).
            guard i.seq > lastSeq else { confirmDue = true; return [] }
            lastSeq = i.seq
            i.bytes.forEach { shell.put($0) }
        case .streamData(let d) where d.stream == 0:
            for f in try parser.push(try receiver.receive(d)) {
                commands.append(String(decoding: f.body, as: UTF8.self))
                sender.send(AmpFrame(type: AmpMessage.decideAck.rawValue, reqID: f.reqID, body: f.body).encoded())
            }
            return [packet(.streamAck(receiver.ack))]
        case .streamAck(let a): sender.onAck(a)
        default: break
        }
        return []
    }
}

final class SessionSimTests: XCTestCase {
    private enum Step: Equatable {
        case type([UInt8]), command, wait(Int), weather(Double), move, restart, noEcho, pane(UInt16)
    }

    private static func steps(_ rng: inout Rng) -> [Step] {
        (0..<rng.int(4...40)).map { _ in
            switch rng.int(0...21) {
            case 0...9:
                .type((0..<rng.int(1...4)).map { _ in rng.chance(0.12) ? 13 : rng.chance(0.15) ? 127 : UInt8(rng.int(97...122)) })
            case 10...11: .command
            case 12...14: .wait(rng.int(1...40))
            case 15...16: .weather(rng.pick([0, 0.1, 0.4]))
            case 17: .move
            case 18: rng.chance(0.4) ? .restart : .noEcho
            case 19: .pane(UInt16(rng.int(1...2)))
            default: .wait(rng.int(100...900))
            }
        }
    }

    /// Under loss, reordering, duplication, a moved phone and a restarted laptop: each key is typed
    /// at most once, in order and into the pane it was typed for, everything typed since the last pane
    /// switch arrives, each command is answered, and once the network is quiet the screen
    /// is exactly the laptop's with no guess left on it.
    func testScreenAndCommandsConverge() {
        property(
            "session", trials: 150,
            reaches: ["guess shown", "loss", "reorder", "duplicate", "split frame", "restart", "echo off", "moved", "switched", "switched with input waiting", "typed before the first frame", "typed before any frame", "asked while the link was down", "several connections"],
            generate: Self.steps
        ) { steps, seed, reach in
            var rng = Rng(state: seed)
            var phone = AmpSession(
                identity: AmpIdentity(
                    publicKey: Array(repeating: 1, count: 32), serverKey: Array(repeating: 9, count: 32),
                    sign: { _ in Array(repeating: 0, count: 64) }, verify: { _, _, _ in true },
                    nonce: { Array(repeating: 5, count: 16) }))
            phone.show(TermSession(pane: 1))
            var laptop = Laptop(), now = 1.0, loss = 0.0, typed: [UInt16: [UInt8]] = [1: [], 2: []], sinceSwitch: [UInt8] = [], asked: [UInt16: Int] = [:], restarted = false, abandoned = false, sawFrame = false
            laptop.countedBefore = UInt32(rng.int(0...4))
            laptop.lastSeq = laptop.countedBefore
            var air: [(at: Double, toPhone: Bool, bytes: [UInt8])] = []

            func send(_ packets: [[UInt8]], toPhone: Bool) {
                for p in packets {
                    if rng.chance(loss) { reach("loss"); continue }
                    let copies = rng.chance(loss / 3) ? 2 : 1
                    reach("duplicate", if: copies == 2)
                    for _ in 0..<copies {
                        let at = now + 0.01 + (loss > 0 ? Double(rng.int(0...60)) / 1000 : 0)
                        reach("reorder", if: air.contains { $0.toPhone == toPhone && $0.at > at })
                        air.append((at, toPhone, p))
                    }
                }
            }
            func tick() throws {
                now += 0.005
                let due = air.filter { $0.at <= now }.sorted { $0.at < $1.at }
                air.removeAll { $0.at <= now }
                for d in due {
                    if d.toPhone {
                        for case .frame(let f) in phone.receive(d.bytes, now: now) { asked[f.reqID]? += 1 }
                    } else {
                        let before = (laptop.pane, laptop.shell.gen)
                        var answers = try laptop.receive(d.bytes)
                        if laptop.connID != 0, (laptop.pane, laptop.shell.gen) != before || laptop.keyframeDue || laptop.confirmDue {
                            let split = rng.chance(0.2)
                            reach("split frame", if: split)
                            answers += laptop.frame(keyframe: laptop.keyframeDue, split: split)
                            (laptop.keyframeDue, laptop.confirmDue) = (false, false)
                        }
                        send(answers, toPhone: true)
                    }
                }
                if laptop.connID != 0 { send(laptop.sender.poll(now: now).map { laptop.packet(.streamData($0)) }, toPhone: true) }
                send(phone.poll(now: now, wallMs: 0).datagrams, toPhone: false)
                sawFrame = sawFrame || phone.term!.grid.hasScreen
                reach("guess shown", if: phone.term?.overlay != nil)
                if !restarted {
                    for (pane, shell) in laptop.shells {
                        var rest = typed[pane]![...]
                        for byte in shell.typed {
                            guard let at = rest.firstIndex(of: byte) else { throw Broken("pane \(pane) got \(shell.typed) from \(typed[pane]!)") }
                            rest = rest[(at + 1)...]
                        }
                    }
                }
                if let o = phone.term?.overlay {
                    let grid = phone.term!.grid
                    try require(o.cells.allSatisfy { $0.x < grid.cols && $0.y < grid.rows }, "guess off the screen")
                }
            }

            var launch = Rng(state: ~seed)
            loss = launch.pick([0, 0.1, 0.4])
            for _ in 0..<launch.int(0...20) { try tick() }
            for s in steps {
                switch s {
                case .type(let b):
                    reach("typed before the first frame", if: !phone.term!.grid.hasScreen)
                    reach("typed before any frame", if: !sawFrame)
                    typed[phone.term!.pane]! += b
                    sinceSwitch += b
                    phone.type(b)
                    try tick()
                case .command:
                    reach("asked while the link was down", if: !phone.isConnected)
                    asked[phone.request(.decideCmd, body: Array("c\(asked.count)".utf8))] = 0
                case .wait(let n): for _ in 0..<n { try tick() }
                case .weather(let l): loss = l
                case .move:
                    air.removeAll()
                    phone.pathChanged()
                    reach("moved")
                case .pane(let to) where to != phone.term!.pane:
                    reach("switched")
                    if phone.term!.hasUnconfirmedInput {
                        abandoned = true
                        reach("switched with input waiting")
                    }
                    sinceSwitch = []
                    phone.show(TermSession(pane: to))
                case .pane: break
                case .restart:
                    // Kaj keeps its screen; the gateway forgets the connection.
                    laptop.connID = 0
                    laptop.lastSeq = laptop.countedBefore
                    restarted = true
                    reach("restart")
                case .noEcho:
                    laptop.shell.echoes.toggle()
                    laptop.shell.gen += 1
                    laptop.keyframeDue = true
                    reach("echo off", if: !laptop.shell.echoes)
                }
            }
            loss = 0
            for _ in 0..<4000 { try tick() }
            let term = phone.term!
            try require(phone.isConnected, "not connected at the end")
            try require(!term.hasUnconfirmedInput, "input still waiting")
            try require(laptop.pane == term.pane, "laptop follows pane \(laptop.pane), not \(term.pane)")
            if !restarted {
                try require(laptop.shell.typed.suffix(sinceSwitch.count) == sinceSwitch[...], "typed \(laptop.shell.typed), wanted \(sinceSwitch) last")
                if !abandoned { try require(laptop.shells.mapValues(\.typed) == typed, "typed \(laptop.shells.mapValues(\.typed)), wanted \(typed)") }
            }
            try require(asked.values.allSatisfy { $0 >= 1 }, "unanswered: \(asked.filter { $0.value == 0 })")
            if !restarted {
                try require(asked.values.allSatisfy { $0 == 1 }, "a command was answered twice")
                // A repeated HELLO can open a second connection, on which the phone asks again; there `cmd_id` keeps it to one run.
                let connections = laptop.bootedConn - 100
                reach("several connections", if: connections > 1)
                try require(connections > 1 || Set(laptop.commands).count == laptop.commands.count, "a command ran twice")
            }
            try require(term.overlay == nil, "a guess stayed on the screen")
            let want = laptop.shell.screen.map { String(decoding: $0, as: UTF8.self) }
            var got = term.grid.lines()
            // `lines` leaves out blank rows at the end.
            got += Array(repeating: "", count: max(0, want.count - got.count))
            try require(got == want, "screen \(got), wanted \(want)")
        }
    }
}
