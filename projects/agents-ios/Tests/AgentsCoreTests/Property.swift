import XCTest

@testable import AgentsCore

/// SplitMix64, so one printed seed replays a failure on any machine.
struct Rng: RandomNumberGenerator {
    var state: UInt64
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
    mutating func int(_ r: ClosedRange<Int>) -> Int { Int.random(in: r, using: &self) }
    mutating func chance(_ p: Double) -> Bool { Double.random(in: 0..<1, using: &self) < p }
    mutating func pick<T>(_ xs: [T]) -> T { xs[int(0...xs.count - 1)] }
    mutating func bytes(_ r: ClosedRange<Int>) -> [UInt8] { (0..<int(r)).map { _ in UInt8.random(in: 0...255, using: &self) } }
}

struct Broken: Error, CustomStringConvertible {
    var description: String
    init(_ d: String) { description = d }
}

func require(_ ok: Bool, _ what: @autoclosure () -> String) throws { if !ok { throw Broken(what()) } }

/// Which interesting cases a run met. A label no trial meets fails the property.
final class Reach {
    var met: Set<String> = []
    func callAsFunction(_ label: String, if ok: Bool = true) { if ok { met.insert(label) } }
}

/// Runs `check` on lists of generated commands and shrinks a failure by deleting commands.
/// PROP_SEED replays one seed; PROP_SCALE multiplies the trials for a soak.
func property<C>(
    _ name: String, trials: Int, reaches: [String], generate: (inout Rng) -> [C],
    check: ([C], UInt64, Reach) throws -> Void, file: StaticString = #filePath, line: UInt = #line
) {
    let env = ProcessInfo.processInfo.environment
    let only = env["PROP_SEED"].flatMap(UInt64.init)
    let count = only == nil ? trials * (env["PROP_SCALE"].flatMap(Int.init) ?? 1) : 1
    let first = only ?? UInt64.random(in: 0...(.max / 2))
    let reach = Reach()
    for i in 0..<count {
        let seed = first + UInt64(i)
        var rng = Rng(state: seed)
        var commands = generate(&rng)
        do { try check(commands, seed, reach) } catch {
            var why = "\(error)", step = max(1, commands.count / 2), tries = 0
            while tries < 2000 {
                var at = 0, cut = false
                while at < commands.count, tries < 2000 {
                    tries += 1
                    var fewer = commands
                    fewer.removeSubrange(at..<min(at + step, commands.count))
                    do {
                        try check(fewer, seed, Reach())
                        at += step
                    } catch {
                        (commands, why, cut) = (fewer, "\(error)", true)
                    }
                }
                if step == 1, !cut { break }
                step = max(1, step / 2)
            }
            XCTFail("\(name): \(why)\nPROP_SEED=\(seed)\nshrunk to \(commands)", file: file, line: line)
            return
        }
    }
    let missed = Set(reaches).subtracting(reach.met)
    if only == nil { XCTAssert(missed.isEmpty, "\(name) never reached \(missed.sorted()), seeds from \(first)", file: file, line: line) }
}
