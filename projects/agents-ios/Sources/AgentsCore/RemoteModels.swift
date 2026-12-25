/// A skal value shown as a table: strings and numbers with a sort and a filter.
public struct SkalTable: Equatable, Sendable {
    public private(set) var columns: [String]
    public private(set) var rows: [[JSON]]

    public init(columns: [String], rows: [[JSON]]) {
        self.columns = columns
        self.rows = rows
    }

    /// Takes `{columns, rows}` or a plain list of records.
    public init?(_ j: JSON) {
        if !j["columns"].isNull {
            self.init(columns: j["columns"].array.map(\.text), rows: j["rows"].array.map(\.array))
            return
        }
        let records = (j["value"].isNull ? j : j["value"]).array
        var names: [String] = []
        for case .object(let o) in records { for k in o.keys.sorted() where !names.contains(k) { names.append(k) } }
        guard !names.isEmpty else { return nil }
        self.init(columns: names, rows: records.map { r in names.map { r[$0] } })
    }

    public func isNumeric(_ column: Int) -> Bool {
        let values = rows.compactMap { $0.indices.contains(column) ? $0[column] : nil }.filter { !$0.isNull }
        return !values.isEmpty && values.allSatisfy { $0.double != nil }
    }

    public func view(filter: String, sortedBy column: Int?, descending: Bool) -> [[JSON]] {
        let needle = filter.lowercased()
        let kept = needle.isEmpty ? rows : rows.filter { $0.contains { $0.text.lowercased().contains(needle) } }
        guard let column, columns.indices.contains(column) else { return kept }
        let keyed = kept.enumerated().map { ($0.offset, $0.element.indices.contains(column) ? $0.element[column] : .null, $0.element) }
        return keyed.sorted { a, b in
            // Empty cells stay last whichever way the column runs.
            if a.1.isNull != b.1.isNull { return b.1.isNull }
            let less = Self.less(a.1, b.1), more = Self.less(b.1, a.1)
            return less == more ? a.0 < b.0 : descending ? more : less
        }.map(\.2)
    }

    private static func less(_ a: JSON, _ b: JSON) -> Bool {
        if let x = a.double, let y = b.double { return x < y }
        if (a.double == nil) != (b.double == nil) { return a.double != nil }
        return a.text.lowercased() < b.text.lowercased()
    }
}

public struct TranscriptMessage: Equatable, Sendable {
    public enum Role: String, Sendable { case user, assistant, tool }

    public struct Call: Equatable, Sendable {
        public var id: String
        public var name: String
        public var text: String
    }

    public var index: Int
    public var role: Role
    public var text: String
    public var calls: [Call]
    /// The call a tool's output answers.
    public var answers: String?

    public init(_ j: JSON) {
        index = j["i"].int ?? 0
        role = Role(rawValue: j["role"].name ?? "") ?? .assistant
        text = j["text"].string ?? ""
        calls = (j["calls"].isNull ? j["tool_calls"] : j["calls"]).array.map {
            let f = $0["function"]
            return Call(
                id: $0["id"].text, name: $0["name"].string ?? f["name"].text,
                text: $0["text"].string ?? $0["code"].string ?? f["arguments"].text)
        }
        answers = j["call"].string
    }

    /// A transcript only grows, except that its last message may still be streaming.
    public static func merge(_ old: [TranscriptMessage], _ new: [TranscriptMessage]) -> [TranscriptMessage] {
        guard let first = new.map(\.index).min() else { return old }
        let fresh = Dictionary(new.map { ($0.index, $0) }) { $1 }
        return old.filter { $0.index < first || fresh[$0.index] == nil && $0.index <= (old.last?.index ?? 0) }.filter { fresh[$0.index] == nil }
            + fresh.values.sorted { $0.index < $1.index }
    }
}

public struct SessionInfo: Equatable, Sendable {
    public var id: String
    public var title: String
    public var project: String
    public var busy: Bool

    public init(_ j: JSON) {
        id = j["id"].text
        title = j["title"].string ?? ""
        project = j["project"].text
        busy = j["busy"].bool
    }
}

public struct KajTab: Equatable, Sendable {
    public var id: UInt16
    public var title: String

