/// AMP/1 over UDP and the SGTG v2 phone frame, byte for byte as in Tests/AgentsCoreTests/Fixtures/amp1-wire-contract.md.
/// All integers are little-endian.
public enum Amp {
    public static let magic: UInt16 = 0x414D
    public static let version: UInt8 = 1
    public static let headerSize = 16
    public static let port: UInt16 = 8449
    /// Fits Tailscale's 1280-byte MTU after its IPv6 and UDP headers.
    public static let maxPacket = 1200
    public static let streamDataOverhead = 9
    public static let maxStreamPayload = maxPacket - headerSize - streamDataOverhead
    /// A frame body above this is refused before anything is allocated for it.
    public static let maxFrameBody = 16 << 20
}

public enum AmpPacketType: UInt8, CaseIterable, Sendable {
    case hello = 0x01
    case welcome = 0x02
    case ping = 0x03
    case pong = 0x04
    case termInput = 0x10
    case termAck = 0x11
    case termDelta = 0x12
    case termDeltaFrag = 0x13
    case termSub = 0x14
    case streamData = 0x20
    case streamAck = 0x21
}

public struct AmpHeader: Equatable, Sendable {
    public var type: AmpPacketType
    public var connID: UInt64
    public var seq: UInt32

    public init(type: AmpPacketType, connID: UInt64, seq: UInt32) {
        self.type = type
        self.connID = connID
        self.seq = seq
    }

    public init(from r: inout ByteReader) throws {
        guard try r.read(UInt16.self) == Amp.magic else { throw WireError.badMagic }
        let version = try r.read(UInt8.self)
        guard version == Amp.version else { throw WireError.badVersion(version) }
        guard let type = AmpPacketType(rawValue: try r.read()) else { throw WireError.badValue }
        self.init(type: type, connID: try r.read(), seq: try r.read())
    }

    public func encode(into w: inout ByteWriter) {
        w.write(Amp.magic)
        w.write(Amp.version)
        w.write(type.rawValue)
        w.write(connID)
        w.write(seq)
    }
}

public struct AmpHello: Equatable, Sendable {
    public var clientKey: [UInt8]
    public var timestampMs: UInt64
    public var nonce: [UInt8]
    public var signature: [UInt8]
    public var resumeInboxRev: UInt64
    public var resumePane: UInt16
    public var resumePaneGen: UInt64

    public init(
        clientKey: [UInt8], timestampMs: UInt64, nonce: [UInt8], signature: [UInt8] = [],
        resumeInboxRev: UInt64 = 0, resumePane: UInt16 = 0, resumePaneGen: UInt64 = 0
    ) {
        self.clientKey = clientKey
        self.timestampMs = timestampMs
        self.nonce = nonce
        self.signature = signature
        self.resumeInboxRev = resumeInboxRev
        self.resumePane = resumePane
        self.resumePaneGen = resumePaneGen
    }

    /// The bytes before `sig_ed25519`, which the signature covers.
    public var signedBytes: [UInt8] {
        var w = ByteWriter()
        w.write(contentsOf: clientKey)
        w.write(timestampMs)
        w.write(contentsOf: nonce)
        return w.bytes
    }
}

public struct AmpWelcome: Equatable, Sendable {
    public var serverKey: [UInt8]
    public var connID: UInt64
    public var nonce: [UInt8]
    public var signature: [UInt8]
    public var serverTimeMs: UInt64

    public init(serverKey: [UInt8], connID: UInt64, nonce: [UInt8], signature: [UInt8], serverTimeMs: UInt64) {
        self.serverKey = serverKey
        self.connID = connID
        self.nonce = nonce
        self.signature = signature
        self.serverTimeMs = serverTimeMs
    }

    public var signedBytes: [UInt8] {
        var w = ByteWriter()
        w.write(contentsOf: serverKey)
        w.write(connID)
        w.write(contentsOf: nonce)
        return w.bytes
    }
}

