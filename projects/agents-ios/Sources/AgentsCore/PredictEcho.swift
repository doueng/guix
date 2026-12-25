/// Shows typed characters before the laptop answers. Nothing here edits the authoritative grid:
/// a prediction is the unconfirmed input replayed from wherever the confirmed cursor is, so the
/// screen is the grid's again the moment the last input is confirmed.
public struct PredictEcho: Sendable {
    public struct Cell: Equatable, Sendable {
        public var x: Int
        public var y: Int
        public var scalar: UInt32
    }

    public struct Overlay: Equatable, Sendable {
        public var cells: [Cell] = []
        public var cursorX: Int
        public var cursorY: Int
    }

    private struct Entry: Sendable {
        var seq: UInt32
        var scalar: Unicode.Scalar?
        /// Where the confirmed cursor was when the laptop said it had typed this and no echo showed yet.
        var awaitingEcho: (x: Int, y: Int, gen: UInt64, since: Double)?
    }

    /// The pty takes input before the program echoes it, so a confirmation can come a frame early.
    public static let echoGrace = 0.25

    private var entries: [Entry] = []
    /// A wrong guess (a prompt that reads keys itself) stops guessing until this input is confirmed.
    private var pausedUntil: UInt32 = 0
    private var appliedSeq: UInt32 = 0

    public init() {}

    public var isEmpty: Bool { entries.isEmpty }

    public mutating func reset() {
        entries = []
        pausedUntil = 0
    }

    public mutating func typed(_ bytes: [UInt8], seq: UInt32, grid: TermGrid) {
        guard grid.hasScreen, grid.flags.contains(.predictEchoOK) else { return }
        for scalar in String(decoding: bytes, as: UTF8.self).unicodeScalars {
            entries.append(Entry(seq: seq, scalar: Self.predictable(scalar) ? scalar : nil))
        }
    }

    /// Call after every frame, with the grid already holding it.
    public mutating func confirmed(_ applied: UInt32, grid: TermGrid, now: Double) {
        appliedSeq = max(appliedSeq, applied)
        guard grid.flags.contains(.predictEchoOK) else { return reset() }
        settle(grid: grid, now: now)
    }

    /// Ends the wait for an echo that never comes; call on a timer while `isEmpty` is false.
    public mutating func expire(grid: TermGrid, now: Double) { settle(grid: grid, now: now) }

    private mutating func settle(grid: TermGrid, now: Double) {
        let confirmed = entries.prefix { $0.seq <= appliedSeq }.count
        guard confirmed > 0 else { return }
        if let wait = entries[0].awaitingEcho {
            let echoed = wait.x != grid.cursorX || wait.y != grid.cursorY
            guard echoed || grid.gen > wait.gen || now - wait.since >= Self.echoGrace else { return }
            if !echoed, entries[0].scalar != nil { pausedUntil = max(pausedUntil, entries.last!.seq) }
            entries.removeFirst(confirmed)
            if pausedUntil > appliedSeq { entries = [] }
            return
        }
        if entries[0].scalar != nil, !echoArrived(entries[..<confirmed], in: grid) {
            entries[0].awaitingEcho = (grid.cursorX, grid.cursorY, grid.gen, now)
            return
        }
        entries.removeFirst(confirmed)
    }

    /// Whether the characters left of the cursor are the ones typed.
    private func echoArrived(_ typed: ArraySlice<Entry>, in grid: TermGrid) -> Bool {
        var text: [Unicode.Scalar] = []
        for e in typed {
            guard let s = e.scalar else { return true }
            if s == Self.delete { if text.popLast() == nil { return true } } else { text.append(s) }
        }
        let start = grid.cursorX - text.count
        // Wrapped or cleared: the text is no longer one run on this row.
        guard start >= 0, grid.cursorY >= 0, grid.cursorY < grid.rows, grid.cursorX <= grid.cols else { return true }
        return text.indices.allSatisfy { grid.cell(start + $0, grid.cursorY).scalar == text[$0].value }
    }

    /// The guessed cells and cursor, or nil when the grid alone is the best picture.
    public func overlay(on grid: TermGrid) -> Overlay? {
        guard !entries.isEmpty, pausedUntil <= appliedSeq, grid.flags.contains(.predictEchoOK),
            grid.cursorY >= 0, grid.cursorY < grid.rows, grid.cursorX >= 0
        else { return nil }
        var out = Overlay(cursorX: grid.cursorX, cursorY: grid.cursorY)
        for e in entries {
            guard let s = e.scalar else { break }
            if s == Self.delete {
                // Deleting confirmed text could reach the prompt, which only the laptop knows.
                guard out.cells.popLast() != nil else { break }
                out.cursorX -= 1
            } else {
                // The last column wraps in ways that depend on the program.
                guard out.cursorX < grid.cols - 1 else { break }
                out.cells.append(Cell(x: out.cursorX, y: out.cursorY, scalar: s.value))
                out.cursorX += 1
            }
        }
        return out.cells.isEmpty ? nil : out
    }

    private static let delete: Unicode.Scalar = "\u{7F}"

    /// Only characters sure to take one cell; the rest wait for the laptop.
    private static func predictable(_ s: Unicode.Scalar) -> Bool {
        s == delete || (0x20...0x7E).contains(s.value) || (0xC0...0x17F).contains(s.value)
    }
}
