/// The key grid's modifiers and the bytes its keys send.
public struct KeyPad: Equatable, Sendable {
    public enum Mod: Int, CaseIterable, Sendable { case ctrl, alt, shift }

    public enum Hold: Equatable, Sendable {
        case off
        /// For the next key only.
        case once
        case lock
    }

    public enum Key: Equatable, Sendable, CaseIterable {
        case escape, tab, enter, backspace, delete, left, up, down, right, home, end, pageUp, pageDown
    }

    private var holds: [Hold] = [.off, .off, .off]

    public init() {}

    public subscript(_ mod: Mod) -> Hold { holds[mod.rawValue] }

    public mutating func tap(_ mod: Mod) {
        holds[mod.rawValue] =
            switch holds[mod.rawValue] {
            case .off: .once
            case .once: .lock
            case .lock: .off
            }
    }

    /// The modifiers for one key; those armed for one key are used up.
    private mutating func take() -> (ctrl: Bool, alt: Bool, shift: Bool) {
        let on = holds.map { $0 != .off }
        holds = holds.map { $0 == .once ? .off : $0 }
        return (on[0], on[1], on[2])
    }

    public mutating func bytes(_ key: Key) -> [UInt8] {
        let m = take()
        let code = 1 + (m.shift ? 1 : 0) + (m.alt ? 2 : 0) + (m.ctrl ? 4 : 0)
        func letter(_ c: String) -> [UInt8] { Array((code == 1 ? "\u{1B}[\(c)" : "\u{1B}[1;\(code)\(c)").utf8) }
        func number(_ n: Int) -> [UInt8] { Array((code == 1 ? "\u{1B}[\(n)~" : "\u{1B}[\(n);\(code)~").utf8) }
        func plain(_ b: [UInt8]) -> [UInt8] { m.alt ? [0x1B] + b : b }
        switch key {
        case .escape: return plain([0x1B])
        case .tab: return plain(m.shift ? Array("\u{1B}[Z".utf8) : [9])
        case .enter: return plain([13])
        case .backspace: return plain([m.ctrl ? 8 : 0x7F])
        case .up: return letter("A")
        case .down: return letter("B")
        case .right: return letter("C")
        case .left: return letter("D")
        case .home: return letter("H")
        case .end: return letter("F")
        case .delete: return number(3)
        case .pageUp: return number(5)
        case .pageDown: return number(6)
        }
    }

    /// Typed text. Modifiers bear on its first character, as they do on a keyboard.
    public mutating func bytes(_ text: String) -> [UInt8] {
        guard let first = text.first else { return [] }
        let m = take()
        if text == "\n" { return m.alt ? [0x1B, 13] : [13] }
        var head = Array((m.shift ? first.uppercased() : String(first)).utf8)
        if m.ctrl, head.count == 1 {
            switch head[0] {
            case 0x20: head = [0]
            case 0x3F: head = [0x7F]
            case 0x40...0x5F, 0x61...0x7A: head = [head[0] & 0x1F]
            default: break
            }
        }
        return (m.alt ? [0x1B] : []) + head + Array(text.dropFirst().utf8)
    }
}