public struct TermInput: Equatable, Sendable {
    public static let bracketedPaste: UInt8 = 1
    public static let maxBytes = Amp.maxPacket - Amp.headerSize - 9

    public var pane: UInt16
    public var seq: UInt32
    public var flags: UInt8
    public var bytes: [UInt8]

    public init(pane: UInt16, seq: UInt32, flags: UInt8 = 0, bytes: [UInt8]) {
        self.pane = pane
        self.seq = seq
        self.flags = flags
        self.bytes = bytes
    }
}

public struct TermFragment: Equatable, Sendable {
    public var gen: UInt64
    public var index: UInt8
    public var total: UInt8
    public var chunk: [UInt8]

    public init(gen: UInt64, index: UInt8, total: UInt8, chunk: [UInt8]) {
        self.gen = gen
        self.index = index
        self.total = total
        self.chunk = chunk
    }
}

public struct StreamData: Equatable, Sendable {
    public static let fin: UInt8 = 1
    public static let lz4: UInt8 = 2

    public var stream: UInt16
    public var offset: UInt32
    public var flags: UInt8
    public var payload: [UInt8]

    public init(stream: UInt16, offset: UInt32, flags: UInt8 = 0, payload: [UInt8]) {
        self.stream = stream
        self.offset = offset
        self.flags = flags
        self.payload = payload
    }
}

public struct StreamAck: Equatable, Sendable {
    public var stream: UInt16
    public var cumulative: UInt32
    public var sack: UInt64

    public init(stream: UInt16, cumulative: UInt32, sack: UInt64) {
        self.stream = stream
        self.cumulative = cumulative
        self.sack = sack
    }
}

/// One datagram's payload. `termDelta` keeps the raw frame so the terminal decodes it once, straight into its cells.
public enum AmpPayload: Equatable, Sendable {
    case hello(AmpHello)
    case welcome(AmpWelcome)
    case ping(UInt64)
    case pong(UInt64)
    case termInput(TermInput)
    case termAck(pane: UInt16, gen: UInt64)
    case termDelta(appliedSeq: UInt32, frame: [UInt8])
    case termDeltaFrag(TermFragment)
    case termSub(pane: UInt16, wantKeyframe: Bool)
    case streamData(StreamData)
    case streamAck(StreamAck)

    public var type: AmpPacketType {
        switch self {
        case .hello: .hello
        case .welcome: .welcome
        case .ping: .ping
        case .pong: .pong
        case .termInput: .termInput
        case .termAck: .termAck
        case .termDelta: .termDelta
        case .termDeltaFrag: .termDeltaFrag
        case .termSub: .termSub
        case .streamData: .streamData
        case .streamAck: .streamAck
        }
    }
}

public struct AmpPacket: Equatable, Sendable {
    public var connID: UInt64
    public var seq: UInt32
    public var payload: AmpPayload

    public init(connID: UInt64, seq: UInt32, payload: AmpPayload) {
        self.connID = connID
        self.seq = seq
        self.payload = payload
    }

