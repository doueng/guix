#if canImport(Network) && canImport(CryptoKit)
import AgentsCore
import Foundation
import Network

/// Moves AMP/1 datagrams between an `AmpSession` and the laptop over plain UDP. All the protocol is
/// in the session; this owns the socket, the clock and the thread they run on.
public final class AmpUdpClient: @unchecked Sendable {
    /// Called on the main queue, in order.
    public var onEvents: (([AmpSession.Event]) -> Void)?
    /// Called on the client's own queue as soon as a frame or a keystroke changed the screen.
    public var onScreen: ((TermSession) -> Void)?

    private let queue = DispatchQueue(label: "dev.engstrand.agents.amp", qos: .userInteractive)
    private let host: NWEndpoint.Host
    private let port: NWEndpoint.Port
    private var session: AmpSession
    private var connection: NWConnection?
    private var paths: NWPathMonitor?
    private var timer: DispatchSourceTimer?
    private var running = false

    public init(host: String, port: UInt16 = Amp.port, identity: AmpIdentity) {
        self.host = NWEndpoint.Host(host)
        self.port = NWEndpoint.Port(rawValue: port) ?? 8449
        session = AmpSession(identity: identity)
    }

    // MARK: the socket

    public func start() {
        queue.async { [self] in
            guard !running else { return }
            running = true
            dial()
            let monitor = NWPathMonitor()
            var last: String?
            monitor.pathUpdateHandler = { [weak self] path in
                let now = path.availableInterfaces.map(\.name).joined(separator: ",") + "\(path.status)"
                defer { last = now }
                guard let self, let last, last != now, running else { return }
                // A new socket from the new network; the connection id carries the session over.
                dial()
                session.pathChanged()
                turn()
            }
            monitor.start(queue: queue)
            paths = monitor
            let t = DispatchSource.makeTimerSource(queue: queue)
            t.schedule(deadline: .now(), repeating: .milliseconds(10), leeway: .milliseconds(2))
            t.setEventHandler { [weak self] in self?.turn() }
            t.resume()
            timer = t
        }
    }

    /// iOS takes the socket of a suspended app, so let it go and dial again on return.
    public func stop() {
        queue.async { [self] in
            running = false
            turn()
            timer?.cancel()
            paths?.cancel()
            connection?.cancel()
            (timer, paths, connection) = (nil, nil, nil)
        }
    }

    private func dial() {
        connection?.cancel()
        let options = NWProtocolUDP.Options()
        let parameters = NWParameters(dtls: nil, udp: options)
        parameters.serviceClass = .interactiveVideo
        parameters.allowFastOpen = true
        let c = NWConnection(host: host, port: port, using: parameters)
        c.stateUpdateHandler = { [weak self, weak c] state in
            guard let self, let c, c === connection, running else { return }
            switch state {
            case .ready: turn()
            case .failed:
                queue.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                    guard let self, connection === c, running else { return }
                    dial()
                }
            default: break
            }
        }
        c.betterPathUpdateHandler = { [weak self, weak c] better in
            guard better, let self, c === connection, running else { return }
            dial()
            session.pathChanged()
        }
        connection = c
        c.start(queue: queue)
        receive(on: c)
    }

    private func receive(on c: NWConnection) {
        c.receiveMessage { [weak self, weak c] data, _, _, error in
            guard let self, let c, c === connection else { return }
            if let data {
                let events = session.receive([UInt8](data), now: now)
                deliver(events)
                turn()
            }
            // An unreachable port reports an error per datagram; the socket itself still works.
            if error == nil || data != nil { return receive(on: c) }
            queue.asyncAfter(deadline: .now() + 0.1) { [weak self, weak c] in
                guard let self, let c, c === connection else { return }
                receive(on: c)
            }
        }
    }

    private var now: Double { ProcessInfo.processInfo.systemUptime }

    private func turn() {
        guard let c = connection else { return }
        let guess = session.term?.overlay
        let (datagrams, events) = session.poll(now: now, wallMs: UInt64(Date().timeIntervalSince1970 * 1000))
        // A guess that ran out of time leaves the screen without a frame from the laptop.
        if let term = session.term, term.overlay != guess { onScreen?(term) }
        c.batch { for d in datagrams { c.send(content: Data(d), completion: .idempotent) } }
        deliver(events)
    }

    private func deliver(_ events: [AmpSession.Event]) {
        var other: [AmpSession.Event] = [], redraw = false
        for e in events { if case .screen(let r) = e { redraw = redraw || r == .changed } else { other.append(e) } }
        if redraw, let term = session.term { onScreen?(term) }
        guard !other.isEmpty else { return }
        DispatchQueue.main.async { [self] in onEvents?(other) }
    }

    // MARK: what the app asks

    /// `sent` gets the request's id on the main queue, before any answer to it can arrive there.
    public func request(_ r: AmpRequest, sent: @escaping (UInt16) -> Void) {
        queue.async { [self] in
            let id = session.request(r.message, body: r.body.bytes)
            DispatchQueue.main.async { sent(id) }
            turn()
        }
    }

    public func cancel(_ id: UInt16) { queue.async { [self] in session.cancel(id) } }

    public func upload(_ bytes: [UInt8]) {
        queue.async { [self] in
            session.upload(bytes)
            turn()
        }
    }

    public func resume(inboxRev: UInt64) { queue.async { [self] in session.inboxRev = inboxRev } }

    public func show(_ term: TermSession) {
        queue.async { [self] in
            session.show(term)
            turn()
        }
    }

    public func type(_ bytes: [UInt8], paste: Bool = false) {
        queue.async { [self] in
            session.type(bytes, paste: paste)
            if let term = session.term { onScreen?(term) }
            turn()
        }
    }
}
#endif
