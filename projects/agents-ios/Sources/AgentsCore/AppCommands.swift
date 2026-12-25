import Foundation

public struct AppCommand: Hashable, Sendable {
    public enum Act: Hashable, Sendable {
        /// Goes to the pane at once, Enter included.
        case send(String)
        /// Lands in the command bar for its argument.
        case fill(String)
        /// Something the phone does itself.
        case local(Local)
    }

    public enum Local: String, Sendable { case scrollUp, copyErrors, newTab }

    public var label: String
    public var act: Act

    public init(_ label: String, _ act: Act) {
        self.label = label
        self.act = act
    }

    /// What the chip reads as: a filling command shows that it waits for more.
    public var title: String {
        if case .fill = act { return label + "…" }
        return label
    }
}

public enum AppCommands {
    /// The slots at the front that never move, so a thumb can learn them.
    public static let pinned = 4
    public static let learnedSlots = 3

    private static let enter = "\r"
    private static let escape = "\u{1B}"
    private static func control(_ c: Character) -> String { String(UnicodeScalar(c.asciiValue! & 0x1F)) }

    private static func send(_ text: String) -> AppCommand { AppCommand(text, .send(text + enter)) }
    private static func fill(_ text: String) -> AppCommand { AppCommand(text, .fill(text + " ")) }
    /// Keys as pressed, with no Enter after them.
    private static func keys(_ label: String, _ bytes: String? = nil) -> AppCommand {
        AppCommand(label, .send(bytes ?? label))
    }
    /// A leader sequence written with its spaces, as the program's own help shows it.
    private static func leader(_ label: String) -> AppCommand {
        keys(label, label.split(separator: " ").map { $0 == "SPC" ? " " : String($0) }.joined())
    }

    public static func primary(_ kind: AppKind) -> [AppCommand] {
        switch kind {
        case .agy:
            [
                fill("/plan"), fill("/grill-me"), fill("/goal"), send("/compact"), fill("/boost"), fill("/swarm"),
                send("/artifact"), fill("/learn"),
            ]
        case .claude:
            [
                send("/compact"), send("/clear"), send("/diff"), send("/rewind"), fill("/plan"), send("/model"),
                send("/cost"), send("/review"),
            ]
        case .pi:
            [
                send("/ultrareview"), send("/compact"), fill("/skill:obs"), fill("/skill:kaj"), send("/skill:jj-tidy"),
                send("/skill:retro"),
            ]
        case .skal, .shell, .unknown:
            [
                send("make check"), send("make status"), send("make doctor"), send("make reload"), send("jj st"),
                fill("obs"), fill("brain search"),
            ]
        case .tern:
            [
                leader("SPC SPC"), leader("SPC /"), leader("SPC ,"), leader("SPC g g"), leader("SPC e"), send(":w"), send(":q"),
                keys("Esc", escape),
            ]
        case .jjui: "dsrbneup".map { keys(String($0)) }
        case .varv: ["status", "threads", "queue", "usage", "pause", "resume"].map(send)
        case .nvim:
            [
                keys("Esc", escape), send(":w"), send(":q"), send(":wq"), AppCommand("/", .fill("/")), keys("gg"), keys("G"),
                keys("u"),
            ]
        case .build:
            [
                keys("Ctrl+C", control("c")), AppCommand("Scroll ↑", .local(.scrollUp)), AppCommand("Copy err", .local(.copyErrors)),
                AppCommand("New tab", .local(.newTab)),
            ]
        }
    }

    public static func secondary(_ kind: AppKind) -> [AppCommand] {
        switch kind {
        case .agy:
            [
                fill("/schedule"), fill("/browser"), fill("/teamwork"), keys("Esc", escape), keys("Ctrl+C", control("c")),
                send("yes"), send("proceed"),
            ]
        case .claude: [send("/resume"), send("/context"), send("/mcp"), send("/doctor"), keys("Shift+Tab", "\u{1B}[Z")]
        case .pi: [fill("/skill:explain"), fill("/skill:agentic-pbt"), fill("/skill:test-eval"), fill("/skill:librarian")]
        case .skal, .shell, .unknown:
            [send("make ci"), send("make ci-status"), send("make home"), send("utkik"), send("ps | top 5 :mem")]
        case .tern: [keys("u"), keys("Ctrl+R", control("r")), keys("s"), leader("SPC h k")]
        case .jjui: "cDa/".map { keys(String($0)) }
        case .varv: [send(":help"), keys("Ctrl+D", control("d"))]
        case .nvim: [keys("Ctrl+R", control("r")), keys("zz"), send(":noh")]
        case .build: []
        }
    }

    public static func badge(_ kind: AppKind) -> String { kind == .unknown ? "term" : "\(kind)" }

    /// The dock's row: the pinned commands, then what the person really uses here, then the rest.
    public static func dock(_ kind: AppKind, used: CommandFrequency, now: Double) -> [AppCommand] {
        let base = primary(kind)
        let fixed = Array(base.prefix(pinned))
        let known = Dictionary((base + secondary(kind)).map { ($0.label, $0) }) { a, _ in a }
        let learned = used.top(kind, limit: learnedSlots + pinned, now: now)
            .filter { name in !fixed.contains { $0.label == name } }
            .prefix(learnedSlots)
            .map { known[$0] ?? send($0) }
        let rest = base.dropFirst(pinned).filter { c in !learned.contains { $0.label == c.label } }
        return fixed + learned + rest
    }

    /// The name a typed line is learned under, or nil when it must not be stored. An agent's slash
    /// command is learned without its argument; a line that may hold a secret is not learned at all.
    public static func learnable(_ line: String, in kind: AppKind) -> String? {
        let line = line.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !line.isEmpty, line.count <= 60, !line.contains(where: \.isNewline) else { return nil }
        switch kind {
        case .agy, .claude, .pi:
            guard line.hasPrefix("/"), line.count > 1 else { return nil }
            return line.split(separator: " ").first.map(String.init)
        case .skal, .shell, .varv:
            let lower = line.lowercased()
            let secret = ["password", "passwd", "token", "secret", "api_key", "apikey", "bearer"].contains { lower.contains($0) }
            return secret || line.contains("=") ? nil : line
        default: return nil
        }
    }
}

/// How often each command is used in each app, halving about every ten days, so a habit shows and
/// an old one fades.
public struct CommandFrequency: Equatable, Sendable {
    public static let tau = 14.0 * 86_400

    public struct Use: Equatable, Sendable {
        public var score: Double
        public var last: Double
        public init(score: Double, last: Double) {
            self.score = score
            self.last = last
        }

        public func value(at now: Double) -> Double { score * exp(-max(0, now - last) / tau) }
    }

    public private(set) var uses: [AppKind: [String: Use]] = [:]

    public init() {}

    public mutating func load(_ kind: AppKind, _ command: String, _ use: Use) { uses[kind, default: [:]][command] = use }

    /// Counts one use and gives the row to store.
    @discardableResult
    public mutating func record(_ kind: AppKind, _ command: String, now: Double) -> Use {
        let old = uses[kind]?[command]
        // A clock set back must not make an old score grow.
        let use = Use(score: (old?.value(at: now) ?? 0) + 1, last: max(now, old?.last ?? now))
        uses[kind, default: [:]][command] = use
        return use
    }

    public func top(_ kind: AppKind, limit: Int, now: Double) -> [String] {
        (uses[kind] ?? [:]).map { ($0.key, $0.value.value(at: now)) }
            .sorted { ($1.1, $0.0) < ($0.1, $1.0) }
            .prefix(limit).map(\.0)
    }
}
