/// One terminal cell as kaj sent it; colors are 0xAABBGGRR.
public struct TermCell: Equatable, Sendable {
    public var scalar: UInt32
    public var fg: UInt32
    public var bg: UInt32
    public var attrs: CellAttrs

    public init(scalar: UInt32 = 32, fg: UInt32 = 0, bg: UInt32 = 0, attrs: CellAttrs = []) {
        self.scalar = scalar
        self.fg = fg
        self.bg = bg
        self.attrs = attrs
    }

    public static let blank = TermCell()
    /// The right half of a wide glyph.
    public static let spacer = TermCell(scalar: 0)
}

/// The authoritative screen of one pane. Rows are last-writer-wins by generation, so frames that
/// arrive twice or out of order leave the same screen as frames that arrive once in order.
public struct TermGrid: Equatable, Sendable {
    public enum Applied: Equatable, Sendable {
        case changed
        /// Nothing in it was newer than what the grid holds.
        case stale
        /// A delta for a screen this grid has never seen in full.
        case needsKeyframe
        case otherPane
    }

    public static let maxSide = 1024

    public private(set) var pane: UInt16
    public private(set) var cols = 0
    public private(set) var rows = 0
    public private(set) var gen: UInt64 = 0
    public private(set) var cells: [TermCell] = []
    public private(set) var cursorX = 0
    public private(set) var cursorY = 0
    public private(set) var flags: PhoneFlags = []
    public private(set) var appKind: AppKind = .unknown
    private var keyframeGen: UInt64?
    private var rowGen: [UInt64] = []

    public init(pane: UInt16) { self.pane = pane }

    public var hasScreen: Bool { keyframeGen != nil }

    public func cell(_ x: Int, _ y: Int) -> TermCell { cells[y * cols + x] }

    public mutating func apply(_ frame: [UInt8]) throws -> Applied {
        try frame.withUnsafeBytes { try apply($0) }
    }

    public mutating func apply(_ frame: UnsafeRawBufferPointer) throws -> Applied {
        var next = self, result = Applied.stale, frameGen: UInt64 = 0, column = 0, live = false
        try PhoneFrame.read(frame) { header in
            guard header.pane == next.pane else { result = .otherPane; return false }
            guard header.cols > 0, header.rows > 0, header.cols <= Self.maxSide, header.rows <= Self.maxSide else {
                throw WireError.badValue
            }
            frameGen = header.gen
            if header.flags.contains(.keyframe) {
                guard next.keyframeGen.map({ header.gen > $0 }) ?? true else { return false }
                next.adoptKeyframe(header)
            } else {
                guard let base = next.keyframeGen, header.cols == next.cols, header.rows == next.rows else {
                    // An old delta from before a resize needs nothing; the newer keyframe is already here.
                    if next.keyframeGen == nil || header.gen > next.gen { result = .needsKeyframe }
                    return false
                }
                guard header.gen > base else { return false }
            }
            if header.gen >= next.gen {
                next.gen = header.gen
                next.cursorX = Int(header.cursorX)
                next.cursorY = Int(header.cursorY)
                next.flags = header.flags
                next.appKind = header.appKind
                result = .changed
            }
            return true
        } run: { row, first, fg, bg, attrs, text in
            if first {
                live = row < next.rows && frameGen >= next.rowGen[row]
                guard live else { return }
                column = 0
                next.rowGen[row] = frameGen
                result = .changed
                let start = row * next.cols
                for i in start..<start + next.cols { next.cells[i] = .blank }
            }
            guard live else { return }
            next.write(text, row: row, column: &column, fg: fg, bg: bg, attrs: attrs)
        }
        self = next
        return result
    }

    /// A keyframe replaces every row it is newer than; rows a later delta already set stay.
    private mutating func adoptKeyframe(_ h: PhoneDeltaHeader) {
        let resized = Int(h.cols) != cols || Int(h.rows) != rows
        keyframeGen = h.gen
        if resized {
            // Out of order across a resize: the newer size is the pane's real one.
            guard h.gen >= gen else { return }
            cols = Int(h.cols)
            rows = Int(h.rows)
            cells = Array(repeating: .blank, count: cols * rows)
            rowGen = Array(repeating: h.gen, count: rows)
            return
        }
        for y in 0..<rows where rowGen[y] <= h.gen {
            rowGen[y] = h.gen
            for i in y * cols..<(y + 1) * cols { cells[i] = .blank }
        }
    }

    private mutating func write(
        _ text: UnsafeRawBufferPointer, row: Int, column: inout Int, fg: UInt32, bg: UInt32, attrs: CellAttrs
    ) {
        let wide = attrs.contains(.wide), start = row * cols
        for scalar in String(decoding: text, as: UTF8.self).unicodeScalars {
            guard column < cols else { return }
            cells[start + column] = TermCell(scalar: scalar.value, fg: fg, bg: bg, attrs: attrs)
            column += 1
            if wide, column < cols {
                cells[start + column] = TermCell(scalar: 0, fg: fg, bg: bg, attrs: attrs)
                column += 1
            }
        }
    }

    /// The screen's text, trailing blanks cut: what Copy, the Reader and the snapshot use.
    public func lines() -> [String] {
        var out = (0..<rows).map { y -> String in
            var line = String.UnicodeScalarView()
            for x in 0..<cols {
                let s = cell(x, y).scalar
                if s != 0 { line.append(Unicode.Scalar(s) ?? " ") }
            }
            while line.last == " " { line.removeLast() }
            return String(line)
        }
        while out.last?.isEmpty == true { out.removeLast() }
        return out
    }

    /// The grid a cold launch shows before the network answers. The next keyframe replaces it whatever its generation.
    public init(snapshotPane pane: UInt16, cols: Int, rows: Int, cells: [TermCell], cursorX: Int, cursorY: Int, appKind: AppKind) {
        precondition(cells.count == cols * rows)
        self.pane = pane
        self.cols = cols
        self.rows = rows
        self.cells = cells
        self.cursorX = cursorX
        self.cursorY = cursorY
        self.appKind = appKind
        rowGen = Array(repeating: 0, count: rows)
    }
}