    /// The open tabs of a KAJ_STATUS, in strip order, and the active one.
    public static func list(_ j: JSON) -> (tabs: [KajTab], active: UInt16?) {
        let tabs = j["tabs"].array.compactMap { t in
            t["id"].int.flatMap { UInt16(exactly: $0) }.map { KajTab(id: $0, title: t["title"].string ?? "") }
        }
        return (tabs, j["active"].int.flatMap { UInt16(exactly: $0) })
    }
}

public struct HeavyQueue: Equatable, Sendable {
    public struct Item: Equatable, Sendable {
        public var id: String
        public var who: String
        public var title: String
        public var command: String
        public var sinceMs: Double

        init(_ j: JSON) {
            id = j["id"].text
            who = j["who"].text
            title = j["title"].string ?? ""
            command = j["cmd"].string ?? ""
            sinceMs = Time.ms(j["since-ms"])
        }
    }

    public var place: String
    public var label: String
    public var running: [Item]
    public var waiting: [Item]

    public init(_ j: JSON) {
        place = j["place"].name ?? ""
        label = j["label"].string ?? place
        running = j["running"].array.map(Item.init)
        waiting = j["waiting"].array.map(Item.init)
    }
}

public struct SystemState: Equatable, Sendable {
    public var queues: [HeavyQueue] = []
    public var nowMs = 0.0
    public var freeMemoryMB: Double?
    public var builderLoad: [Double] = []
    public var builderDisk = ""
    public var cacheHit: Double?
    public var bootID = ""
    public var bootedMs = 0.0
    public var canReboot = false

    public init() {}

    public mutating func take(heavy j: JSON) {
        queues = j["places"].array.map(HeavyQueue.init)
        nowMs = Time.ms(j["now"])
        freeMemoryMB = j["mem-available-mb"].double
        builderDisk = j["builder"]["disk"].text
        cacheHit = j["builder"]["cache-hit"].double
        let history = j["builder"]["load-history"].array.compactMap(\.double)
        if !history.isEmpty {
            builderLoad = history
        } else if let now = j["builder"]["load"].double ?? j["builder"]["load"].array.first?.double {
            // The laptop sends one reading at a time, so the line grows while the tab is open.
            builderLoad = (builderLoad + [now]).suffix(60)
        }
    }

    public mutating func take(machine j: JSON) {
        bootID = j["boot-id"].string ?? ""
        bootedMs = (j["booted-at"].double ?? 0) * 1000
        canReboot = j["can-reboot"].bool
    }

    public static func uptime(_ ms: Double) -> String {
        let minutes = Int(max(0, min(ms, 1e15)) / 60_000)
        let d = minutes / 1440, h = minutes / 60 % 24
        return d > 0 ? "\(d)d \(h)h" : h > 0 ? "\(h)h \(minutes % 60)m" : "\(minutes)m"
    }
}

public struct DocInfo: Equatable, Sendable {
    public var path: String
    public var title: String
    public var description: String
    public var thread: String
    public var modifiedMs: Double

    public init(_ j: JSON) {
        path = j["path"].text
        title = j["title"].string ?? path
        description = j["description"].string ?? ""
        thread = j["thread"].text
        modifiedMs = Time.ms(j["modified"])
    }

    public func matches(_ query: String) -> Bool {
        query.lowercased().split(separator: " ").allSatisfy { word in
            [title, description, path, thread].contains { $0.lowercased().contains(word) }
        }
    }
}

/// BIOGATE_CHALLENGE and the exact bytes a Face ID approval signs.
public struct BiogateChallenge: Equatable, Sendable {
    public var id: String
    public var command: String
    public var host: String
    public var nonce: String
    public var expiresMs: Double

    public init?(_ j: JSON) {
        guard let id = j["id"].string, let nonce = j["nonce"].string, !id.isEmpty, !nonce.isEmpty else { return nil }
        self.id = id
        self.nonce = nonce
        command = j["cmd"].string ?? j["command"].text
        host = j["host"].text
        expiresMs = Time.ms(j["expires"])
    }

    /// Names the command as shown, so a signature cannot approve another one. Each field carries
    /// its length, so no two challenges give the same bytes.
    public func signedBytes(approve: Bool) -> [UInt8] {
        var w = ByteWriter()
        for field in ["agents-biogate-v1", approve ? "approve" : "deny", id, nonce, host, command] {
            w.write(UInt32(field.utf8.count))
            w.write(contentsOf: field.utf8)
        }
        return w.bytes
    }
}
