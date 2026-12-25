import Foundation

/// What the first frame of a cold launch draws: the top of the inbox and the last pane, in at most
/// 64 KB that are mapped, not parsed as JSON.
///
///     "AGS1" u32 bodyLength u64 fnv1a(body)   then the body:
///     f64 savedMs, u16 count { str id, handle, title, preview, bucket; f64 updatedMs; u8 flags }
///     u8 hasPane { u16 pane, cols, rows, x, y; u8 app; runs { u16 length, u32 scalar, fg, bg, u16 attrs } }
///     str is u16 length, then UTF-8. All little-endian.
public struct BootSnapshot: Equatable, Sendable {
    public static let maxSize = 64 * 1024
    static let headerSize = 16
    private static let magic: UInt32 = 0x3153_4741
    private static let maxThreads = 40

    public var savedMs: Double
    public var threads: [InboxThread]
    public var pane: TermGrid?

    public init(savedMs: Double, threads: [InboxThread], pane: TermGrid?) {
        self.savedMs = savedMs
        self.threads = threads
        self.pane = pane
    }

    private struct Run: Equatable {
        var cell: TermCell
        var length: UInt16
    }

    /// Always fits `maxSize`: a pane too busy for the room is left out, then the last threads are.
    public func encoded() -> [UInt8] {
        var kept = threads.prefix(Self.maxThreads)
        var screen = pane.map(Self.encode) ?? [0]
        while true {
            var w = ByteWriter(capacity: 8192)
            w.write(savedMs.bitPattern)
            w.write(UInt16(kept.count))
            for t in kept {
                for s in [t.id, t.handle, t.title, t.preview, t.bucket] { Self.write(s, into: &w) }
                w.write(t.updatedMs.bitPattern)
                w.write(UInt8(t.unread ? 1 : 0))
            }
            w.write(contentsOf: screen)
            if w.bytes.count + Self.headerSize <= Self.maxSize {
                var file = ByteWriter(capacity: w.bytes.count + Self.headerSize)
                file.write(Self.magic)
                file.write(UInt32(w.bytes.count))
                file.write(Self.fnv1a(w.bytes))
                file.write(contentsOf: w.bytes)
                return file.bytes
            }
            if screen.count > 1 { screen = [0] } else { kept = kept.dropLast() }
        }
    }

    /// Nil for a file from another version, cut short or damaged: the launch then waits for the network.
    public init?(_ bytes: UnsafeRawBufferPointer) {
        var r = ByteReader(bytes)
        guard let magic = try? r.read(UInt32.self), magic == Self.magic, let length = try? r.read(UInt32.self),
            let sum = try? r.read(UInt64.self), Int(length) == r.remaining
        else { return nil }
        let body = r.rest()
        guard Self.fnv1a(body) == sum, let whole = try? Self.decode(body) else { return nil }
        self = whole
    }

    private static func decode(_ bytes: UnsafeRawBufferPointer) throws -> BootSnapshot {
        var r = ByteReader(bytes)
        let saved = Double(bitPattern: try r.read(UInt64.self))
        let count = try r.read(UInt16.self)
        var threads: [InboxThread] = []
        for _ in 0..<count {
            let s = try (0..<5).map { _ in String(decoding: try r.take(Int(try r.read(UInt16.self))), as: UTF8.self) }
            let updated = Double(bitPattern: try r.read(UInt64.self))
            threads.append(
                InboxThread(
                    id: s[0], handle: s[1], title: s[2], preview: s[3], bucket: s[4], updatedMs: updated,
                    unread: try r.read(UInt8.self) == 1))
        }
        guard try r.read(UInt8.self) == 1 else { return BootSnapshot(savedMs: saved, threads: threads, pane: nil) }
        let pane = try r.read(UInt16.self), cols = Int(try r.read(UInt16.self)), rows = Int(try r.read(UInt16.self))
        let x = Int(try r.read(UInt16.self)), y = Int(try r.read(UInt16.self)), app = try r.read(UInt8.self)
        guard cols <= TermGrid.maxSide, rows <= TermGrid.maxSide else { throw WireError.badValue }
        var cells: [TermCell] = []
        cells.reserveCapacity(cols * rows)
        while cells.count < cols * rows {
            let n = Int(try r.read(UInt16.self))
            guard n > 0, cells.count + n <= cols * rows else { throw WireError.badValue }
            let cell = TermCell(
                scalar: try r.read(UInt32.self), fg: try r.read(UInt32.self), bg: try r.read(UInt32.self),
                attrs: CellAttrs(rawValue: try r.read(UInt16.self)))
            cells.append(contentsOf: repeatElement(cell, count: n))
        }
        let grid = TermGrid(
            snapshotPane: pane, cols: cols, rows: rows, cells: cells, cursorX: x, cursorY: y,
            appKind: AppKind(rawValue: app) ?? .unknown)
        return BootSnapshot(savedMs: saved, threads: threads, pane: grid)
    }

    private static func encode(_ g: TermGrid) -> [UInt8] {
        guard g.cols > 0, g.rows > 0 else { return [0] }
        var w = ByteWriter(capacity: 4096)
        w.write(UInt8(1))
        for v in [g.pane, UInt16(g.cols), UInt16(g.rows), UInt16(clamping: g.cursorX), UInt16(clamping: g.cursorY)] { w.write(v) }
        w.write(g.appKind.rawValue)
        var i = 0
        while i < g.cells.count {
            var n = 1
            while i + n < g.cells.count, n < Int(UInt16.max), g.cells[i + n] == g.cells[i] { n += 1 }
            let c = g.cells[i]
            w.write(UInt16(n))
            w.write(c.scalar)
            w.write(c.fg)
            w.write(c.bg)
            w.write(c.attrs.rawValue)
            i += n
        }
        return w.bytes
    }

    private static func write(_ s: String, into w: inout ByteWriter) {
        var bytes = Array(s.utf8.prefix(300))
        // Cut between characters, not inside one.
        if s.utf8.count > 300 { while let last = bytes.last, last & 0xC0 == 0x80 { bytes.removeLast() }; bytes.removeLast() }
        w.write(UInt16(bytes.count))
        w.write(contentsOf: bytes)
    }

    static func fnv1a<S: Sequence>(_ bytes: S) -> UInt64 where S.Element == UInt8 {
        bytes.reduce(0xcbf2_9ce4_8422_2325) { ($0 ^ UInt64($1)) &* 0x100_0000_01b3 }
    }

    // MARK: the file

    public static func load(from path: String) -> BootSnapshot? {
        guard let d = try? Data(contentsOf: URL(fileURLWithPath: path), options: .alwaysMapped) else { return nil }
        return d.withUnsafeBytes { BootSnapshot($0) }
    }

    public func save(to path: String) throws {
        // A rename, so a launch never maps a half-written file.
        try Data(encoded()).write(to: URL(fileURLWithPath: path), options: .atomic)
    }
}
