import Foundation

/// An opaque sRGB color, 0xRRGGBB.
public struct RGB: Hashable, Sendable {
    public var hex: UInt32
    public init(_ hex: UInt32) { self.hex = hex & 0xFFFFFF }

    /// Kaj's cell colors are 0xAABBGGRR.
    public init(kaj c: UInt32) { self.init((c & 0xFF) << 16 | c & 0xFF00 | c >> 16 & 0xFF) }

    public init(red: Double, green: Double, blue: Double) {
        func byte(_ v: Double) -> UInt32 { UInt32((min(1, max(0, v)) * 255).rounded()) }
        self.init(byte(red) << 16 | byte(green) << 8 | byte(blue))
    }

    public var red: Double { Double(hex >> 16 & 0xFF) / 255 }
    public var green: Double { Double(hex >> 8 & 0xFF) / 255 }
    public var blue: Double { Double(hex & 0xFF) / 255 }

    /// WCAG relative luminance.
    public var luminance: Double {
        0.2126 * Self.linear(red) + 0.7152 * Self.linear(green) + 0.0722 * Self.linear(blue)
    }

    public func contrast(on other: RGB) -> Double {
        let a = luminance, b = other.luminance
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    static func linear(_ v: Double) -> Double { v <= 0.04045 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4) }
    static func encoded(_ v: Double) -> Double { v <= 0.0031308 ? v * 12.92 : 1.055 * pow(v, 1 / 2.4) - 0.055 }
}

/// The FT paper tokens, the same values as `projects/varv/src/varv/web/phone.css`.
public enum Paper {
    public static let paper = RGB(0xFFF1E5)
    public static let wheat = RGB(0xF2DFCE)
    public static let ivory = RGB(0xFFFAF5)
    public static let card = RGB(0xFFFFFF)
    public static let ink = RGB(0x33302E)
    public static let black = RGB(0x000000)
    public static let muted = RGB(0x66605C)
    public static let rule = RGB(0xCCC1B7)
    public static let claret = RGB(0x990F3D)
    public static let teal = RGB(0x0D7680)
    public static let tealDark = RGB(0x0A5E66)
    public static let added = RGB(0x2E6B34)
    public static let addedBackground = RGB(0xE6F4E2)
    public static let deleted = RGB(0xB00020)
    public static let deletedBackground = RGB(0xFBE4E4)
    public static let glass = RGB(0xFFF8F1)
    public static let glassAlpha = 0.72
    public static let rimAlpha = 0.88

    /// The brightest an ink may be on paper: it leaves at least 4.5:1 on wheat, the darkest surface.
    public static let maxInkLuminance = 0.14

    /// A dark-theme program's text color as ink. `TermShaders.metal` holds the same steps.
    public static func ink(_ c: RGB) -> RGB {
        let r = RGB.linear(c.red), g = RGB.linear(c.green), b = RGB.linear(c.blue)
        let y = 0.2126 * r + 0.7152 * g + 0.0722 * b
        let chroma = max(c.red, c.green, c.blue) - min(c.red, c.green, c.blue)
        if chroma < 0.12 {
            // Dark themes write dim text darker, paper writes it lighter.
            return y > 0.35 ? ink : muted
        }
        guard y > maxInkLuminance else { return c }
        // A little under the limit, so rounding to bytes cannot cross it.
        let k = maxInkLuminance * 0.985 / y
        return RGB(red: RGB.encoded(r * k), green: RGB.encoded(g * k), blue: RGB.encoded(b * k))
    }

    /// A dark-theme background as paper: dark greys vanish, colors stay as a pale tint.
    public static func surface(_ c: RGB) -> RGB {
        let top = max(c.red, c.green, c.blue), chroma = top - min(c.red, c.green, c.blue)
        if chroma < 0.12 { return top > 0.12 && top < 0.9 ? wheat : ivory }
        func tint(_ v: Double, _ paper: Double) -> Double { paper - 0.16 * (1 - v / top) }
        return RGB(red: tint(c.red, ivory.red), green: tint(c.green, ivory.green), blue: tint(c.blue, ivory.blue))
    }
}

// MARK: - Syntax

public enum CodeLanguage: Sendable, CaseIterable {
    case clojure, zig, swift, shell, diff, plain

    public init(path: String) {
        switch path.split(separator: ".").last.map({ $0.lowercased() }) {
        case "clj", "cljs", "cljc", "bb", "edn", "malm", "scm": self = .clojure
        case "zig", "zon": self = .zig
        case "swift", "metal": self = .swift
        case "sh", "bash": self = .shell
        case "diff", "patch": self = .diff
        default: self = .plain
        }
    }
}

public enum CodeToken: UInt8, Sendable, CaseIterable {
    case text, keyword, string, comment, number, call, added, deleted, hunk

