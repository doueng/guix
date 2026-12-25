import Foundation

// MARK: - What the inbox holds

public struct DecisionOption: Equatable, Sendable {
    public var number: Int
    public var label: String
    public var recommended: Bool

    public init(number: Int, label: String, recommended: Bool) {
        self.number = number
        self.label = label
        self.recommended = recommended
    }
}

public struct DecisionCard: Equatable, Sendable {
    public enum Action: String, Sendable, CaseIterable { case approve, pick, answer, send, discard, accept, `defer`, dismiss }

    public var id: String
    public var version: Int
    public var kind: String
    public var state: String
    public var text: String
    public var details: String
    public var evidence: String
    public var options: [DecisionOption]
    public var draft: String?
    public var blocking: Bool

    public init(
        id: String, version: Int = 1, kind: String, state: String = "open", text: String, details: String = "",
        evidence: String = "", options: [DecisionOption] = [], draft: String? = nil, blocking: Bool = false
    ) {
        self.id = id
        self.version = version
        self.kind = kind
        self.state = state
        self.text = text
        self.details = details
        self.evidence = evidence
        self.options = options
        self.draft = draft
        self.blocking = blocking
    }

    public init(_ j: JSON) {
        let best = j["recommended"]
        self.init(
            id: j["id"].text, version: j["version"].int ?? 1, kind: j["kind"].name ?? "", state: j["state"].name ?? "open",
            text: j["text"].string ?? "",
            details: [j["details"].string, j["why"].string].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: "\n\n"),
            evidence: j["evidence"].text,
            options: j["options"].array.enumerated().map { i, o in
                let label = o.string ?? o["label"].string ?? o["text"].text
                return DecisionOption(
                    number: i + 1, label: label,
                    recommended: o["recommended"].bool || best.int == i + 1 || (best.string != nil && best.string == label))
            },
            draft: j["draft"].string ?? j["draft"]["text"].string ?? j["draft"]["label"].string, blocking: j["blocking"].bool)
    }

    /// What utkik takes for this card now (`utkik.core/step-card`).
    public var actions: Set<Action> {
        switch (kind, state) {
        case ("choice", "open"), ("choice", "drafted"), ("draft", "open"), ("draft", "drafted"):
            draft == nil ? [.pick, .answer, .dismiss] : [.pick, .answer, .send, .discard, .dismiss]
        case ("approval", "open"), ("approval", "drafted"): [.approve, .dismiss]
        case ("triage", "open"), ("triage", "deferred"): [.accept, .defer, .dismiss]
        default: []
        }
    }

    public var isLive: Bool { !actions.isEmpty }

    /// The one action the filled button takes, with its label: nil when no answer is favored.
    public var recommendedChoice: DecisionChoice? {
        if actions.contains(.approve) { return DecisionChoice(action: .approve, label: "Approve") }
        if actions.contains(.pick), let o = options.first(where: \.recommended) {
            return DecisionChoice(action: .pick, label: o.label, option: o.number)
        }
        return nil
    }
}

public struct DecisionChoice: Equatable, Sendable {
    public var action: DecisionCard.Action
    public var label: String
    public var option: Int?
    public var text: String?
    public var until: String?

    public init(action: DecisionCard.Action, label: String, option: Int? = nil, text: String? = nil, until: String? = nil) {
        self.action = action
        self.label = label
        self.option = option
        self.text = text
        self.until = until
    }
}

public struct InboxThread: Equatable, Sendable {
    public var id: String
    public var handle: String
    public var source: String
    public var title: String
    public var preview: String
    public var bucket: String
    public var updatedMs: Double
    public var unread: Bool
    public var cards: [DecisionCard]

    public init(
        id: String, handle: String, source: String = "varv", title: String, preview: String = "", bucket: String,
        updatedMs: Double = 0, unread: Bool = false, cards: [DecisionCard] = []
    ) {
        self.id = id
        self.handle = handle
        self.source = source
        self.title = title
        self.preview = preview
        self.bucket = bucket
        self.updatedMs = updatedMs
        self.unread = unread
        self.cards = cards
    }

