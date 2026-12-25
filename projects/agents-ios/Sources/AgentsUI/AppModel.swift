#if canImport(UIKit)
import AgentsCore
import AgentsNet
import UIKit

struct Refusal: Error { var message: String }

/// Where the laptop is and which key it answers with.
public struct Laptop: Equatable, Sendable {
    public var host: String
    public var port: UInt16
    public var key: [UInt8]
}

/// Everything the screens show, and the one connection behind it. Main thread only.
public final class AppModel {
    enum Change: Hashable { case inbox, link, screen, tabs, system, biogate, sessions }

    private struct Listener {
        weak var owner: AnyObject?
        var run: (Change) -> Void
    }

    private struct Waiting {
        var chunk: (([UInt8]) -> Void)?
        var done: (Result<[UInt8], Refusal>) -> Void
        var soFar: [UInt8] = []
    }

    private(set) var laptop: Laptop?
    private(set) var inbox: DecisionInbox
    private(set) var term: TermSession?
    private(set) var tabs: [KajTab] = []
    private(set) var system = SystemState()
    private(set) var challenges: [BiogateChallenge] = []
    private(set) var biogateProblem: String?
    private(set) var sessions: [SessionInfo] = []
    private(set) var isConnected = false
    private(set) var roundTrip: Double?
    private(set) var frequency: CommandFrequency

    private var listeners: [Listener] = []
    private var client: AmpUdpClient?
    private var waiting: [UInt16: Waiting] = [:]
    private let store: LocalStore?
    private let snapshot: String
    let caches: URL
    private var clock: Timer?

    /// Reads only the mapped snapshot and the small tables, so the first frame has its rows.
    public init(folder: URL, caches: URL) {
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        self.caches = caches
        snapshot = folder.appendingPathComponent("boot.snapshot").path
        store = try? LocalStore(path: folder.appendingPathComponent("agents.sqlite").path)
        let boot = BootSnapshot.load(from: snapshot)
        inbox = DecisionInbox(threads: boot?.threads ?? [])
        inbox.queue = DecisionQueue(sent: (try? store?.outbox()) ?? [])
        term = boot?.pane.map(TermSession.init(snapshot:))
        frequency = (try? store?.commandFrequency()) ?? CommandFrequency()
        if let host = store?[config: "host"], let key = store?[config: "key"].flatMap(PeerIdentity.bytes(hex:)) {
            laptop = Laptop(host: host, port: store?[config: "port"].flatMap(UInt16.init) ?? Amp.port, key: key)
        }
    }

    public var isPaired: Bool { laptop != nil }

    // MARK: listening

    func listen(_ owner: AnyObject, _ run: @escaping (Change) -> Void) {
        listeners.removeAll { $0.owner == nil }
        listeners.append(Listener(owner: owner, run: run))
    }

    private func changed(_ c: Change) { for l in listeners where l.owner != nil { l.run(c) } }

    // MARK: the connection

    public func pair(host: String, port: UInt16, key: [UInt8]) {
        store?[config: "host"] = host
        store?[config: "port"] = String(port)
        store?[config: "key"] = PeerIdentity.hex(key)
        laptop = Laptop(host: host, port: port, key: key)
        client?.stop()
        client = nil
        resume()
    }

    public func resume() {
        guard let laptop else { return }
        if client == nil {
            guard let identity = try? PeerIdentity.session(serverKey: laptop.key) else { return }
            let c = AmpUdpClient(host: laptop.host, port: laptop.port, identity: identity)
            c.onEvents = { [weak self] events in events.forEach { self?.take($0) } }
            c.onScreen = { [weak self] term in
                DispatchQueue.main.async {
                    guard let self, self.term?.pane == term.pane else { return }
                    self.term = term
                    self.changed(.screen)
                }
            }
            c.resume(inboxRev: inbox.rev)
            if let term { c.show(term) }
            client = c
            for d in inbox.queue.sent { deliver(d) }
        }
        client?.start()
    }