    public var color: RGB {
        switch self {
        case .text: Paper.ink
        case .keyword, .hunk: Paper.teal
        case .string, .added: Paper.added
        case .comment: Paper.muted
        case .number: Paper.tealDark
        case .call: Paper.claret
        case .deleted: Paper.deleted
        }
    }
}

/// Colors one line at a time in a single pass over its bytes. The runs cover every byte in
/// order, so a caller may cut the text by them without looking anything up.
public enum Syntax {
    private static let keywords: [CodeLanguage: Set<String>] = [
        .clojure: [
            "def", "defn", "defn-", "defmacro", "defmulti", "defmethod", "let", "if", "if-let", "when", "when-let",
            "cond", "case", "fn", "loop", "recur", "for", "doseq", "do", "ns", "try", "catch", "throw", "and", "or", "not",
        ],
        .zig: [
            "const", "var", "fn", "pub", "if", "else", "while", "for", "return", "struct", "enum", "union", "switch",
            "try", "catch", "orelse", "defer", "errdefer", "break", "continue", "comptime", "extern", "null", "true", "false",
        ],
        .swift: [
            "let", "var", "func", "if", "else", "while", "for", "in", "return", "struct", "enum", "class", "switch", "case",
            "guard", "try", "catch", "throw", "throws", "import", "public", "private", "static", "self", "nil", "true", "false",
        ],
        .shell: [
            "if", "then", "else", "elif", "fi", "for", "while", "do", "done", "case", "esac", "in", "function", "export",
            "local", "return", "set", "exit",
        ],
    ]

    public static func scan(_ line: Substring.UTF8View, as language: CodeLanguage, emit: (Range<Substring.Index>, CodeToken) -> Void) {
        let end = line.endIndex
        var at = line.startIndex
        guard at < end else { return }
        switch language {
        case .plain: return emit(at..<end, .text)
        case .diff:
            let first = line[at]
            let whole: CodeToken =
                first == UInt8(ascii: "+") ? .added : first == UInt8(ascii: "-") ? .deleted : first == UInt8(ascii: "@") ? .hunk : .text
            return emit(at..<end, whole)
        default: break
        }
        let words = keywords[language] ?? []
        let lisp = language == .clojure
        var before: UInt8 = 0
        while at < end {
            let start = at, c = line[at]
            let following = line.index(after: at)
            let peek = following < end ? line[following] : 0
            if lisp ? c == UInt8(ascii: ";") : language == .shell
                ? c == UInt8(ascii: "#") && (before == 0 || before == 32)
                : c == UInt8(ascii: "/") && peek == UInt8(ascii: "/")
            {
                return emit(start..<end, .comment)
            }
            if c == UInt8(ascii: "\"") || (language == .shell && c == UInt8(ascii: "'")) {
                at = following
                while at < end, line[at] != c {
                    if line[at] == UInt8(ascii: "\\"), c == UInt8(ascii: "\"") { at = line.index(after: at) }
                    if at < end { at = line.index(after: at) }
                }
                if at < end { at = line.index(after: at) }
                emit(start..<at, .string)
            } else if isDigit(c) {
                while at < end, isWord(line[at], lisp: false) || line[at] == UInt8(ascii: ".") { at = line.index(after: at) }
                emit(start..<at, .number)
            } else if isWord(c, lisp: lisp) {
                while at < end, isWord(line[at], lisp: lisp) || isDigit(line[at]) { at = line.index(after: at) }
                let called = lisp ? before == UInt8(ascii: "(") : at < end && line[at] == UInt8(ascii: "(")
                let word = String(decoding: line[start..<at], as: UTF8.self)
                emit(start..<at, words.contains(word) ? .keyword : lisp && c == UInt8(ascii: ":") ? .number : called ? .call : .text)
            } else {
                while at < end, !isWord(line[at], lisp: lisp), !isDigit(line[at]), !starts(line[at], language) || at == start {
                    before = line[at]
                    at = line.index(after: at)
                }
                emit(start..<at, .text)
                continue
            }
            before = line[line.index(before: at)]
        }
    }

    /// Bytes that may open a string or a comment, so plain text stops before them.
    private static func starts(_ c: UInt8, _ l: CodeLanguage) -> Bool {
        c == UInt8(ascii: "\"") || (l == .clojure ? c == UInt8(ascii: ";") : l == .shell
            ? c == UInt8(ascii: "#") || c == UInt8(ascii: "'") : c == UInt8(ascii: "/"))
    }

    private static func isDigit(_ c: UInt8) -> Bool { c >= 48 && c <= 57 }

    private static func isWord(_ c: UInt8, lisp: Bool) -> Bool {
        if c >= 97 && c <= 122 || c >= 65 && c <= 90 || c == 95 || c >= 0x80 || isDigit(c) { return true }
        return lisp && [45, 33, 63, 42, 43, 60, 62, 61, 58, 47, 46, 38].contains(c)
    }
}
