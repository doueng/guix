/// The LZ4 block format (no frame header), as AMP/1 carries it. The block does not hold its
/// plain size, so the reader names a limit.
public enum LZ4 {
    private static let minMatch = 4
    /// The format's end rules: the last 5 bytes are literals and no match starts in the last 12.
    private static let lastLiterals = 5
    private static let matchLimit = 12
    private static let maxDistance = 65_535

    public static func decompress(_ src: UnsafeRawBufferPointer, limit: Int) throws -> [UInt8] {
        var out: [UInt8] = []
        out.reserveCapacity(min(limit, src.count * 3))
        var r = ByteReader(src)
        func length(_ nibble: UInt8) throws -> Int {
            var n = Int(nibble)
            if nibble == 15 {
                while true {
                    let more = try r.read(UInt8.self)
                    n += Int(more)
                    guard n <= limit else { throw WireError.tooLarge }
                    if more != 255 { break }
                }
            }
            return n
        }
        while r.remaining > 0 {
            let token = try r.read(UInt8.self)
            let literals = try length(token >> 4)
            guard out.count + literals <= limit else { throw WireError.tooLarge }
            out.append(contentsOf: try r.take(literals))
            if r.remaining == 0 { return out }
            let distance = Int(try r.read(UInt16.self))
            guard distance > 0, distance <= out.count else { throw WireError.badValue }
            let count = try length(token & 15) + minMatch
            guard out.count + count <= limit else { throw WireError.tooLarge }
            // A match may overlap its own output, which repeats a short pattern.
            var from = out.count - distance
            for _ in 0..<count {
                out.append(out[from])
                from += 1
            }
        }
        throw WireError.truncated
    }

    public static func compress(_ src: [UInt8]) -> [UInt8] {
        var out: [UInt8] = []
        out.reserveCapacity(src.count / 2 + 16)
        src.withUnsafeBytes { src in
            let n = src.count
            var table = [Int32](repeating: -1, count: 1 << 12)
            func word(_ i: Int) -> UInt32 { src.loadUnaligned(fromByteOffset: i, as: UInt32.self) }
            func emit(_ anchor: Int, _ end: Int, _ match: (distance: Int, count: Int)?) {
                let literals = end - anchor, extra = (match?.count ?? minMatch) - minMatch
                out.append(UInt8(min(literals, 15) << 4 | (match == nil ? 0 : min(extra, 15))))
                func tail(_ n: Int) {
                    guard n >= 15 else { return }
                    out.append(contentsOf: repeatElement(255, count: (n - 15) / 255))
                    out.append(UInt8((n - 15) % 255))
                }
                tail(literals)
                out.append(contentsOf: src[anchor..<end])
                if let match {
                    out.append(UInt8(match.distance & 0xFF))
                    out.append(UInt8(match.distance >> 8))
                    tail(extra)
                }
            }
            var anchor = 0, i = 0
            while i + matchLimit < n {
                let w = word(i)
                let slot = Int((w &* 2_654_435_761) >> 20)
                let candidate = Int(table[slot])
                table[slot] = Int32(i)
                guard candidate >= 0, i - candidate <= maxDistance, word(candidate) == w else {
                    i += 1
                    continue
                }
                var count = minMatch
                while i + count < n - lastLiterals, src[candidate + count] == src[i + count] { count += 1 }
                emit(anchor, i, (i - candidate, count))
                i += count
                anchor = i
            }
            emit(anchor, n, nil)
        }
        return out
    }
}
