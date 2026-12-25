import XCTest

@testable import AgentsCore

final class ModelTests: XCTestCase {
    // MARK: decisions

    private static func thread(_ i: Int, _ rng: inout Rng) -> InboxThread {
        let texts = ["Land on master?", "Merge the gate?", "Do not land yet, right?", "Restart the hub?", "Which name?"]
        let cards = (0..<rng.int(0...2)).map { c -> DecisionCard in
            let best = rng.int(0...2)
            return DecisionCard(
                id: "c\(i)-\(c)", version: rng.int(1...3), kind: rng.pick(["approval", "approval", "choice", "triage"]),
                state: rng.pick(["open", "open", "done"]), text: rng.pick(texts),
                options: (1...2).map { DecisionOption(number: $0, label: rng.pick(["Land now", "Wait", "Blue"]), recommended: $0 == best) })
        }
        return InboxThread(["id": .string("t\(i)"), "title": "x"]).with(
            bucket: rng.pick(["needs-decision", "needs-decision", "working", "quiet"]), cards: cards)
    }

    /// Batching moves rows and never loses, repeats or widens an ask.
    func testCompressionKeepsEveryThreadOnce() {
        property("compression", trials: 600, reaches: ["land batch", "approve batch", "doubtful landing"]) { rng -> [InboxThread] in
            (0..<rng.int(0...12)).map { Self.thread($0, &rng) }
        } check: { threads, _, reach in
            let (batches, rest) = DecisionCompression.compress(threads)
            let batched = batches.flatMap { $0.items.map(\.thread) }
            try require((batched + rest.map(\.id)).sorted() == threads.map(\.id).sorted(), "threads lost or repeated")
            try require(rest.map(\.id) == threads.map(\.id).filter { !batched.contains($0) }, "order changed")
            for b in batches {
                reach(b.ask == .land ? "land batch" : "approve batch")
                try require(b.items.count > 1, "a batch of one")
                for item in b.items {
                    let t = threads.first { $0.id == item.thread }!
                    try require(t.needsYou && t.cards.filter(\.isLive) == [item.card], "batched a thread with other asks")
                    try require(!item.card.text.contains("not land") || item.choice.action != .approve, "batched a doubtful landing")
                }
            }
            reach("doubtful landing", if: rest.contains { t in t.liveCards.count == 1 && t.liveCards[0].text.contains("not land") })
        }
    }

    private enum Tap: Equatable { case decide([Int]), undo(Int), wait(Double), flush, ack(Int), refuse(Int) }

    /// A decision leaves once, never within the four seconds it can be undone, and never after an undo.
    func testUndoWindow() {
        property("undo", trials: 600, reaches: ["undone", "too late", "flushed", "decided again", "refused"]) { rng -> [Tap] in
            (0..<rng.int(1...30)).map { _ in
                switch rng.int(0...9) {
                case 0...3: .decide((0..<rng.int(1...3)).map { _ in rng.int(0...5) })
                case 4...5: .undo(rng.int(0...3))
                case 6...7: .wait(Double(rng.int(1...40)) / 8)
                case 8: rng.chance(0.3) ? .flush : .refuse(rng.int(0...5))
                default: .ack(rng.int(0...5))
                }
            }
        } check: { taps, _, reach in
            var q = DecisionQueue(), now = 0.0, ids = 0
            var groups: [String] = [], decidedAt: [String: Double] = [:], undone: Set<String> = [], left: Set<String> = []
            func take(_ out: [PendingDecision], flush: Bool) throws {
                for p in out {
                    try require(left.insert(p.cmdID).inserted, "\(p.cmdID) left twice")
                    try require(!undone.contains(p.group), "left after its undo")
                    try require(flush || now - decidedAt[p.group]! >= 4, "left after \(now - decidedAt[p.group]!) s")
                }
            }
            for tap in taps {
                switch tap {
                case .decide(let cards):
                    reach("decided again", if: q.waiting.contains { w in cards.contains { w.card == "c\($0)" } })
                    let targets = Set(cards).sorted().map { i in
                        DecisionQueue.Target(
                            thread: "t\(i)", card: DecisionCard(id: "c\(i)", kind: "approval", text: "?"),
                            choice: DecisionChoice(action: .approve, label: "Approve"))
                    }
                    if let g = q.decide(targets, now: now, uuid: { ids += 1; return "u\(ids)" }) {
                        groups.append(g)
                        decidedAt[g] = now
                    }
                    let cards = (q.waiting + q.sent).map(\.card)
                    try require(Set(cards).count == cards.count, "one card is decided twice")
                case .undo(let back):
                    guard back < groups.count else { continue }
                    let g = groups[groups.count - 1 - back]
                    if q.undo(g) { undone.insert(g); reach("undone") } else { reach("too late") }
                case .wait(let s): now += s
                case .flush:
                    try take(q.due(now: now, flush: true), flush: true)
                    reach("flushed", if: !left.isEmpty)
                case .ack(let i):
                    if let p = q.sent.first(where: { $0.card == "c\(i)" }) { q.acknowledged(p.cmdID) }
                case .refuse(let i):
                    if let p = q.sent.first(where: { $0.card == "c\(i)" }) {
                        q.acknowledged(p.cmdID, error: "no")
                        try require(q.refused[p.thread] == "no", "the refusal is lost")
                        reach("refused")
                    }
                }
                try take(q.due(now: now), flush: false)
                if let pill = q.pill(now: now, handle: { $0 }) {
                    try require((0...4).contains(pill.secondsLeft) && !undone.contains(pill.group), "pill \(pill)")
                }
            }
        }
    }