    public init(decoding bytes: UnsafeRawBufferPointer) throws {
        var r = ByteReader(bytes)
        let header = try AmpHeader(from: &r)
        connID = header.connID
        seq = header.seq
        switch header.type {
        case .hello:
            payload = .hello(AmpHello(
                clientKey: try r.takeArray(32), timestampMs: try r.read(), nonce: try r.takeArray(16),
                signature: try r.takeArray(64), resumeInboxRev: try r.read(), resumePane: try r.read(),
                resumePaneGen: try r.read()))
        case .welcome:
            payload = .welcome(AmpWelcome(
                serverKey: try r.takeArray(32), connID: try r.read(), nonce: try r.takeArray(16),
                signature: try r.takeArray(64), serverTimeMs: try r.read()))
        case .ping: payload = .ping(try r.read())
        case .pong: payload = .pong(try r.read())
        case .termInput:
            let pane = try r.read(UInt16.self), seq = try r.read(UInt32.self), flags = try r.read(UInt8.self)
            let count = Int(try r.read(UInt16.self))
            payload = .termInput(TermInput(pane: pane, seq: seq, flags: flags, bytes: try r.takeArray(count)))
        case .termAck: payload = .termAck(pane: try r.read(), gen: try r.read())
        case .termDelta: payload = .termDelta(appliedSeq: try r.read(), frame: [UInt8](r.rest()))
        case .termDeltaFrag:
            let gen = try r.read(UInt64.self), index = try r.read(UInt8.self), total = try r.read(UInt8.self)
            guard index < total else { throw WireError.badValue }
            payload = .termDeltaFrag(TermFragment(gen: gen, index: index, total: total, chunk: [UInt8](r.rest())))
        case .termSub: payload = .termSub(pane: try r.read(), wantKeyframe: try r.read(UInt8.self) & 1 != 0)
        case .streamData:
            let stream = try r.read(UInt16.self), offset = try r.read(UInt32.self), flags = try r.read(UInt8.self)
            let count = Int(try r.read(UInt16.self))
            payload = .streamData(StreamData(
                stream: stream, offset: offset, flags: flags, payload: try r.takeArray(count)))
        case .streamAck:
            payload = .streamAck(StreamAck(stream: try r.read(), cumulative: try r.read(), sack: try r.read()))
        }
    }

    public func encoded() -> [UInt8] {
        var w = ByteWriter(capacity: 256)
        AmpHeader(type: payload.type, connID: connID, seq: seq).encode(into: &w)
        switch payload {
        case .hello(let h):
            w.write(contentsOf: h.signedBytes)
            w.write(contentsOf: h.signature)
            w.write(h.resumeInboxRev)
            w.write(h.resumePane)
            w.write(h.resumePaneGen)
        case .welcome(let h):
            w.write(contentsOf: h.signedBytes)
            w.write(contentsOf: h.signature)
            w.write(h.serverTimeMs)
        case .ping(let us), .pong(let us): w.write(us)
        case .termInput(let input):
            w.write(input.pane)
            w.write(input.seq)
            w.write(input.flags)
            w.write(UInt16(input.bytes.count))
            w.write(contentsOf: input.bytes)
        case .termAck(let pane, let gen):
            w.write(pane)
            w.write(gen)
        case .termDelta(let applied, let frame):
            w.write(applied)
            w.write(contentsOf: frame)
        case .termDeltaFrag(let f):
            w.write(f.gen)
            w.write(f.index)
            w.write(f.total)
            w.write(contentsOf: f.chunk)
        case .termSub(let pane, let want):
            w.write(pane)
            w.write(UInt8(want ? 1 : 0))
        case .streamData(let d):
            w.write(d.stream)
            w.write(d.offset)
            w.write(d.flags)
            w.write(UInt16(d.payload.count))
            w.write(contentsOf: d.payload)
        case .streamAck(let a):
            w.write(a.stream)
            w.write(a.cumulative)
            w.write(a.sack)
        }
        return w.bytes
    }
}

// MARK: - SGTG v2 phone frame

/// The foreground program a pane shows. Wire values: append, never renumber.
public enum AppKind: UInt8, CaseIterable, Sendable {
    case unknown = 0
    case skal = 1
    case agy = 2
    case claude = 3
    case pi = 4
    case tern = 5
    case jjui = 6
    case varv = 7
    case nvim = 8
    case shell = 9
    case build = 10
}

public struct PhoneFlags: OptionSet, Sendable {
    public let rawValue: UInt8
    public init(rawValue: UInt8) { self.rawValue = rawValue }

    public static let keyframe = PhoneFlags(rawValue: 1 << 0)
    public static let cursorVisible = PhoneFlags(rawValue: 1 << 1)
    /// The bytes after the header are one LZ4 block (the bit kaj calls DEFLATE).
    public static let compressed = PhoneFlags(rawValue: 1 << 2)
    public static let hasStructuredValue = PhoneFlags(rawValue: 1 << 3)
    public static let altScreen = PhoneFlags(rawValue: 1 << 4)
    public static let predictEchoOK = PhoneFlags(rawValue: 1 << 5)
}

