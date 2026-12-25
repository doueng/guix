/// One pane as the phone holds it: the confirmed grid, the guesses on top, and typed input on
/// its way out.
public struct TermSession: Sendable {
    public private(set) var grid: TermGrid
    public private(set) var echo = PredictEcho()
    private var assembler = FragmentAssembler()
    private var queue: [TermInput] = []
    private var sentAt: Double?
    private var tries = 0
    private var nextSeq: UInt32 = 1
    private var knowsCount = false
    private var keyframeAskedAt: Double?
    public private(set) var needsKeyframe = true

    public init(pane: UInt16) { grid = TermGrid(pane: pane) }

    public init(snapshot: TermGrid) { grid = snapshot }

    public var pane: UInt16 { grid.pane }
    public var overlay: PredictEcho.Overlay? { echo.overlay(on: grid) }
    public var hasUnconfirmedInput: Bool { !queue.isEmpty }

    /// Takes over the numbering of the pane shown before. Kaj counts input per phone, not per pane, so
    /// a number used twice would be refused as a repeat and look confirmed. The first session of a
    /// connection cannot know the count, so its input waits for the first frame, which tells it.
    mutating func follow(_ old: TermSession?) {
        knowsCount = old?.knowsCount ?? false
        if let old, old.nextSeq > nextSeq { renumber(from: old.nextSeq) }
    }

    private mutating func renumber(from first: UInt32) {
        nextSeq = first
        for i in queue.indices {
            queue[i].seq = nextSeq
            nextSeq += 1
        }
        sentAt = nil
        tries = 0
        echo.reset()
    }

    // MARK: typing

    public mutating func type(_ bytes: [UInt8], paste: Bool = false) {
        guard !bytes.isEmpty else { return }
        let flags = paste ? TermInput.bracketedPaste : 0
        var rest = bytes[...]
        while !rest.isEmpty {
            let unsent = queue.count > (sentAt == nil ? 0 : 1)
            if unsent, let last = queue.last, last.flags == flags, last.bytes.count < TermInput.maxBytes, !paste {
                let part = rest.prefix(TermInput.maxBytes - last.bytes.count)
                queue[queue.count - 1].bytes.append(contentsOf: part)
                rest = rest.dropFirst(part.count)
            } else {
                let part = rest.prefix(TermInput.maxBytes)
                queue.append(TermInput(pane: pane, seq: nextSeq, flags: flags, bytes: Array(part)))
                nextSeq += 1
                rest = rest.dropFirst(part.count)
            }
        }
        if paste { echo.reset() } else { echo.typed(bytes, seq: queue.last!.seq, grid: grid) }
    }

    /// The input to put on the wire now. One packet is out at a time: the laptop refuses any
    /// number below the highest it has typed, so a lost packet overtaken by the next would be lost for good.
    public mutating func pollInput(now: Double, rto: Double) -> TermInput? {
        guard knowsCount, let head = queue.first else { return nil }
        if let at = sentAt, now - at < rto * Double(1 << min(max(tries - 1, 0), 5)) { return nil }
        sentAt = now
        tries += 1
        return head
    }

    /// Whether to ask for the whole screen again, at most every quarter second.
    public mutating func pollKeyframe(now: Double) -> Bool {
        guard needsKeyframe, keyframeAskedAt.map({ now - $0 >= 0.25 }) ?? true else { return false }
        keyframeAskedAt = now
        return true
    }

    public mutating func requestKeyframe() { needsKeyframe = true }

    // MARK: frames

    /// Takes one TERM_DELTA and says what it did to the grid.
    public mutating func receive(appliedSeq: UInt32, frame: [UInt8], now: Double) throws -> TermGrid.Applied {
        let result = try grid.apply(frame)
        switch result {
        case .otherPane:
            // A TERM_SUB from before the switch can arrive after the newer one and win.
            needsKeyframe = true
            return result
        case .needsKeyframe: needsKeyframe = true
        case .changed, .stale: if grid.hasScreen { needsKeyframe = needsKeyframe && !frameIsKeyframe(frame) }
        }
        let knewCount = knowsCount
        knowsCount = true
        if appliedSeq >= nextSeq || (!knewCount && queue.first.map { appliedSeq >= $0.seq } ?? false) {
            // Kaj still counts from an earlier connection, so everything numbered lower would be refused as a repeat.
            guard appliedSeq < UInt32.max - 1 << 20 else { return result }
            renumber(from: appliedSeq + 1)
            return result
        }
        if let head = queue.first, appliedSeq >= head.seq {
            queue.removeAll { $0.seq <= appliedSeq }
            sentAt = nil
            tries = 0
        }
        if result != .needsKeyframe { echo.confirmed(appliedSeq, grid: grid, now: now) }
        return result
    }

    public mutating func receive(_ fragment: TermFragment, now: Double) throws -> TermGrid.Applied? {
        guard let whole = assembler.add(fragment) else { return nil }
        return try receive(appliedSeq: whole.appliedSeq, frame: whole.frame, now: now)
    }

    public mutating func tick(now: Double) { echo.expire(grid: grid, now: now) }

    private func frameIsKeyframe(_ frame: [UInt8]) -> Bool {
        frame.count > 18 && PhoneFlags(rawValue: frame[18]).contains(.keyframe)
    }
}