    public func suspend() {
        // The app may never run again, so nothing decided is left in the undo window.
        settle(flush: true)
        try? BootSnapshot(savedMs: Date().timeIntervalSince1970 * 1000, threads: inbox.threads, pane: term?.grid).save(to: snapshot)
        client?.stop()
    }

    private func take(_ event: AmpSession.Event) {
        switch event {
        case .connected(let resumed):
            isConnected = true
            if !resumed {
                // A session the laptop has no memory of follows nothing yet.
                send(.inbox(since: inbox.rev))
                send(.kajStatus)
                refreshSystem()
            }
            changed(.link)
        case .disconnected:
            isConnected = false
            changed(.link)
        case .roundTrip(let s):
            roundTrip = s
            changed(.link)
        case .frame(let f): take(f)
        case .screen: break
        }
    }

    private func take(_ f: AmpFrame) {
        if f.reqID != 0, var w = waiting[f.reqID] {
            guard !f.flags.contains(.error) else {
                waiting[f.reqID] = nil
                let said = JSON(f.body)?["error"].string ?? String(decoding: f.body, as: UTF8.self)
                w.done(.failure(Refusal(message: said.isEmpty ? "The laptop refused" : said)))
                return
            }
            w.soFar += f.body
            w.chunk?(w.soFar)
            if f.message?.isChunked != true || f.flags.contains(.finalChunk) {
                waiting[f.reqID] = nil
                w.done(.success(w.soFar))
            } else {
                waiting[f.reqID] = w
            }
        }
        guard !f.flags.contains(.error), let message = f.message else { return }
        switch message {
        case .inboxSnapshot: withBody(f) { inbox.take(snapshot: $0) } then: { .inbox }
        case .inboxPatch:
            guard let j = JSON(f.body) else { return }
            if !inbox.take(patch: j) { send(.inbox(since: 0)) }
            changed(.inbox)
        case .decideAck: withBody(f) { acknowledge($0) } then: { .inbox }
        case .kajStatus: withBody(f) { take(tabs: $0) } then: { .tabs }
        case .sessionsList:
            withBody(f) { j in sessions = (j["sessions"].isNull ? j : j["sessions"]).array.map(SessionInfo.init) } then: { .sessions }
        case .heavySnap: withBody(f) { system.take(heavy: $0) } then: { .system }
        case .machineGet: withBody(f) { system.take(machine: $0) } then: { .system }
        case .biogateChallenge:
            withBody(f) { j in
                guard let c = BiogateChallenge(j) else { return }
                challenges.removeAll { $0.id == c.id }
                challenges.append(c)
            } then: { .biogate }
        default: break
        }
    }

    private func withBody(_ f: AmpFrame, _ take: (JSON) -> Void, then change: () -> Change) {
        guard let j = JSON(f.body) else { return }
        take(j)
        changed(change())
    }

    // MARK: asking

    func send(_ r: AmpRequest) { client?.request(r) { _ in } }

    /// `chunk` gets everything so far, each time more arrives.
    func ask(_ r: AmpRequest, chunk: (([UInt8]) -> Void)? = nil, done: @escaping (Result<[UInt8], Refusal>) -> Void) {
        guard let client else { return done(.failure(Refusal(message: "Not paired with a laptop"))) }
        client.request(r) { [weak self] id in self?.waiting[id] = Waiting(chunk: chunk, done: done) }
    }

    func json(_ r: AmpRequest, done: @escaping (Result<JSON, Refusal>) -> Void) {
        ask(r) { result in
            done(result.flatMap { JSON($0).map(Result.success) ?? .failure(Refusal(message: "The laptop sent something unreadable")) })
        }
    }

    static func uuid() -> String { UUID().uuidString.lowercased() }
    private var now: Double { Date().timeIntervalSince1970 }

    // MARK: decisions

    var undo: DecisionQueue.UndoPill? { inbox.queue.pill(now: now, handle: inbox.handle) }

    func decide(_ targets: [DecisionQueue.Target]) {
        guard inbox.queue.decide(targets, now: now, uuid: Self.uuid) != nil else { return }
        Haptics.shared.success()
        if clock == nil {
            let t = Timer(timeInterval: 0.25, repeats: true) { [weak self] _ in self?.settle() }
            RunLoop.main.add(t, forMode: .common)
            clock = t
        }
        changed(.inbox)
    }