public struct PhoneDeltaHeader: Equatable, Sendable {
    public static let size = 22

    public var pane: UInt16
    public var gen: UInt64
    public var cols: UInt16
    public var rows: UInt16
    public var cursorX: Int16
    public var cursorY: Int16
    public var flags: PhoneFlags
    public var appKindRaw: UInt8
    public var changedRows: UInt16

    /// A kind newer than this app reads as unknown rather than failing the frame.
    public var appKind: AppKind { AppKind(rawValue: appKindRaw) ?? .unknown }

    public init(
        pane: UInt16, gen: UInt64, cols: UInt16, rows: UInt16, cursorX: Int16 = 0, cursorY: Int16 = 0,
        flags: PhoneFlags = [], appKindRaw: UInt8 = 0, changedRows: UInt16 = 0
    ) {
        self.pane = pane
        self.gen = gen
        self.cols = cols
        self.rows = rows
        self.cursorX = cursorX
        self.cursorY = cursorY
        self.flags = flags
        self.appKindRaw = appKindRaw
        self.changedRows = changedRows
    }

    public init(from r: inout ByteReader) throws {
        self.init(
            pane: try r.read(), gen: try r.read(), cols: try r.read(), rows: try r.read(), cursorX: try r.read(),
            cursorY: try r.read(), flags: PhoneFlags(rawValue: try r.read()), appKindRaw: try r.read(),
            changedRows: try r.read())
    }

    public func encode(into w: inout ByteWriter) {
        w.write(pane)
        w.write(gen)
        w.write(cols)
        w.write(rows)
        w.write(cursorX)
        w.write(cursorY)
        w.write(flags.rawValue)
        w.write(appKindRaw)
        w.write(changedRows)
    }
}

public struct CellAttrs: OptionSet, Hashable, Sendable {
    public let rawValue: UInt16
    public init(rawValue: UInt16) { self.rawValue = rawValue }

    public static let bold = CellAttrs(rawValue: 0x0001)
    public static let italic = CellAttrs(rawValue: 0x0002)
    public static let wide = CellAttrs(rawValue: 0x0004)
    /// The background is the program's choice, not the pane's translucent default.
    public static let customBackground = CellAttrs(rawValue: 0x0010)
    public static let strikethrough = CellAttrs(rawValue: 0x0020)
    public static let overline = CellAttrs(rawValue: 0x0040)
    public static let underlineMask = CellAttrs(rawValue: 0x0700)
}

public struct RowRun: Equatable, Sendable {
    public var fg: UInt32
    public var bg: UInt32
    public var attrs: CellAttrs
    public var text: [UInt8]

    public init(fg: UInt32, bg: UInt32, attrs: CellAttrs = [], text: [UInt8]) {
        self.fg = fg
        self.bg = bg
        self.attrs = attrs
        self.text = text
    }
}

public struct RowDelta: Equatable, Sendable {
    public var row: UInt16
    public var runs: [RowRun]

    public init(row: UInt16, runs: [RowRun]) {
        self.row = row
        self.runs = runs
    }
}

public enum PhoneFrame {
    /// Kaj caps a pane at 512 rows; 512x1024 cells of four-byte text and run headers stay below this.
    public static let maxBody = 8 << 20