    // MARK: commands

    /// The decayed score is the sum over every use, and the dock's first four never move.
    func testLearnedCommands() {
        property("commands", trials: 500, reaches: ["learned", "overtaken by recency"]) { rng -> [(cmd: Int, days: Double)] in
            (0..<rng.int(0...40)).map { _ in (rng.int(0...6), rng.chance(0.2) ? Double(rng.int(5...60)) : 0.1) }
        } check: { uses, seed, reach in
            var rng = Rng(state: seed), f = CommandFrequency(), now = 0.0, log: [(String, Double)] = []
            let kind = rng.pick(AppKind.allCases)
            for u in uses {
                now += u.days * 86_400
                let name = "/mine\(u.cmd)"
                _ = f.record(kind, name, now: now)
                log.append((name, now))
            }
            now += 86_400
            let score = Dictionary(log.map { ($0.0, exp(($0.1 - now) / (14 * 86_400))) }, uniquingKeysWith: +)
            let top = f.top(kind, limit: 100, now: now)
            try require(Set(top) == Set(score.keys), "a use is lost")
            for (a, b) in zip(top, top.dropFirst()) { try require(score[a]! >= score[b]! - 1e-9, "\(a) before \(b)") }
            let count = Dictionary(log.map { ($0.0, 1) }, uniquingKeysWith: +)
            reach("overtaken by recency", if: top.first.map { t in count.values.contains { $0 > count[t]! } } ?? false)
            let dock = AppCommands.dock(kind, used: f, now: now), plain = AppCommands.dock(kind, used: CommandFrequency(), now: now)
            try require(dock.prefix(4) == plain.prefix(4), "a pinned command moved")
            try require(Set(dock.map(\.label)).count == dock.count, "a command is there twice")
            try require(Set(plain.map(\.label)).isSubset(of: dock.map(\.label)), "a command left the dock")
            if let best = top.first { reach("learned"); try require(dock.contains { $0.label == best }, "\(best) is not in the dock") }
        }
    }

    func testAgyDockIsTheAgreedOne() {
        let dock = AppCommands.dock(.agy, used: CommandFrequency(), now: 0)
        XCTAssertEqual(dock.map(\.label), ["/plan", "/grill-me", "/goal", "/compact", "/boost", "/swarm", "/artifact", "/learn"])
        for kind in AppKind.allCases { XCTAssertGreaterThanOrEqual(AppCommands.primary(kind).count, 4, "\(kind)") }
    }

    // MARK: colors

    /// Any color a program asks for stays readable on warm paper.
    func testInkIsReadable() {
        property("ink", trials: 4000, reaches: ["changed", "kept"]) { rng in [UInt32(rng.int(0...0xFFFFFF))] } check: { hexes, _, reach in
            for hex in hexes {
                let ink = Paper.ink(RGB(hex))
                reach(ink == RGB(hex) ? "kept" : "changed")
                // One step of an 8-bit channel is worth at most 0.009.
                try require(ink.luminance <= 0.14 + 0.009, "\(String(hex, radix: 16)) became \(ink.luminance)")
                try require(ink.contrast(on: Paper.ivory) >= 4.5, "contrast \(ink.contrast(on: Paper.ivory))")
            }
        }
    }

    /// Highlighting colors a line; it never drops, repeats or reorders a character.
    func testSyntaxCoversTheLine() {
        let parts = ["const ", "\"a", "\"", "\\", "// x", ";", "é", "0x1F", "(f ", ")", "@@ -1 +2 @@", "+", "-", "#", "let", " ", "$x", "'", "日本"]
        property("syntax", trials: 1500, reaches: ["colored"]) { rng in (0..<rng.int(0...14)).map { _ in rng.pick(parts) } } check: { ps, _, reach in
            let line = ps.joined()
            for language in CodeLanguage.allCases {
                var at = line.startIndex
                Syntax.scan(line[...].utf8, as: language) { range, token in
                    if range.lowerBound == at { at = range.upperBound } else { at = line.startIndex }
                    reach("colored", if: token != .text)
                }
                try require(at == line.endIndex, "\(language) stopped inside \(line)")
            }
        }
    }

    // MARK: what the phone keeps

