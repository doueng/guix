import CSQLite
import Foundation

public struct StoreError: Error, Equatable, Sendable {
    public var code: Int32
    public var message: String
}

/// The phone's own SQLite file. One thread at a time may use it.
public final class LocalStore {
    private var db: OpaquePointer?
    private var statements: [String: OpaquePointer] = [:]

    private enum Value {
        case int(Int64)
        case real(Double)
        case text(String)
    }

    public init(path: String) throws {
        let flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_NOMUTEX
        guard sqlite3_open_v2(path, &db, flags, nil) == SQLITE_OK else {
            defer { sqlite3_close_v2(db) }
            throw failure()
        }
        sqlite3_busy_timeout(db, 2000)
        try script("PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL;")
        try migrate()
    }

    deinit {
        for s in statements.values { sqlite3_finalize(s) }
        sqlite3_close_v2(db)
    }

    /// Append only: a phone in use has run every earlier one.
    private static let migrations = [
        """
        CREATE TABLE scrollback (pane INTEGER, line INTEGER, text TEXT NOT NULL, PRIMARY KEY (pane, line)) WITHOUT ROWID;
        CREATE TABLE app_cmd_freq (app_kind INTEGER, cmd TEXT, uses REAL NOT NULL, last_used REAL NOT NULL,
          PRIMARY KEY (app_kind, cmd)) WITHOUT ROWID;
        CREATE TABLE outbox (cmd_id TEXT PRIMARY KEY, thread TEXT NOT NULL, card TEXT NOT NULL, body TEXT NOT NULL, at REAL NOT NULL);
        CREATE TABLE config (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID;
        """
    ]

    private func migrate() throws {
        let version = try rows("PRAGMA user_version") { Int(sqlite3_column_int64($0, 0)) }.first ?? 0
        guard version < Self.migrations.count else { return }
        try transaction {
            for m in Self.migrations[version...] { try script(m) }
            try script("PRAGMA user_version=\(Self.migrations.count)")
        }
    }

    // MARK: scrollback

    /// Replaces what is kept of a pane's history, newest `limit` lines.
    public func saveScrollback(pane: UInt16, lines: [String], limit: Int = 5000) throws {
        try transaction {
            try run("DELETE FROM scrollback WHERE pane=?", [.int(Int64(pane))])
            for (i, line) in lines.suffix(limit).enumerated() {
                try run("INSERT INTO scrollback VALUES (?,?,?)", [.int(Int64(pane)), .int(Int64(i)), .text(line)])
            }
        }
    }

    public func scrollback(pane: UInt16) throws -> [String] {
        try rows("SELECT text FROM scrollback WHERE pane=? ORDER BY line", [.int(Int64(pane))]) { Self.text($0, 0) }
    }

    // MARK: commands

    public func saveUse(_ kind: AppKind, _ command: String, _ use: CommandFrequency.Use) throws {
        try run(
            "INSERT INTO app_cmd_freq VALUES (?,?,?,?) ON CONFLICT DO UPDATE SET uses=excluded.uses, last_used=excluded.last_used",
            [.int(Int64(kind.rawValue)), .text(command), .real(use.score), .real(use.last)])
    }

    public func commandFrequency() throws -> CommandFrequency {
        var all = CommandFrequency()
        _ = try rows("SELECT app_kind, cmd, uses, last_used FROM app_cmd_freq") { s in
            guard let kind = AppKind(rawValue: UInt8(clamping: sqlite3_column_int64(s, 0))) else { return }
            all.load(kind, Self.text(s, 1), .init(score: sqlite3_column_double(s, 2), last: sqlite3_column_double(s, 3)))
        }
        return all
    }

    // MARK: decisions not yet acknowledged

    public func saveOutbox(_ sent: [PendingDecision]) throws {
        try transaction {
            try run("DELETE FROM outbox")
            for d in sent {
                try run(
                    "INSERT INTO outbox VALUES (?,?,?,?,?)",
                    [.text(d.cmdID), .text(d.thread), .text(d.card), .text(String(decoding: d.body.bytes, as: UTF8.self)), .real(d.sendAt)])
            }
        }
    }

    public func outbox() throws -> [PendingDecision] {
        try rows("SELECT cmd_id, thread, card, body, at FROM outbox ORDER BY at, rowid") { s -> PendingDecision? in
            guard let body = JSON(Array(Self.text(s, 3).utf8)),
                let action = body["action"].string.flatMap(DecisionCard.Action.init(rawValue:))
            else { return nil }
            let choice = DecisionChoice(
                action: action, label: "", option: body["option"].int, text: body["text"].string, until: body["until"].string)
            let id = Self.text(s, 0)
            return PendingDecision(
                cmdID: id, thread: Self.text(s, 1), card: Self.text(s, 2), version: body["version"].int ?? 1, choice: choice,
                sendAt: sqlite3_column_double(s, 4), group: id)
        }.compactMap { $0 }
    }

    // MARK: configuration

    public subscript(config key: String) -> String? {
        get { (try? rows("SELECT value FROM config WHERE key=?", [.text(key)]) { Self.text($0, 0) })?.first }
        set {
            if let newValue {
                try? run("INSERT INTO config VALUES (?,?) ON CONFLICT DO UPDATE SET value=excluded.value", [.text(key), .text(newValue)])
            } else {
                try? run("DELETE FROM config WHERE key=?", [.text(key)])
            }
        }
    }

    // MARK: SQLite

    private func failure() -> StoreError {
        StoreError(code: sqlite3_extended_errcode(db), message: String(cString: sqlite3_errmsg(db)))
    }

    private func script(_ sql: String) throws {
        guard sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK else { throw failure() }
    }

    private func transaction(_ body: () throws -> Void) throws {
        try script("BEGIN IMMEDIATE")
        do {
            try body()
            try script("COMMIT")
        } catch {
            sqlite3_exec(db, "ROLLBACK", nil, nil, nil)
            throw error
        }
    }

    private func run(_ sql: String, _ values: [Value] = []) throws { _ = try rows(sql, values) { _ in } }

    private func rows<T>(_ sql: String, _ values: [Value] = [], _ read: (OpaquePointer) -> T) throws -> [T] {
        if statements[sql] == nil {
            var fresh: OpaquePointer?
            guard sqlite3_prepare_v2(db, sql, -1, &fresh, nil) == SQLITE_OK else { throw failure() }
            statements[sql] = fresh
        }
        let s = statements[sql]!
        defer {
            sqlite3_reset(s)
            sqlite3_clear_bindings(s)
        }
        for (i, v) in values.enumerated() {
            let at = Int32(i + 1)
            let code =
                switch v {
                case .int(let n): sqlite3_bind_int64(s, at, n)
                case .real(let n): sqlite3_bind_double(s, at, n)
                case .text(let t): agents_sqlite_bind_text(s, at, t, Int32(t.utf8.count))
                }
            guard code == SQLITE_OK else { throw failure() }
        }
        var out: [T] = []
        while true {
            switch sqlite3_step(s) {
            case SQLITE_ROW: out.append(read(s))
            case SQLITE_DONE: return out
            default: throw failure()
            }
        }
    }

    private static func text(_ s: OpaquePointer, _ column: Int32) -> String {
        guard let p = sqlite3_column_text(s, column) else { return "" }
        return String(decoding: UnsafeBufferPointer(start: p, count: Int(sqlite3_column_bytes(s, column))), as: UTF8.self)
    }
}
