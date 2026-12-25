/// One cell of a jj log's graph as strokes from its center, so the rail is drawn as lines that meet
/// instead of box characters that do not.
public struct GraphCell: Equatable, Sendable {
    public enum Node: Equatable, Sendable { case workingCopy, immutable, conflict, hidden, plain }

    public struct Edges: OptionSet, Hashable, Sendable {
        public let rawValue: UInt8
        public init(rawValue: UInt8) { self.rawValue = rawValue }
        public static let up = Edges(rawValue: 1)
        public static let down = Edges(rawValue: 2)
        public static let left = Edges(rawValue: 4)
        public static let right = Edges(rawValue: 8)
    }

    public var column: Int
    public var edges: Edges
    public var node: Node?
    /// A gap in history that jj leaves out.
    public var elided = false

    /// The cells of a graph string, as jj's curved style draws it. Two characters make one column;
    /// the second only carries sideways strokes.
    public static func parse(_ graph: String) -> [GraphCell] {
        let chars = Array(graph)
        var cells: [GraphCell] = []
        for i in stride(from: 0, to: chars.count, by: 2) {
            guard var cell = cell(chars[i], column: i / 2) else { continue }
            if cell.node != nil {
                cell.edges = [.up, .down]
                if i > 0, reachesRight(chars[i - 1]) { cell.edges.insert(.left) }
                if i + 1 < chars.count, chars[i + 1] == "─" { cell.edges.insert(.right) }
            }
            cells.append(cell)
        }
        return cells
    }

    private static func reachesRight(_ c: Character) -> Bool { c == "─" }

    private static func cell(_ c: Character, column: Int) -> GraphCell? {
        let edges: Edges
        switch c {
        case "│", "╷", "╵", "|": edges = [.up, .down]
        case "─": edges = [.left, .right]
        case "├": edges = [.up, .down, .right]
        case "┤": edges = [.up, .down, .left]
        case "┬": edges = [.down, .left, .right]
        case "┴": edges = [.up, .left, .right]
        case "┼": edges = [.up, .down, .left, .right]
        case "╭", "┌": edges = [.down, .right]
        case "╮", "┐": edges = [.down, .left]
        case "╰", "└": edges = [.up, .right]
        case "╯", "┘": edges = [.up, .left]
        case "~": return GraphCell(column: column, edges: [.up], node: nil, elided: true)
        case "@": return GraphCell(column: column, edges: [], node: .workingCopy)
        case "◆": return GraphCell(column: column, edges: [], node: .immutable)
        case "×": return GraphCell(column: column, edges: [], node: .conflict)
        case "○", "◌": return GraphCell(column: column, edges: [], node: c == "◌" ? .hidden : .plain)
        default: return nil
        }
        return GraphCell(column: column, edges: edges, node: nil)
    }

    public init(column: Int, edges: Edges, node: Node?, elided: Bool = false) {
        self.column = column
        self.edges = edges
        self.node = node
        self.elided = elided
    }
}

public struct JjRow: Equatable, Sendable {
    public var graph: [GraphCell]
    public var below: [GraphCell]
    public var commit: String
    public var short: String
    public var rest: String
    public var title: String
    public var time: Double
    public var bookmarks: [String]
    public var threads: [String]
    public var immutable: Bool
    public var conflict: Bool
    public var empty: Bool
    public var current: Bool

    /// A row without a commit only carries the rail on.
    public var isNode: Bool { !commit.isEmpty }

    public init(_ j: JSON) {
        graph = GraphCell.parse(j["graph"].string ?? "")
        below = GraphCell.parse(j["graph2"].string ?? "")
        commit = j["commit"].text
        short = j["short"].text
        rest = j["rest"].text
        title = j["title"].string ?? ""
        time = Time.ms(j["time"])
        bookmarks = j["bookmarks"].array.map { $0.string ?? $0["name"].text }
        threads = j["threads"].array.map(\.text)
        immutable = j["immutable"].bool
        conflict = j["conflict"].bool
        empty = j["empty"].bool
        current = j["current"].bool
    }
}

public struct JjPlan: Equatable, Sendable {
    public var argv: [String]
    public var refused: String?
    public var warnings: [String]

    public init(_ j: JSON) {
        argv = j["argv"].array.map(\.text)
        refused = j["refused"].string
        warnings = j["warnings"].array.map(\.text)
    }

    /// The command as a shell takes it, which is what the person approves.
    public var commandLine: String { argv.map(Self.quoted).joined(separator: " ") }

    static func quoted(_ s: String) -> String {
        let plain = !s.isEmpty && s.utf8.allSatisfy { c in
            c >= 97 && c <= 122 || c >= 64 && c <= 90 || c >= 48 && c <= 57 || "-_=./:,+%".utf8.contains(c)
        }
        return plain ? s : "'" + s.split(separator: "'", omittingEmptySubsequences: false).joined(separator: "'\\''") + "'"
    }
}

/// A git diff as rows with their line numbers.
public struct DiffLine: Equatable, Sendable {
    public enum Kind: Equatable, Sendable { case hunk, context, added, deleted }

    public var kind: Kind
    public var number: Int
    public var text: String

    public static func parse(_ diff: String) -> [DiffLine] {
        var out: [DiffLine] = [], old = 0, new = 0, inHunk = false
        for line in diff.split(separator: "\n", omittingEmptySubsequences: false) {
            if line.hasPrefix("@@") {
                let numbers = line.split(separator: " ").dropFirst().prefix(2).map { part in
                    Int(part.dropFirst().split(separator: ",").first ?? "") ?? 0
                }
                guard numbers.count == 2 else { continue }
                (old, new) = (numbers[0], numbers[1])
                inHunk = true
                out.append(DiffLine(kind: .hunk, number: new, text: String(line)))
            } else if line.hasPrefix("diff --git") {
                inHunk = false
            } else if inHunk, let mark = line.first {
                let text = String(line.dropFirst())
                switch mark {
                case "+":
                    out.append(DiffLine(kind: .added, number: new, text: text))
                    new += 1
                case "-":
                    out.append(DiffLine(kind: .deleted, number: old, text: text))
                    old += 1
                case " ":
                    out.append(DiffLine(kind: .context, number: new, text: text))
                    old += 1
                    new += 1
                default: break
                }
            }
        }
        return out
    }
}