    func decide(_ batch: DecisionBatch) {
        decide(batch.items.map { .init(thread: $0.thread, card: $0.card, choice: $0.choice) })
    }

    func undo(_ group: String) {
        inbox.queue.undo(group)
        changed(.inbox)
    }

    private func settle(flush: Bool = false) {
        let ready = inbox.queue.due(now: now, flush: flush)
        if !ready.isEmpty {
            // Stored first: a crash between the two sends it again, under the same id.
            try? store?.saveOutbox(inbox.queue.sent)
            ready.forEach(deliver)
        }
        if inbox.queue.waiting.isEmpty {
            clock?.invalidate()
            clock = nil
        }
        changed(.inbox)
    }

    private func deliver(_ d: PendingDecision) {
        client?.request(.decide(d)) { [weak self] id in
            self?.waiting[id] = Waiting(done: { result in
                guard let self, case .failure(let r) = result else { return }
                self.inbox.queue.acknowledged(d.cmdID, error: r.message)
                try? self.store?.saveOutbox(self.inbox.queue.sent)
                self.changed(.inbox)
            })
        }
    }

    private func acknowledge(_ j: JSON) {
        inbox.queue.acknowledged(j["cmd_id"].text, error: j["error"].string)
        if !j["thread"]["id"].isNull { inbox.replace(InboxThread(j["thread"])) }
        try? store?.saveOutbox(inbox.queue.sent)
    }

    func thread(_ id: String) -> InboxThread? {
        inbox.queue.applied(to: inbox.threads).first { $0.id == id || $0.handle == id }
    }

    // MARK: the terminal

    private func take(tabs j: JSON) {
        let (list, active) = KajTab.list(j)
        tabs = list
        let shown = term.map { t in list.contains { $0.id == t.pane } } ?? false
        if !shown, let first = active ?? list.first?.id { open(pane: first) }
    }

    func open(pane: UInt16) {
        guard term?.pane != pane else { return }
        let t = TermSession(pane: pane)
        term = t
        client?.show(t)
        send(.kaj(.selectTab, pane))
        changed(.screen)
    }

    func type(_ bytes: [UInt8], paste: Bool = false) {
        guard !bytes.isEmpty else { return }
        client?.type(bytes, paste: paste)
    }

    func used(_ command: String, in kind: AppKind) {
        let use = frequency.record(kind, command, now: now)
        try? store?.saveUse(kind, command, use)
    }

    func dock(_ kind: AppKind) -> [AppCommand] { AppCommands.dock(kind, used: frequency, now: now) }

    func scrollback(_ pane: UInt16, done: @escaping ([String]) -> Void) {
        if let kept = try? store?.scrollback(pane: pane), !kept.isEmpty { done(kept) }
        json(.history(pane, lines: 5000)) { [weak self] result in
            guard case .success(let j) = result else { return }
            let lines = j["lines"].array.map(\.text)
            try? self?.store?.saveScrollback(pane: pane, lines: lines)
            done(lines)
        }
    }

    subscript(setting key: String) -> String? {
        get { store?[config: key] }
        set { store?[config: key] = newValue }
    }

    // MARK: sessions, system, biogate

    func upload(_ jpeg: Data) { client?.upload([UInt8](jpeg)) }

    func refreshSystem() {
        send(.heavy)
        send(.machine)
    }

    func answer(_ c: BiogateChallenge, approve: Bool, signature: [UInt8]) {
        biogateProblem = nil
        json(.biogate(c, approve: approve, signature: signature)) { [weak self] result in
            guard case .failure(let e) = result else { return }
            self?.biogateProblem = "\(c.command): \(e.message)"
            self?.changed(.biogate)
        }
        challenges.removeAll { $0.id == c.id }
        changed(.biogate)
    }

    func expire(_ c: BiogateChallenge) {
        challenges.removeAll { $0.id == c.id }
        changed(.biogate)
    }
}
#endif