    public init(_ j: JSON) {
        self.init(
            id: j["id"].text, handle: j["handle"].string ?? j["id"].text, source: j["source"].name ?? "",
            title: j["title"].string ?? "", preview: j["preview"].string ?? "", bucket: j["bucket"].name ?? "quiet",
            updatedMs: Time.ms(j["updated-at"]), unread: j["unread"].bool, cards: j["cards"].array.map(DecisionCard.init))
    }

    public var needsYou: Bool { bucket == "needs-decision" }
    public var working: Bool { bucket == "working" }
    public var liveCards: [DecisionCard] { cards.filter(\.isLive) }
}

public struct Vent: Equatable, Sendable {
    public var id: String
    public var text: String
    public var area: String
    public var kind: String
    public var status: String
    public var count: Int

    public init(_ j: JSON) {
        id = j["id"].text
        text = j["text"].string ?? ""
        area = j["area"].name ?? ""
        kind = j["kind"].name ?? ""
        status = j["status"].name ?? "open"
        count = max(1, j["count"].int ?? 1)
    }
}

public struct Followup: Equatable, Sendable {
    public var id: String
    public var title: String
    public var why: String
    public var severity: String
    public var thread: String

    public init(_ j: JSON) {
        id = j["id"].text
        title = j["title"].string ?? ""
        why = j["why"].string ?? ""
        severity = j["severity"].name ?? "low"
        thread = j["thread"].text
    }
}

/// Times come as epoch milliseconds or ISO-8601, depending on who wrote them.
public enum Time {
    public static func ms(_ j: JSON) -> Double {
        if let n = j.double { return n }
        guard let s = j.string else { return 0 }
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let d = f.date(from: s) { return d.timeIntervalSince1970 * 1000 }
        f.formatOptions = [.withInternetDateTime]
        return (f.date(from: s)?.timeIntervalSince1970 ?? 0) * 1000
    }

    /// "now", "14m", "3h", "2d"
    public static func age(_ ms: Double) -> String {
        let minutes = Int(max(0, min(ms, 1e15)) / 60_000)
        return minutes < 1 ? "now" : minutes < 60 ? "\(minutes)m" : minutes < 1440 ? "\(minutes / 60)h" : "\(minutes / 1440)d"
    }
}

// MARK: - Decision Compression

/// Threads that ask the same thing, answered together.
public struct DecisionBatch: Equatable, Sendable {
    public struct Item: Equatable, Sendable {
        public var thread: String
        public var card: DecisionCard
        public var choice: DecisionChoice
    }

    public enum Ask: String, Sendable { case land, approve }

    public var ask: Ask
    public var items: [Item]

    public var title: String { ask == .land ? "\(items.count) threads ready to land" : "\(items.count) approvals waiting" }
    public var button: String { "Approve all \(items.count)" }
}

public enum DecisionCompression {
    /// Splits the threads that need the person into batches and the rest, in one pass and in rank
    /// order. A thread is batched only when it has one live card and that card has a favored answer,
    /// so nothing is approved that the row alone would not have offered.
    public static func compress(_ threads: [InboxThread]) -> (batches: [DecisionBatch], rest: [InboxThread]) {
        var items: [DecisionBatch.Ask: [DecisionBatch.Item]] = [:]
        var askOf: [String: DecisionBatch.Ask] = [:]
        for t in threads where t.needsYou {
            let live = t.liveCards
            guard live.count == 1, let choice = live[0].recommendedChoice, let ask = ask(of: live[0], choice), askOf[t.id] == nil
            else { continue }
            askOf[t.id] = ask
            items[ask, default: []].append(.init(thread: t.id, card: live[0], choice: choice))
        }
        let batches = [DecisionBatch.Ask.land, .approve].compactMap { ask -> DecisionBatch? in
            guard let found = items[ask], found.count > 1 else { return nil }
            return DecisionBatch(ask: ask, items: found)
        }
        let batched = Set(batches.flatMap { $0.items.map(\.thread) })
        return (batches, threads.filter { !batched.contains($0.id) })
    }

    private static func ask(of card: DecisionCard, _ choice: DecisionChoice) -> DecisionBatch.Ask? {
        let said = (choice.action == .approve ? card.text : choice.label).lowercased()
        let words = said.split { !$0.isLetter }
        if words.contains("land") || words.contains("merge") {
            // "Do not land yet" is no landing, and belongs in its own row.
            let doubt: Set<Substring> = ["not", "don", "no", "never", "wait", "hold", "before", "without"]
            return words.contains(where: doubt.contains) ? nil : .land
        }
        // Two picks that merely share a recommendation are different questions.
        return choice.action == .approve ? .approve : nil
    }
}

