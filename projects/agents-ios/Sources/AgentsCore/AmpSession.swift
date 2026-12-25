/// The keys and randomness a session needs, passed in so that the core has no crypto of its own.
public struct AmpIdentity: Sendable {
    public var publicKey: [UInt8]
    public var serverKey: [UInt8]
    public var sign: @Sendable ([UInt8]) -> [UInt8]
    /// (signature, signed bytes, public key)
    public var verify: @Sendable ([UInt8], [UInt8], [UInt8]) -> Bool
    public var nonce: @Sendable () -> [UInt8]

    public init(
        publicKey: [UInt8], serverKey: [UInt8], sign: @escaping @Sendable ([UInt8]) -> [UInt8],
        verify: @escaping @Sendable ([UInt8], [UInt8], [UInt8]) -> Bool, nonce: @escaping @Sendable () -> [UInt8]
    ) {
        self.publicKey = publicKey
        self.serverKey = serverKey
        self.sign = sign
        self.verify = verify
        self.nonce = nonce
    }
}

/// The client half of AMP/1 with no socket and no clock: datagrams and the time go in, datagrams
/// and events come out. `AmpUdpClient` runs it on a phone and the tests run it on a simulated network.
public struct AmpSession: Sendable {
    public enum Event: Equatable, Sendable {
        case connected(resumed: Bool)
        case disconnected
        case roundTrip(Double)
        case frame(AmpFrame)
        case screen(TermGrid.Applied)
    }

    /// Silence after which the laptop counts as gone and HELLO starts again.
    public static let silence = 6.0
    public static let pingEvery = 2.0
    public static let maxHelloWait = 4.0

    private struct Request: Sendable {
        var id: UInt16
        var message: AmpMessage
        var body: [UInt8]
    }

    private let identity: AmpIdentity
    public private(set) var connID: UInt64 = 0
    public private(set) var isConnected = false
    public private(set) var term: TermSession?
    public private(set) var srtt = 0.05
    private var pktSeq: UInt32 = 0
    private var helloNonce: [UInt8]?
    private var helloAt: Double?
    private var helloTries = 0
    private var lastHeard = 0.0
    private var lastPing: Double?
    private var window = ReplayWindow()
    private var holeSince: Double?
    /// A keyframe sent before this packet does not answer the latest request: it may predate the loss, the
    /// switch back to another pane, or the delta thrown away for want of a keyframe, that made the phone ask.
    private var staleUntil: UInt32 = 0
    private var senders: [StreamSender] = []
    private var receivers: [StreamReceiver] = []
    private var parsers: [AmpFrameParser] = []
    private var acksDue: Set<UInt16> = []
    private var requests: [Request] = []
    private var nextRequest: UInt16 = 1
    private var out: [[UInt8]] = []
    public var inboxRev: UInt64 = 0

    public init(identity: AmpIdentity) {
        self.identity = identity
        resetStreams()
    }

    private mutating func resetStreams() {
        senders = (0..<4).map { StreamSender(stream: $0) }
        receivers = (0..<4).map { StreamReceiver(stream: $0) }
        parsers = Array(repeating: AmpFrameParser(), count: 4)
        acksDue = []
    }

    // MARK: what the app asks

    /// Sends one frame. A request stays open until its answer ends, and is asked again on a new
    /// connection, so a command's body carries its own `cmd_id`.
    @discardableResult
    public mutating func request(_ message: AmpMessage, body: [UInt8]) -> UInt16 {
        let id = nextRequest
        nextRequest = nextRequest == .max ? 1 : nextRequest + 1
        requests.append(Request(id: id, message: message, body: body))
        // Queued even while the link is down: a resumed connection keeps its streams and asks nothing again.
        put(requests[requests.count - 1])
        return id
    }

    public mutating func cancel(_ id: UInt16) { requests.removeAll { $0.id == id } }

    /// Raw image bytes on the media stream, which no JSON frame shares.
    public mutating func upload(_ bytes: [UInt8]) { senders[2].send(bytes) }

    private mutating func put(_ r: Request) {
        senders[Int(r.message.stream)].send(AmpFrame(type: r.message.rawValue, reqID: r.id, body: r.body).encoded())
    }

    public mutating func show(_ session: TermSession) {
        var next = session
        next.follow(term)
        next.requestKeyframe()
        term = next
    }

    public mutating func type(_ bytes: [UInt8], paste: Bool = false) { term?.type(bytes, paste: paste) }

    /// The phone changed networks: the same connection id from the new address moves the session, so
    /// speak at once instead of waiting for a timer.
    public mutating func pathChanged() {
        lastPing = nil
        if !isConnected { helloAt = nil }
        helloTries = 0
    }

    // MARK: the clock

