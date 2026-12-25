/// Reliable, ordered bytes over datagrams: one sender and one receiver per direction of a stream.
/// Offsets count plain stream bytes; a payload's LZ4 flag changes only how those bytes travel.
public struct StreamSender: Sendable {
    /// Every segment but a flush's last is this long and starts on a multiple of it, so a SACK bit
    /// names one segment.
    public static let segment = 1024
    public static let window = 64 * segment

    public struct Timing: Sendable {
        public var minRTO = 0.03
        public var maxRTO = 2.0
        public init() {}
    }

    private struct Segment: Sendable {
        var offset: Int
        var bytes: [UInt8]
        var sentAt: Double?
        var tries = 0
    }

    public let stream: UInt16
    private var pending: [UInt8] = []
    private var pendingFrom = 0
    private var inFlight: [Segment] = []
    private var next = 0
    private let timing: Timing
    /// Smoothed round trip in seconds, set by whoever measures PING/PONG.
    public var srtt = 0.05

    public init(stream: UInt16, timing: Timing = Timing()) {
        self.stream = stream
        self.timing = timing
    }

    public var isIdle: Bool { inFlight.isEmpty && pendingFrom == pending.count }
    /// Bytes ever queued, which is the stream offset the next `send` starts at.
    public var queuedOffset: Int { next + pending.count - pendingFrom }

    public mutating func send(_ bytes: [UInt8]) { pending.append(contentsOf: bytes) }

    public mutating func onAck(_ ack: StreamAck) {
        let base = Int(ack.cumulative)
        guard base <= next else { return }
        inFlight.removeAll { s in
            let end = s.offset + s.bytes.count
            if end <= base { return true }
            guard s.offset >= base else { return false }
            let first = (s.offset - base) / Self.segment, last = (end - 1 - base) / Self.segment
            return last < 64 && (first...last).allSatisfy { ack.sack >> UInt64($0) & 1 == 1 }
        }
    }

    /// The packets to put on the wire at `now`: new segments the window allows, and unacknowledged ones past their timeout.
    public mutating func poll(now: Double) -> [StreamData] {
        var out: [StreamData] = []
        for i in inFlight.indices {
            let rto = min(timing.maxRTO, max(timing.minRTO, srtt * 2) * Double(1 << min(inFlight[i].tries - 1, 6)))
            if let sent = inFlight[i].sentAt, now - sent < rto { continue }
            inFlight[i].sentAt = now
            inFlight[i].tries += 1
            out.append(packet(inFlight[i]))
        }
        while pendingFrom < pending.count {
            // Ends on a segment boundary, so a short flush does not shift every later segment off it.
            let room = Self.segment - next % Self.segment
            let count = min(room, pending.count - pendingFrom)
            guard next + count - (inFlight.first?.offset ?? next) <= Self.window else { break }
            let segment = Segment(
                offset: next, bytes: Array(pending[pendingFrom..<pendingFrom + count]), sentAt: now, tries: 1)
            pendingFrom += count
            next += count
            inFlight.append(segment)
            out.append(packet(segment))
        }
        if pendingFrom == pending.count || pendingFrom > 1 << 20 {
            pending.removeFirst(pendingFrom)
            pendingFrom = 0
        }
        return out
    }

    private func packet(_ s: Segment) -> StreamData {
        StreamData(stream: stream, offset: UInt32(truncatingIfNeeded: s.offset), payload: s.bytes)
    }
}

public struct StreamReceiver: Sendable {
    /// How far past the first hole bytes are kept; a peer that sends further is asked again later.
    public static let window = 256 * 1024

    public let stream: UInt16
    public private(set) var delivered = 0
    private var ahead: [(offset: Int, bytes: [UInt8])] = []

    public init(stream: UInt16) { self.stream = stream }

    /// Takes one packet and gives the bytes that are now in order. The caller acknowledges every packet,
    /// repeats included, because a repeat means an acknowledgement was lost.
    public mutating func receive(_ d: StreamData) throws -> [UInt8] {
        let bytes = d.flags & StreamData.lz4 == 0
            ? d.payload : try d.payload.withUnsafeBytes { try LZ4.decompress($0, limit: 1 << 20) }
        let offset = Int(d.offset)
        guard !bytes.isEmpty, offset + bytes.count > delivered, offset + bytes.count <= delivered + Self.window else {
            return []
        }
        if let same = ahead.firstIndex(where: { $0.offset == offset }) {
            if ahead[same].bytes.count < bytes.count { ahead[same].bytes = bytes }
        } else {
            ahead.insert((offset, bytes), at: ahead.firstIndex { $0.offset > offset } ?? ahead.count)
        }
        var out: [UInt8] = []
        while let head = ahead.first, head.offset <= delivered {
            ahead.removeFirst()
            let skip = delivered - head.offset
            guard skip < head.bytes.count else { continue }
            out.append(contentsOf: head.bytes[skip...])
            delivered += head.bytes.count - skip
        }
        return out
    }

    /// Bit i is set only when all of the i-th kilobyte after the cumulative offset is here.
    public var ack: StreamAck {
        var sack: UInt64 = 0
        var covered = delivered, i = ahead.startIndex
        while i < ahead.endIndex {
            var from = ahead[i].offset, to = from
            while i < ahead.endIndex, ahead[i].offset <= to {
                to = max(to, ahead[i].offset + ahead[i].bytes.count)
                i += 1
            }
            from = max(from, covered)
            covered = to
            let first = (from - delivered + StreamSender.segment - 1) / StreamSender.segment
            let end = (to - delivered) / StreamSender.segment
            if first < min(end, 64) { for bit in first..<min(end, 64) { sack |= 1 << UInt64(bit) } }
        }
        return StreamAck(stream: stream, cumulative: UInt32(truncatingIfNeeded: delivered), sack: sack)
    }
}

/// Which packet numbers arrived: refuses repeats and reports holes, so a lost terminal frame is noticed.
public struct ReplayWindow: Sendable {
    private var highest: UInt32?
    private var seen: UInt64 = 0
    /// Numbers up to here are not waited for any more.
    public private(set) var settled: UInt32 = 0

    public init() {}

    public enum Verdict: Equatable, Sendable {
        case fresh
        /// Numbers before this one are missing.
        case freshAfterGap
        case replayed
    }

    public mutating func accept(_ seq: UInt32) -> Verdict {
        guard let top = highest else {
            highest = seq
            seen = 1
            settled = seq
            return .fresh
        }
        if seq > top {
            let shift = seq - top
            seen = shift >= 64 ? 1 : seen << UInt64(shift) | 1
            highest = seq
            return shift == 1 ? .fresh : .freshAfterGap
        }
        let back = top - seq
        guard back < 64, seen >> UInt64(back) & 1 == 0 else { return .replayed }
        seen |= 1 << UInt64(back)
        return .fresh
    }

    /// Whether a number after the settled one never came.
    public var hasHole: Bool {
        guard let top = highest, top > settled else { return false }
        let span = top - settled
        let want = span >= 64 ? UInt64.max : (1 << UInt64(span)) - 1
        return seen & want != want
    }

    public mutating func settle() { settled = highest ?? 0 }
}