    /// Reads a frame's header, then hands each run to `visit` without copying its text.
    public static func read(
        _ frame: UnsafeRawBufferPointer,
        header onHeader: (PhoneDeltaHeader) throws -> Bool,
        run visit: (_ row: Int, _ firstInRow: Bool, _ fg: UInt32, _ bg: UInt32, _ attrs: CellAttrs,
            _ text: UnsafeRawBufferPointer) throws -> Void
    ) throws {
        var r = ByteReader(frame)
        let header = try PhoneDeltaHeader(from: &r)
        let body = r.rest()
        let plain = header.flags.contains(.compressed) ? try LZ4.decompress(body, limit: maxBody) : nil
        func walk(_ bytes: UnsafeRawBufferPointer, _ visit: (Int, Bool, UInt32, UInt32, CellAttrs, UnsafeRawBufferPointer) throws -> Void) throws {
            var r = ByteReader(bytes)
            for _ in 0..<header.changedRows {
                let row = Int(try r.read(UInt16.self))
                let runs = try r.read(UInt16.self)
                if runs == 0 { try visit(row, true, 0, 0, [], UnsafeRawBufferPointer(start: nil, count: 0)) }
                for i in 0..<runs {
                    let fg = try r.read(UInt32.self), bg = try r.read(UInt32.self)
                    let attrs = CellAttrs(rawValue: try r.read())
                    let count = Int(try r.read(UInt16.self))
                    try visit(row, i == 0, fg, bg, attrs, try r.take(count))
                }
            }
        }
        // Checked in full before the first visit, so a cut frame never leaves half its rows behind.
        func both(_ bytes: UnsafeRawBufferPointer) throws {
            try walk(bytes) { _, _, _, _, _, _ in }
            guard try onHeader(header) else { return }
            try walk(bytes, visit)
        }
        if let plain { try plain.withUnsafeBytes(both) } else { try both(body) }
    }

    public static func encode(_ header: PhoneDeltaHeader, rows: [RowDelta]) -> [UInt8] {
        var body = ByteWriter(capacity: 1024)
        for delta in rows {
            body.write(delta.row)
            body.write(UInt16(delta.runs.count))
            for run in delta.runs {
                body.write(run.fg)
                body.write(run.bg)
                body.write(run.attrs.rawValue)
                body.write(UInt16(run.text.count))
                body.write(contentsOf: run.text)
            }
        }
        var header = header
        header.changedRows = UInt16(rows.count)
        var out = ByteWriter(capacity: body.bytes.count + PhoneDeltaHeader.size)
        header.encode(into: &out)
        out.write(contentsOf: header.flags.contains(.compressed) ? LZ4.compress(body.bytes) : body.bytes)
        return out.bytes
    }
}

/// Joins TERM_DELTA_FRAG chunks. A fragment names no pane and generations restart per pane, so
/// this keeps the few most recent sets and never ranks one generation over another.
public struct FragmentAssembler: Sendable {
    private static let keep = 4
    private var sets: [(gen: UInt64, chunks: [[UInt8]?])] = []

    public init() {}

    /// The TERM_DELTA payload (`last_input_seq_applied`, then the frame) once every chunk of it is here.
    public mutating func add(_ f: TermFragment) -> (appliedSeq: UInt32, frame: [UInt8])? {
        guard f.index < f.total else { return nil }
        var i = sets.firstIndex { $0.gen == f.gen && $0.chunks.count == Int(f.total) }
        if i == nil {
            if sets.count == Self.keep { sets.removeFirst() }
            sets.append((f.gen, Array(repeating: nil, count: Int(f.total))))
            i = sets.count - 1
        }
        sets[i!].chunks[Int(f.index)] = f.chunk
        let whole = sets[i!].chunks.compactMap { $0 }
        guard whole.count == Int(f.total) else { return nil }
        sets.remove(at: i!)
        return Array(whole.joined()).withUnsafeBytes { bytes in
            var r = ByteReader(bytes)
            guard let applied = try? r.read(UInt32.self) else { return nil }
            return (applied, [UInt8](r.rest()))
        }
    }
}

// MARK: - Application frames inside streams

