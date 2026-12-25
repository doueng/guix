import XCTest

@testable import AgentsCore

final class KeyPadTests: XCTestCase {
    private enum Press: Equatable { case mod(KeyPad.Mod), key(KeyPad.Key), text(String) }

    /// What a terminal reads back from the bytes: xterm's modifier number and the key.
    private static func read(_ b: [UInt8]) -> (key: KeyPad.Key, mods: Int)? {
        let s = String(decoding: b, as: UTF8.self)
        let letters: [Character: KeyPad.Key] = ["A": .up, "B": .down, "C": .right, "D": .left, "H": .home, "F": .end]
        let numbers = [3: KeyPad.Key.delete, 5: .pageUp, 6: .pageDown]
        guard s.hasPrefix("\u{1B}["), let last = s.last else { return nil }
        let parts = s.dropFirst(2).dropLast().split(separator: ";").compactMap { Int($0) }
        if last == "~", let n = parts.first, let key = numbers[n] { return (key, parts.count > 1 ? parts[1] - 1 : 0) }
        guard let key = letters[last] else { return nil }
        return (key, parts.count > 1 ? parts[1] - 1 : 0)
    }

    /// A modifier armed once bears on exactly the next key, a locked one until it is let go, and the
    /// terminal reads the keys that were pressed.
    func testModifiersReachTheTerminal() {
        property("keypad", trials: 600, reaches: ["plain", "once", "locked twice", "two modifiers", "control byte"]) { rng -> [Press] in
            (0..<rng.int(1...25)).map { _ in
                switch rng.int(0...3) {
                case 0...1: .mod(rng.pick(KeyPad.Mod.allCases))
                case 2: .key(rng.pick(KeyPad.Key.allCases))
                default: .text(rng.pick(["a", "C", "é", "/plan", "\n", " ", "["]))
                }
            }
        } check: { presses, _, reach in
            var pad = KeyPad(), taps = [0, 0, 0], lockedKeys = 0
            for p in presses {
                let mods = (taps[2] > 0 ? 1 : 0) + (taps[1] > 0 ? 2 : 0) + (taps[0] > 0 ? 4 : 0)
                let usedUp = {
                    lockedKeys = taps.contains(2) ? lockedKeys + 1 : 0
                    reach("plain", if: mods == 0)
                    reach("once", if: taps.contains(1))
                    reach("locked twice", if: lockedKeys > 1)
                    reach("two modifiers", if: mods.nonzeroBitCount > 1)
                    taps = taps.map { $0 == 1 ? 0 : $0 }
                }
                switch p {
                case .mod(let m):
                    pad.tap(m)
                    taps[m.rawValue] = (taps[m.rawValue] + 1) % 3
                case .key(let k):
                    let bytes = pad.bytes(k)
                    if let back = Self.read(bytes), bytes != Array("\u{1B}[Z".utf8) {
                        try require(back.key == k && back.mods == mods, "\(k) with \(mods) reads as \(back)")
                    } else {
                        try require([.escape, .tab, .enter, .backspace].contains(k), "\(k) sent \(bytes)")
                        try require(bytes.starts(with: [0x1B]) || mods & 2 == 0, "Alt was lost from \(k)")
                    }
                    usedUp()
                case .text(let t):
                    var bytes = pad.bytes(t)
                    if mods & 2 != 0 { try require(bytes.removeFirst() == 0x1B, "Alt was lost") }
                    if mods & 4 != 0, t != "\n", t.utf8.first! & 0x40 != 0, t.utf8.first! < 0x80 {
                        reach("control byte")
                        try require(bytes[0] == t.utf8.first! & 0x1F, "Ctrl+\(t) sent \(bytes)")
                    } else if mods == 0 {
                        try require(bytes == (t == "\n" ? [13] : Array(t.utf8)), "\(t) sent \(bytes)")
                    }
                    usedUp()
                }
            }
        }
    }
}