    private static func grid(_ rng: inout Rng) -> TermGrid {
        let cols = rng.pick([1, 40, 120, 300]), rows = rng.pick([1, 24, 40, 120])
        let varied = rng.chance(0.3)
        let cells = (0..<cols * rows).map { i -> TermCell in
            let scalar = varied ? UInt32(rng.int(33...0x2FFF)) : UInt32(97 + i % 20)
            let fg = varied ? UInt32(rng.int(0...99)) : 1
            return TermCell(scalar: scalar, fg: fg, bg: 2, attrs: i % 7 == 0 ? .bold : [])
        }
        return TermGrid(
            snapshotPane: UInt16(rng.int(1...999)), cols: cols, rows: rows, cells: cells, cursorX: rng.int(0...cols - 1),
            cursorY: rng.int(0...rows - 1), appKind: rng.pick(AppKind.allCases))
    }

    /// The boot file never passes 64 KB, gives back what it holds, and a damaged one reads as none.
    func testBootSnapshot() {
        property("snapshot", trials: 150, reaches: ["pane kept", "rows cut", "damage found"]) { rng -> [InboxThread] in
            (0..<rng.int(0...80)).map { i in
                var t = Self.thread(i, &rng)
                t.title = String(repeating: "Segel é ", count: rng.int(0...60))
                return t
            }
        } check: { threads, seed, reach in
            var rng = Rng(state: seed)
            let grid = Self.grid(&rng)
            var bytes = BootSnapshot(savedMs: 12.5, threads: threads, pane: grid).encoded()
            try require(bytes.count <= 65_536, "\(bytes.count) bytes")
            guard let back = bytes.withUnsafeBytes({ BootSnapshot($0) }) else { throw Broken("does not read back") }
            try require(back.savedMs == 12.5 && back.threads.count <= threads.count, "wrong header")
            for (a, b) in zip(back.threads, threads) { try require(a.id == b.id && a.bucket == b.bucket && b.title.hasPrefix(a.title), "row \(b.id) changed") }
            reach("rows cut", if: back.threads.count < threads.count)
            if let pane = back.pane {
                reach("pane kept")
                try require(pane.cells == grid.cells && pane.cursorX == grid.cursorX && pane.appKind == grid.appKind, "the pane changed")
            }
            bytes[rng.int(0...bytes.count - 1)] ^= UInt8(rng.int(1...255))
            if bytes.withUnsafeBytes({ BootSnapshot($0) }) == nil { reach("damage found") }
            _ = bytes.prefix(rng.int(0...bytes.count)).withUnsafeBytes { BootSnapshot($0) }
        }
    }

    /// varv passes on Guix's text for the load, and nothing when the builder did not answer.
    func testBuilderLoadGrowsByWhatWasRead() {
        property("builder load", trials: 200, reaches: ["no answer", "line full"]) { rng -> [Int?] in
            (0..<rng.int(0...90)).map { _ in rng.chance(0.2) ? nil : rng.int(0...400) }
        } check: { readings, _, reach in
            var s = SystemState()
            for r in readings {
                reach("no answer", if: r == nil)
                s.take(heavy: ["builder": r.map { ["load": .string("\($0 / 100).\($0 / 10 % 10)\($0 % 10)"), "disk": "9 MiB"] } ?? ["error": "exit 1"]])
            }
            let want = readings.compactMap { $0 }.suffix(60).map { Double($0) / 100 }
            reach("line full", if: want.count == 60)
            try require(s.builderLoad.count == want.count && zip(s.builderLoad, want).allSatisfy { abs($0 - $1) < 1e-9 }, "\(s.builderLoad)")
        }
    }

    /// What was stored is there after the app is killed and opened again.
    func testStoreSurvivesReopening() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("agents.sqlite").path
        var used = CommandFrequency(), sent: [PendingDecision] = []
        var store = try LocalStore(path: path)
        for i in 0..<20 {
            try store.saveUse(.agy, "/it's \(i % 4)", used.record(.agy, "/it's \(i % 4)", now: Double(i)))
            sent.append(PendingDecision(
                cmdID: "u\(i)", thread: "t", card: "c\(i)", version: i, choice: DecisionChoice(action: .pick, label: "é", option: i), sendAt: 1, group: "g"))
        }
        try store.saveOutbox(sent)
        try store.saveScrollback(pane: 3, lines: (0..<50).map { "line \($0)" }, limit: 30)
        store[config: "host"] = "laptop"
        store = try LocalStore(path: path)
        XCTAssertEqual(try store.commandFrequency(), used)
        XCTAssertEqual(try store.outbox().map(\.cmdID), sent.map(\.cmdID))
        XCTAssertEqual(try store.outbox().map(\.body), sent.map(\.body))
        XCTAssertEqual(try store.scrollback(pane: 3), (20..<50).map { "line \($0)" })
        XCTAssertEqual(store[config: "host"], "laptop")
        try store.saveOutbox([])
        XCTAssertEqual(try store.outbox(), [])
    }
}

extension InboxThread {
    fileprivate func with(bucket: String, cards: [DecisionCard]) -> InboxThread {
        var t = self
        (t.bucket, t.cards) = (bucket, cards)
        return t
    }
}