public enum AmpMessage: UInt8, CaseIterable, Sendable {
    case inboxSub = 0x01
    case inboxSnapshot = 0x02
    case inboxPatch = 0x03
    case threadGet = 0x04
    case threadData = 0x05
    case decideCmd = 0x06
    case decideAck = 0x07
    case routerSay = 0x08
    case ventCmd = 0x09
    case followupCmd = 0x0A
    case sessionsList = 0x10
    case transcriptGet = 0x11
    case transcriptDelta = 0x12
    case sessionSend = 0x13
    case kajStatus = 0x20
    case kajCtl = 0x21
    case kajHistoryGet = 0x22
    case kajHistoryData = 0x23
    case kajTableData = 0x24
    case jjRepos = 0x30
    case jjLog = 0x31
    case jjChange = 0x32
    case jjDiffChunk = 0x33
    case jjOplog = 0x34
    case jjPlan = 0x35
    case jjRun = 0x36
    case docsList = 0x40
    case docGet = 0x41
    case docChunk = 0x42
    case heavySnap = 0x50
    case heavyCmd = 0x51
    case machineGet = 0x52
    case machineReboot = 0x53
    case biogateChallenge = 0x60
    case biogateResponse = 0x61

    /// Only these answers span frames; any other is whole whether or not it says so.
    public var isChunked: Bool { [.jjDiffChunk, .docChunk, .transcriptDelta, .kajHistoryData].contains(self) }

    /// The fixed stream the contract puts this message on.
    public var stream: UInt16 {
        switch rawValue {
        case 0x00..<0x10, 0x20, 0x21: 0
        case 0x50...: 3
        default: 1
        }
    }
}

public struct FrameFlags: OptionSet, Sendable {
    public let rawValue: UInt8
    public init(rawValue: UInt8) { self.rawValue = rawValue }

    public static let compressed = FrameFlags(rawValue: 1 << 0)
    public static let finalChunk = FrameFlags(rawValue: 1 << 1)
    public static let error = FrameFlags(rawValue: 1 << 2)
}

public struct AmpFrame: Equatable, Sendable {
    public static let headerSize = 8
    /// Below this LZ4 saves less than a packet's own overhead.
    static let compressAbove = 512

    /// Raw, so a message this app does not know can be skipped by length.
    public var type: UInt8
    public var flags: FrameFlags
    public var reqID: UInt16
    public var body: [UInt8]

    public var message: AmpMessage? { AmpMessage(rawValue: type) }

    public init(type: UInt8, flags: FrameFlags = [], reqID: UInt16 = 0, body: [UInt8]) {
        self.type = type
        self.flags = flags
        self.reqID = reqID
        self.body = body
    }

    public func encoded() -> [UInt8] {
        var flags = flags.subtracting(.compressed), body = body
        if body.count > Self.compressAbove {
            let packed = LZ4.compress(body)
            if packed.count < body.count {
                body = packed
                flags.insert(.compressed)
            }
        }
        var w = ByteWriter(capacity: Self.headerSize + body.count)
        w.write(type)
        w.write(flags.rawValue)
        w.write(reqID)
        w.write(UInt32(body.count))
        w.write(contentsOf: body)
        return w.bytes
    }
}

/// Cuts a stream's in-order bytes into frames, whatever sizes they arrive in.
public struct AmpFrameParser: Sendable {
    private var buffer: [UInt8] = []

    public init() {}

    public mutating func push(_ bytes: [UInt8]) throws -> [AmpFrame] {
        buffer.append(contentsOf: bytes)
        var frames: [AmpFrame] = [], start = 0
        while buffer.count - start >= AmpFrame.headerSize {
            let head = Array(buffer[start..<start + AmpFrame.headerSize])
            let length = head[4...7].reversed().reduce(0) { $0 << 8 | Int($1) }
            guard length <= Amp.maxFrameBody else { throw WireError.tooLarge }
            let end = start + AmpFrame.headerSize + length
            guard buffer.count >= end else { break }
            var flags = FrameFlags(rawValue: head[1])
            var body = Array(buffer[(start + AmpFrame.headerSize)..<end])
            if flags.contains(.compressed) {
                body = try body.withUnsafeBytes { try LZ4.decompress($0, limit: Amp.maxFrameBody) }
                flags.remove(.compressed)
            }
            frames.append(AmpFrame(type: head[0], flags: flags, reqID: UInt16(head[2]) | UInt16(head[3]) << 8, body: body))
            start = end
        }
        buffer.removeFirst(start)
        return frames
    }
}