// MARK: - Undo and the outbox

public struct PendingDecision: Equatable, Sendable {
    public var cmdID: String
    public var thread: String
    public var card: String
    public var version: Int
    public var choice: DecisionChoice
    /// When it leaves the phone; until then it can be undone.
    public var sendAt: Double
    /// One undo takes back everything decided in one tap.
    public var group: String

    public var body: JSON {
        var o: [String: JSON] = [
            "cmd_id": .string(cmdID), "thread": .string(thread), "card": .string(card),
            "version": .number(Double(version)), "action": .string(choice.action.rawValue),
        ]
        if let n = choice.option { o["option"] = .number(Double(n)) }
        if let t = choice.text { o["text"] = .string(t) }
        if let u = choice.until { o["until"] = .string(u) }
        return .object(o)
    }
}

/// Decisions on their way: 4 seconds in which Undo still works, then the outbox until the laptop
/// answers. A command keeps its UUID through every retry, so the laptop runs it once.
public struct DecisionQueue: Equatable, Sendable {
    public static let undoWindow = 4.0

    public private(set) var waiting: [PendingDecision] = []
    public private(set) var sent: [PendingDecision] = []
    public private(set) var refused: [String: String] = [:]

    public init(sent: [PendingDecision] = []) { self.sent = sent }

    public struct Target: Sendable {
        public var thread: String
        public var card: DecisionCard
        public var choice: DecisionChoice
        public init(thread: String, card: DecisionCard, choice: DecisionChoice) {
            self.thread = thread
            self.card = card
            self.choice = choice
        }
    }

    /// Queues one tap's decisions. A card that is already on its way is left alone.
    @discardableResult
    public mutating func decide(_ targets: [Target], now: Double, uuid: () -> String) -> String? {
        let group = uuid()
        var any = false
        for t in targets where !sent.contains(where: { $0.card == t.card.id }) {
            waiting.removeAll { $0.card == t.card.id }
            waiting.append(
                PendingDecision(
                    cmdID: uuid(), thread: t.thread, card: t.card.id, version: t.card.version, choice: t.choice,
                    sendAt: now + Self.undoWindow, group: group))
            refused[t.thread] = nil
            any = true
        }
        return any ? group : nil
    }

    /// Takes back a tap; false when it has already left.
    @discardableResult
    public mutating func undo(_ group: String) -> Bool {
        let before = waiting.count
        waiting.removeAll { $0.group == group }
        return waiting.count < before
    }

    /// Moves decisions whose time is up to the outbox and gives them, to store and send. An app going
    /// to the background flushes, because it may never run again.
    public mutating func due(now: Double, flush: Bool = false) -> [PendingDecision] {
        let ready = waiting.filter { flush || $0.sendAt <= now }
        waiting.removeAll { flush || $0.sendAt <= now }
        sent += ready
        return ready
    }

    public mutating func acknowledged(_ cmdID: String, error: String? = nil) {
        guard let i = sent.firstIndex(where: { $0.cmdID == cmdID }) else { return }
        let done = sent.remove(at: i)
        if let error { refused[done.thread] = error }
    }

    /// The threads as they will be: a decided card is gone at once, and comes back if it is undone or refused.
    public func applied(to threads: [InboxThread]) -> [InboxThread] {
        let decided = Set((waiting + sent).map(\.card))
        guard !decided.isEmpty else { return threads }
        return threads.map { t in
            guard t.cards.contains(where: { decided.contains($0.id) }) else { return t }
            var t = t
            t.cards.removeAll { decided.contains($0.id) }
            if t.needsYou, t.liveCards.isEmpty { t.bucket = "quiet" }
            return t
        }
    }

    public struct UndoPill: Equatable, Sendable {
        public var group: String
        public var title: String
        public var secondsLeft: Int
        /// 1 when just decided, 0 when it leaves.
        public var fraction: Double
    }

