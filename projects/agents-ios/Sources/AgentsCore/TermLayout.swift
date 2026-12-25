/// One instance of the terminal's draw call. `TermShaders.metal` declares the same 16 bytes.
public struct GpuCell: Equatable, Sendable {
    public var glyph: UInt16
    public var attrs: UInt16
    public var fg: UInt32
    public var bg: UInt32
    public var col: UInt16
    public var row: UInt16

    public static let bold: UInt16 = 1 << 0
    public static let italic: UInt16 = 1 << 1
    public static let underline: UInt16 = 1 << 2
    public static let cursor: UInt16 = 1 << 3
    public static let predicted: UInt16 = 1 << 4
    public static let strike: UInt16 = 1 << 5
    public static let link: UInt16 = 1 << 6
    public static let customBackground: UInt16 = 1 << 7

    public init(glyph: UInt16, attrs: UInt16, fg: UInt32, bg: UInt32, col: UInt16, row: UInt16) {
        self.glyph = glyph
        self.attrs = attrs
        self.fg = fg
        self.bg = bg
        self.col = col
        self.row = row
    }
}

/// Which grid cell is drawn where. Columns mode is the screen as it is; Wrap folds each row at the
/// phone's width so nothing needs a sideways scroll.
public struct TermLayout: Equatable, Sendable {
    /// One drawn row: `count` cells of grid row `row` from `from`.
    public struct Line: Equatable, Sendable {
        public var row: Int
        public var from: Int
        public var count: Int
    }

    public private(set) var lines: [Line]
    public let width: Int

    public init(grid: TermGrid, wrapAt width: Int?) {
        guard let width, width > 0, width < grid.cols else {
            self.width = grid.cols
            lines = (0..<grid.rows).map { Line(row: $0, from: 0, count: grid.cols) }
            return
        }
        self.width = width
        lines = []
        for y in 0..<grid.rows {
            var end = grid.cols
            while end > 0, Self.isEmpty(grid.cell(end - 1, y)) { end -= 1 }
            if y == grid.cursorY { end = min(grid.cols, max(end, grid.cursorX + 1)) }
            var from = 0
            repeat {
                var count = min(width, grid.cols - from)
                // A wide glyph is not cut in half.
                if count > 1, from + count < grid.cols, grid.cell(from + count, y).scalar == 0 { count -= 1 }
                lines.append(Line(row: y, from: from, count: count))
                from += count
            } while from < end
        }
    }

    private static func isEmpty(_ c: TermCell) -> Bool {
        (c.scalar == 32 || c.scalar == 0) && !c.attrs.contains(.customBackground)
    }

    /// The grid cell drawn at a column and line, for taps.
    public func source(column: Int, line: Int) -> (x: Int, y: Int)? {
        guard lines.indices.contains(line), column >= 0, column < lines[line].count else { return nil }
        return (lines[line].from + column, lines[line].row)
    }

    public func place(x: Int, y: Int) -> (column: Int, line: Int)? {
        guard let i = lines.firstIndex(where: { $0.row == y && x >= $0.from && x < $0.from + $0.count }) else { return nil }
        return (x - lines[i].from, i)
    }

    /// Writes the frame's instances and gives how many. `glyph` names an atlas slot; `out` needs
    /// `lines.count * width` of room.
    public func fill(
        _ out: UnsafeMutableBufferPointer<GpuCell>, grid: TermGrid, overlay: PredictEcho.Overlay?, links: [TermLink],
        glyph: (UInt32, CellAttrs) -> UInt16
    ) -> Int {
        var n = 0
        let cursorOn = overlay != nil || grid.flags.contains(.cursorVisible)
        let cx = overlay?.cursorX ?? grid.cursorX, cy = overlay?.cursorY ?? grid.cursorY
        for (lineAt, line) in lines.enumerated() {
            for column in 0..<line.count {
                guard n < out.count else { return n }
                let x = line.from + column
                var cell = grid.cell(x, line.row), bits: UInt16 = 0
                if let guess = overlay?.cells.first(where: { $0.x == x && $0.y == line.row }) {
                    cell = TermCell(scalar: guess.scalar, fg: cell.fg, bg: cell.bg)
                    bits |= GpuCell.predicted
                }
                if cell.attrs.contains(.bold) { bits |= GpuCell.bold }
                if cell.attrs.contains(.italic) { bits |= GpuCell.italic }
                if !cell.attrs.isDisjoint(with: .underlineMask) { bits |= GpuCell.underline }
                if cell.attrs.contains(.strikethrough) { bits |= GpuCell.strike }
                if cell.attrs.contains(.customBackground) { bits |= GpuCell.customBackground }
                if cursorOn, x == cx, line.row == cy { bits |= GpuCell.cursor }
                if links.contains(where: { $0.row == line.row && $0.columns.contains(x) }) { bits |= GpuCell.link }
                out[n] = GpuCell(
                    glyph: glyph(cell.scalar, cell.attrs), attrs: bits, fg: cell.fg, bg: cell.bg, col: UInt16(column),
                    row: UInt16(lineAt))
                n += 1
            }
        }
        return n
    }
}

/// Something on the screen that opens when tapped.
public struct TermLink: Equatable, Sendable {
    public enum Target: Equatable, Sendable {
        case url(String)
        /// A super thread or Worker, by the id that varv prints.
        case thread(String)
        case doc(String)
    }

    public var row: Int
    public var columns: Range<Int>
    public var target: Target

    public static func find(in grid: TermGrid) -> [TermLink] {
        (0..<grid.rows).flatMap { y in
            find(scalars: (0..<grid.cols).map { grid.cell($0, y).scalar }).map { TermLink(row: y, columns: $0.0, target: $0.1) }
        }
    }

    /// The links in one row, by column.
    public static func find(scalars: [UInt32]) -> [(Range<Int>, Target)] {
        var found: [(Range<Int>, Target)] = [], at = 0
        while at < scalars.count {
            guard !breaks(scalars[at]) else {
                at += 1
                continue
            }
            var end = at
            while end < scalars.count, !breaks(scalars[end]) { end += 1 }
            var stop = end
            while stop > at, ".,:;!?".unicodeScalars.contains(where: { $0.value == scalars[stop - 1] }) { stop -= 1 }
            let word = String(String.UnicodeScalarView(scalars[at..<stop].compactMap(Unicode.Scalar.init)))
            if let t = target(word) { found.append((at..<stop, t)) }
            at = end
        }
        return found
    }

    private static func breaks(_ s: UInt32) -> Bool { s <= 32 || "()[]{}<>\"'`│┃|,".unicodeScalars.contains { $0.value == s } }

    public static func target(_ word: String) -> Target? {
        if word.hasPrefix("https://") || word.hasPrefix("http://") { return word.count > 8 ? .url(word) : nil }
        if word.hasSuffix(".html"), word.contains("/"), !word.contains("://") { return .doc(word) }
        if let first = word.first, first == "T" || first == "W", (2...7).contains(word.count),
            word.dropFirst().allSatisfy({ $0.isASCII && $0.isNumber })
        {
            return .thread(word)
        }
        return nil
    }
}
