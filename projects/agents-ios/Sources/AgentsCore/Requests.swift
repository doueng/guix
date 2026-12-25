/// Every JSON body the phone sends, in one place because the wire contract freezes the opcodes and
/// leaves the bodies to the two ends. They carry the names varv's web routes already take.
public struct AmpRequest: Equatable, Sendable {
    public var message: AmpMessage
    public var body: JSON

    init(_ message: AmpMessage, _ body: JSON = [:]) {
        self.message = message
        self.body = body
    }

    // MARK: inbox

    public static func inbox(since rev: UInt64) -> AmpRequest { AmpRequest(.inboxSub, ["rev": .number(Double(rev))]) }
    public static func thread(_ id: String) -> AmpRequest { AmpRequest(.threadGet, ["id": .string(id)]) }
    public static func decide(_ d: PendingDecision) -> AmpRequest { AmpRequest(.decideCmd, d.body) }

    /// Text for the Router, or for the thread it names.
    public static func say(_ text: String, cmdID: String) -> AmpRequest {
        AmpRequest(.routerSay, ["cmd_id": .string(cmdID), "text": .string(text)])
    }

    public enum ThreadVerb: String, Sendable { case read, archive }

    /// Marks or archives a whole thread: a decision without a card.
    public static func mark(_ id: String, _ verb: ThreadVerb, cmdID: String) -> AmpRequest {
        AmpRequest(.decideCmd, ["cmd_id": .string(cmdID), "thread": .string(id), "action": .string(verb.rawValue)])
    }

    public enum VentVerb: String, Sendable { case close, followup }

    public static func vent(_ id: String, _ verb: VentVerb, cmdID: String) -> AmpRequest {
        AmpRequest(.ventCmd, ["cmd_id": .string(cmdID), "id": .string(id), "verb": .string(verb.rawValue)])
    }

    public enum FollowupVerb: String, Sendable { case accept, `defer`, dismiss }

    public static func followup(_ id: String, _ verb: FollowupVerb, cmdID: String) -> AmpRequest {
        AmpRequest(.followupCmd, ["cmd_id": .string(cmdID), "id": .string(id), "verb": .string(verb.rawValue)])
    }

    // MARK: sessions

    public static let sessions = AmpRequest(.sessionsList)
    public static func transcript(_ id: String, from index: Int) -> AmpRequest {
        AmpRequest(.transcriptGet, ["id": .string(id), "from": .number(Double(index))])
    }

    /// `images` are the sizes of the pictures already queued on the media stream, in order.
    public static func send(_ text: String, to id: String, images: [Int], cmdID: String) -> AmpRequest {
        AmpRequest(
            .sessionSend,
            [
                "cmd_id": .string(cmdID), "id": .string(id), "text": .string(text),
                "images": .array(images.map { ["bytes": .number(Double($0)), "type": "image/jpeg"] }),
            ])
    }

    // MARK: kaj

    public enum KajOp: String, Sendable { case newTab = "new-tab", closeTab = "close-tab", selectTab = "select-tab" }

    public static let kajStatus = AmpRequest(.kajStatus)
    public static func kaj(_ op: KajOp, _ tab: UInt16? = nil) -> AmpRequest {
        var o: [String: JSON] = ["op": .string(op.rawValue)]
        if let tab { o["arg"] = .number(Double(tab)) }
        return AmpRequest(.kajCtl, .object(o))
    }
    public static func history(_ pane: UInt16, lines: Int) -> AmpRequest {
        AmpRequest(.kajHistoryGet, ["pane": .number(Double(pane)), "lines": .number(Double(lines))])
    }
    public static func table(_ pane: UInt16) -> AmpRequest { AmpRequest(.kajTableData, ["pane": .number(Double(pane))]) }

    // MARK: jj

    public static let repos = AmpRequest(.jjRepos)
    public static func log(_ repo: String, revset: String, from: Int, limit: Int) -> AmpRequest {
        AmpRequest(
            .jjLog,
            ["repo": .string(repo), "revset": .string(revset), "from": .number(Double(from)), "limit": .number(Double(limit))])
    }
    public static func change(_ repo: String, _ commit: String) -> AmpRequest {
        AmpRequest(.jjChange, ["repo": .string(repo), "commit": .string(commit)])
    }
    public static func diff(_ repo: String, _ commit: String, path: String) -> AmpRequest {
        AmpRequest(.jjDiffChunk, ["repo": .string(repo), "commit": .string(commit), "path": .string(path)])
    }
    public static func oplog(_ repo: String) -> AmpRequest { AmpRequest(.jjOplog, ["repo": .string(repo)]) }
    public static func plan(_ repo: String, _ action: JjAction) -> AmpRequest { AmpRequest(.jjPlan, action.body(repo)) }
    public static func run(_ repo: String, _ action: JjAction, cmdID: String) -> AmpRequest {
        var o = action.fields(repo)
        o["cmd_id"] = .string(cmdID)
        return AmpRequest(.jjRun, .object(o))
    }

    // MARK: docs and the machine

    public static let docs = AmpRequest(.docsList)
    public static func doc(_ path: String) -> AmpRequest { AmpRequest(.docGet, ["path": .string(path)]) }

    public enum HeavyVerb: String, Sendable { case stop, first, cancel }

    public static let heavy = AmpRequest(.heavySnap)
    public static func heavy(_ verb: HeavyVerb, _ id: String, place: String, cmdID: String) -> AmpRequest {
        AmpRequest(
            .heavyCmd, ["cmd_id": .string(cmdID), "verb": .string(verb.rawValue), "id": .string(id), "place": .string(place)])
    }

    public static let machine = AmpRequest(.machineGet)
    /// Names the boot it ends, so a request that arrives after the restart does not cause a second one.
    public static func reboot(bootID: String) -> AmpRequest { AmpRequest(.machineReboot, ["boot-id": .string(bootID)]) }

    public static func biogate(_ c: BiogateChallenge, approve: Bool, signature: [UInt8]) -> AmpRequest {
        let digits = Array("0123456789abcdef")
        let hex = String(signature.flatMap { [digits[Int($0 >> 4)], digits[Int($0 & 15)]] })
        return AmpRequest(.biogateResponse, ["id": .string(c.id), "approve": .bool(approve), "signature": .string(hex)])
    }
}

/// A jj command by its parts; the laptop builds the argv from them and never takes one from the phone.
public struct JjAction: Equatable, Sendable {
    public enum Op: String, Sendable, CaseIterable { case edit, new, squash, abandon, rebase, undo }

    public var op: Op
    public var rev: String?
    public var onto: String?

    public init(_ op: Op, rev: String? = nil, onto: String? = nil) {
        self.op = op
        self.rev = rev
        self.onto = onto
    }

    func fields(_ repo: String) -> [String: JSON] {
        var o: [String: JSON] = ["repo": .string(repo), "op": .string(op.rawValue)]
        if let rev { o["rev"] = .string(rev) }
        if let onto { (o["onto"], o["mode"]) = (.string(onto), "revision") }
        return o
    }

    func body(_ repo: String) -> JSON { .object(fields(repo)) }
}