    /// The newest tap that can still be undone.
    public func pill(now: Double, handle: (String) -> String) -> UndoPill? {
        guard let last = waiting.last, last.sendAt > now else { return nil }
        let same = waiting.filter { $0.group == last.group }
        let verb =
            switch last.choice.action {
            case .approve: "Approved"
            case .pick, .answer, .send: "Answered"
            case .accept: "Accepted"
            case .defer: "Deferred"
            case .dismiss, .discard: "Dismissed"
            }
        let left = last.sendAt - now
        return UndoPill(
            group: last.group, title: same.count > 1 ? "\(verb) \(same.count) threads" : "\(verb) \(handle(last.thread))",
            secondsLeft: min(Int(Self.undoWindow), Int(left.rounded(.up))), fraction: min(1, left / Self.undoWindow))
    }
}

// MARK: - The inbox itself

public struct DecisionInbox: Sendable {
    public private(set) var rev: UInt64 = 0
    public private(set) var threads: [InboxThread] = []
    public var vents: [Vent] = []
    public var followups: [Followup] = []
    public var queue = DecisionQueue()

    public init(threads: [InboxThread] = [], rev: UInt64 = 0) {
        self.threads = threads
        self.rev = rev
    }

    private static func rows(_ j: JSON) -> [InboxThread] {
        j["sections"].isNull
            ? j["threads"].array.map(InboxThread.init) : j["sections"].array.flatMap { $0["threads"].array.map(InboxThread.init) }
    }

    /// INBOX_SNAPSHOT: everything.
    public mutating func take(snapshot j: JSON) {
        threads = Self.rows(j)
        rev = UInt64(max(0, j["rev"].int ?? 0))
        takeSides(j)
    }

    /// INBOX_PATCH: changed threads, `gone` ids and optionally the whole `order`. False when a patch
    /// was missed, so the caller asks for a snapshot.
    public mutating func take(patch j: JSON) -> Bool {
        if let from = j["from"].int, from > 0, UInt64(from) > rev { return false }
        let to = UInt64(max(0, j["rev"].int ?? 0))
        guard to == 0 || to > rev else { return true }
        for t in Self.rows(j) {
            if let i = threads.firstIndex(where: { $0.id == t.id }) { threads[i] = t } else { threads.insert(t, at: 0) }
        }
        let gone = Set(j["gone"].array.map(\.text))
        threads.removeAll { gone.contains($0.id) }
        let order = j["order"].array.map(\.text)
        if !order.isEmpty {
            let rank = Dictionary(zip(order, 0...)) { a, _ in a }
            threads = threads.enumerated().sorted {
                (rank[$0.element.id] ?? Int.max, $0.offset) < (rank[$1.element.id] ?? Int.max, $1.offset)
            }.map(\.element)
        }
        rev = max(rev, to)
        takeSides(j)
        return true
    }

    private mutating func takeSides(_ j: JSON) {
        if !j["vents"].isNull { vents = j["vents"].array.map(Vent.init) }
        if !j["followups"].isNull { followups = j["followups"].array.map(Followup.init) }
    }

    public mutating func replace(_ thread: InboxThread) {
        if let i = threads.firstIndex(where: { $0.id == thread.id }) { threads[i] = thread } else { threads.append(thread) }
    }

    public enum Filter: Int, CaseIterable, Sendable {
        case needsYou, all, backlog, vents, archived

        public var title: String { ["Needs you", "All", "Backlog", "Vents", "Archived"][rawValue] }
    }

    public struct Page: Equatable, Sendable {
        public var batches: [DecisionBatch] = []
        public var threads: [InboxThread] = []
        public var working: [InboxThread] = []
    }

    public func page(_ filter: Filter) -> Page {
        let now = queue.applied(to: threads)
        switch filter {
        case .needsYou:
            let (batches, rest) = DecisionCompression.compress(now.filter(\.needsYou))
            return Page(batches: batches, threads: rest, working: now.filter(\.working))
        case .all: return Page(threads: now.filter { $0.bucket != "archived" })
        case .archived: return Page(threads: now.filter { $0.bucket == "archived" })
        case .backlog, .vents: return Page()
        }
    }

    public func count(_ filter: Filter) -> Int {
        switch filter {
        case .needsYou: queue.applied(to: threads).filter(\.needsYou).count
        case .vents: vents.filter { $0.status == "open" }.count
        case .backlog: followups.count
        case .all, .archived: 0
        }
    }

    public func handle(_ id: String) -> String { threads.first { $0.id == id }?.handle ?? id }
}