    /// Everything due by `now`. Call it after each input and at least every 10 ms while anything is unacknowledged.
    public mutating func poll(now: Double, wallMs: UInt64) -> (datagrams: [[UInt8]], events: [Event]) {
        var events: [Event] = []
        if isConnected, now - lastHeard > Self.silence {
            isConnected = false
            helloAt = nil
            helloTries = 0
            events.append(.disconnected)
        }
        guard isConnected else {
            let wait = min(Self.maxHelloWait, 0.25 * Double(1 << min(helloTries, 5)))
            if helloAt.map({ now - $0 >= wait }) ?? true { hello(now: now, wallMs: wallMs) }
            return (drain(), events)
        }
        if lastPing.map({ now - $0 >= Self.pingEvery }) ?? true {
            lastPing = now
            emit(.ping(UInt64(max(0, now) * 1e6)))
        }
        for id in acksDue.sorted() { emit(.streamAck(receivers[Int(id)].ack)) }
        acksDue = []
        for i in senders.indices {
            senders[i].srtt = srtt
            for d in senders[i].poll(now: now) { emit(.streamData(d)) }
        }
        if window.hasHole {
            // The lost packet may have been a frame whose rows nothing sends again.
            if let since = holeSince {
                if now - since > max(0.05, srtt) {
                    term?.requestKeyframe()
                    window.settle()
                    staleUntil = max(staleUntil, window.settled)
                    holeSince = nil
                }
            } else {
                holeSince = now
            }
        } else {
            holeSince = nil
        }
        if term != nil {
            term!.tick(now: now)
            if term!.pollKeyframe(now: now) { emit(.termSub(pane: term!.pane, wantKeyframe: true)) }
            if let input = term!.pollInput(now: now, rto: max(0.03, srtt * 2)) { emit(.termInput(input)) }
        }
        return (drain(), events)
    }

    private mutating func hello(now: Double, wallMs: UInt64) {
        helloAt = now
        helloTries += 1
        let nonce = identity.nonce()
        helloNonce = nonce
        var h = AmpHello(
            clientKey: identity.publicKey, timestampMs: wallMs, nonce: nonce, resumeInboxRev: inboxRev,
            resumePane: term?.pane ?? 0, resumePaneGen: term?.grid.gen ?? 0)
        h.signature = identity.sign(h.signedBytes)
        emit(.hello(h))
    }

    private mutating func emit(_ payload: AmpPayload) {
        pktSeq &+= 1
        out.append(AmpPacket(connID: connID, seq: pktSeq, payload: payload).encoded())
    }

    private mutating func drain() -> [[UInt8]] {
        defer { out = [] }
        return out
    }

    // MARK: the network

    /// Takes one datagram. A bad one is dropped: UDP carries no promise about who sent it.
    public mutating func receive(_ bytes: [UInt8], now: Double) -> [Event] {
        guard let packet = try? bytes.withUnsafeBytes({ try AmpPacket(decoding: $0) }) else { return [] }
        if case .welcome(let w) = packet.payload { return welcome(w, seq: packet.seq, now: now) }
        guard isConnected, packet.connID == connID, window.accept(packet.seq) != .replayed else { return [] }
        lastHeard = now
        switch packet.payload {
        case .pong(let us):
            let sample = now - Double(us) / 1e6
            guard sample >= 0, sample < Self.silence else { return [] }
            srtt = srtt * 0.8 + sample * 0.2
            return [.roundTrip(srtt)]
        case .ping(let t):
            emit(.pong(t))
            return []
        case .termDelta(let applied, let frame):
            guard let r = try? term?.receive(appliedSeq: applied, frame: frame, now: now) else { return [] }
            return screen(r, seq: packet.seq)
        case .termDeltaFrag(let f):
            guard let r = try? term?.receive(f, now: now) else { return [] }
            return screen(r, seq: packet.seq)
        case .streamData(let d):
            let i = Int(d.stream)
            guard i < receivers.count else { return [] }
            acksDue.insert(d.stream)
            guard let plain = try? receivers[i].receive(d), let frames = try? parsers[i].push(plain) else { return [] }
            return frames.map { take($0) }
        case .streamAck(let a):
            if Int(a.stream) < senders.count { senders[Int(a.stream)].onAck(a) }
            return []
        default: return []
        }
    }

    private mutating func screen(_ applied: TermGrid.Applied, seq: UInt32) -> [Event] {
        if applied == .otherPane || applied == .needsKeyframe { staleUntil = max(staleUntil, seq) } else if seq < staleUntil { term?.requestKeyframe() }
        if applied == .changed || applied == .stale, let g = term?.grid { emit(.termAck(pane: g.pane, gen: g.gen)) }
        return [.screen(applied)]
    }

    private mutating func take(_ f: AmpFrame) -> Event {
        if f.reqID != 0, f.message?.isChunked != true || f.flags.contains(.finalChunk) || f.flags.contains(.error) { cancel(f.reqID) }
        return .frame(f)
    }

    private mutating func welcome(_ w: AmpWelcome, seq: UInt32, now: Double) -> [Event] {
        guard !isConnected, w.serverKey == identity.serverKey, w.nonce == helloNonce, w.connID != 0,
            identity.verify(w.signature, w.signedBytes, w.serverKey)
        else { return [] }
        let resumed = w.connID == connID
        helloNonce = nil
        helloTries = 0
        isConnected = true
        lastHeard = now
        lastPing = nil
        if let sent = helloAt { srtt = max(0.001, now - sent) }
        connID = w.connID
        window = ReplayWindow()
        staleUntil = 0
        _ = window.accept(seq)
        holeSince = nil
        term?.requestKeyframe()
        if !resumed {
            resetStreams()
            for r in requests { put(r) }
        }
        return [.connected(resumed: resumed)]
    }
}
