#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import AgentsNet
import UIKit

/// The laptop and its builder: what is running, what waits, and what needs a face.
final class SystemViewController: UIViewController, DockPage {
    private let model: AppModel
    private let scroll = UIScrollView()
    private let rows = Make.stack(.vertical, 0)
    private let uptime = Make.label("", Face.mono(12.5), Ink.ink)
    private let dot = UIView().sized(width: 7, height: 7)
    private var problem: String?
    private var clock: Timer?
    private var ticks = 0

    init(model: AppModel) {
        self.model = model
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    var orb: (icon: String, label: String, act: () -> Void)? { ("text.book.closed", "Docs", { [weak self] in self?.openDocs() }) }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Ink.paper
        let masthead = Make.label("System", Face.serif(28), Ink.black)
        masthead.accessibilityTraits = .header
        dot.layer.cornerRadius = 3.5
        let head = Make.stack(.horizontal, 8, align: .center, [masthead, Make.gap(), uptime, dot])
        let rule = Make.rule(Ink.black, 1)
        view.add(head, rule, scroll)
        scroll.showsVerticalScrollIndicator = false
        scroll.add(rows)
        rows.fill(scroll, UIEdgeInsets(top: 0, left: 18, bottom: 24, right: 18))
        NSLayoutConstraint.activate([
            head.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 8),
            head.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 18),
            head.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -18),
            rule.topAnchor.constraint(equalTo: head.bottomAnchor, constant: 8),
            rule.leadingAnchor.constraint(equalTo: head.leadingAnchor),
            rule.trailingAnchor.constraint(equalTo: head.trailingAnchor),
            scroll.topAnchor.constraint(equalTo: rule.bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            rows.widthAnchor.constraint(equalTo: scroll.widthAnchor, constant: -36),
        ])
        model.listen(self) { [weak self] change in
            if [.system, .biogate, .link].contains(change) { self?.reload() }
        }
        reload()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        model.refreshSystem()
        reload()
        let t = Timer(timeInterval: 1, repeats: true) { [weak self] _ in self?.tick() }
        RunLoop.main.add(t, forMode: .common)
        clock = t
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        clock?.invalidate()
        clock = nil
    }

    private func tick() {
        ticks += 1
        let now = Date().timeIntervalSince1970 * 1000
        for c in model.challenges where c.expiresMs <= now { model.expire(c) }
        if ticks % 5 == 0 { model.refreshSystem() }
    }

    // MARK: rows

    private func reload() {
        // New rows under a finger would swallow its tap; the next snapshot redraws them.
        guard isViewLoaded, !scroll.isTracking else { return }
        let s = model.system
        dot.backgroundColor = model.isConnected ? Ink.teal : Ink.rule
        dot.isAccessibilityElement = true
        dot.accessibilityLabel = model.isConnected ? "Connected" : "Not connected"
        uptime.text = s.bootedMs > 0 ? "M1 " + SystemState.uptime(Date().timeIntervalSince1970 * 1000 - s.bootedMs) : ""
        rows.arrangedSubviews.forEach { $0.removeFromSuperview() }

        if let said = problem ?? model.biogateProblem {
            space(12)
            rows.addArrangedSubview(Make.label(said, Face.ui(14), Ink.claret, lines: 0))
        }
        heavy(s)
        builder(s)
        laptop(s)
        biogate()
        section("Docs", trailing: [])
        rows.addArrangedSubview(line(Make.label("Explainers on the laptop", Face.ui(14), Ink.muted), Make.button("Open", .plain(Ink.teal)) { [weak self] in self?.openDocs() }))
    }

    private func space(_ h: CGFloat) { rows.addArrangedSubview(UIView().sized(height: h)) }

    private func section(_ name: String, trailing: [UIView]) {
        space(18)
        let l = Make.label(name, Face.serif(20), Ink.black)
        l.accessibilityTraits = .header
        rows.addArrangedSubview(Make.stack(.horizontal, 12, align: .firstBaseline, [l, Make.gap()] + trailing))
        space(8)
    }

    private func line(_ views: UIView...) -> UIView {
        var all = views
        all.insert(Make.gap(), at: 1)
        return Make.stack(.horizontal, 8, align: .center, all)
    }

    private func heavy(_ s: SystemState) {
        let running = s.queues.reduce(0) { $0 + $1.running.count }, waiting = s.queues.reduce(0) { $0 + $1.waiting.count }
        section(
            "Heavy Queue",
            trailing: [
                Make.label("\(running) running", Face.ui(13), running > 0 ? Ink.teal : Ink.muted),
                Make.label("\(waiting) waiting", Face.ui(13), Ink.muted),
            ])
        if running + waiting == 0 {
            rows.addArrangedSubview(Make.label("Nothing is running.", Face.ui(14), Ink.muted))
            space(8)
        }
        var n = 0
        for q in s.queues {
            for item in q.running {
                n += 1
                rows.addArrangedSubview(job(n, item, note: q.label + "  " + SystemState.uptime(s.nowMs - item.sinceMs), running: true, [
                    Make.button("Stop", .outlined(Ink.claret), font: Face.ui(13, .semibold), radius: 22) { [weak self] in
                        self?.confirmStop(item, place: q.place)
                    }
                ]))
            }
            for (i, item) in q.waiting.enumerated() {
                n += 1
                var acts: [UIView] = []
                if i > 0 { acts.append(icon("arrow.up", "Run first") { [weak self] in self?.heavy(.first, item, q.place) }) }
                acts.append(icon("xmark", "Take out of the queue") { [weak self] in self?.heavy(.cancel, item, q.place) })
                rows.addArrangedSubview(job(n, item, note: "waiting for " + q.label, running: false, acts))
            }
        }
    }

    private func icon(_ name: String, _ label: String, _ act: @escaping () -> Void) -> UIView {
        let b = Make.button("", icon: name, .plain(Ink.muted), act).sized(width: 44)
        b.accessibilityLabel = label
        return b
    }

    private func job(_ n: Int, _ item: HeavyQueue.Item, note: String, running: Bool, _ acts: [UIView]) -> UIView {
        let number = Make.label(String(n), Face.mono(13), running ? Ink.teal : Ink.muted).sized(width: 22)
        let what = Make.label(item.command.isEmpty ? item.title : item.command, Face.mono(13, bold: running), Ink.black, lines: 2)
        what.lineBreakMode = .byTruncatingTail
        let who = item.who.isEmpty ? note : note + "  " + item.who
        let text = Make.stack(.vertical, 2, [what, Make.label(who, Face.ui(12.5), Ink.muted)])
        text.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        let row = Make.stack(.horizontal, 6, align: .center, [number, text] + acts)
        let box = UIView()
        box.add(row)
        row.fill(box, UIEdgeInsets(top: 8, left: 10, bottom: 8, right: 8))
        if running {
            box.backgroundColor = Ink.wheat
            box.layer.cornerRadius = 8
        }
        return box
    }

    private func builder(_ s: SystemState) {
        guard !s.builderDisk.isEmpty || !s.builderLoad.isEmpty else { return }
        space(8)
        let spark = Sparkline(s.builderLoad)
        var parts: [UIView] = [Make.label("guix-builder", Face.mono(12), Ink.black), spark, Make.gap()]
        func reading(_ name: String, _ value: String, _ color: UIColor = Ink.black) {
            let t = NSMutableAttributedString(string: name + " ", attributes: [.foregroundColor: Ink.muted, .font: Face.mono(12)])
            t.append(NSAttributedString(string: value, attributes: [.foregroundColor: color, .font: Face.mono(12, bold: true)]))
            let l = Make.label("", Face.mono(12))
            l.attributedText = t
            l.setContentCompressionResistancePriority(.required, for: .horizontal)
            parts.append(l)
        }
        if let load = s.builderLoad.last { reading("load", String(format: "%.1f", load)) }
        if !s.builderDisk.isEmpty { reading("disk", s.builderDisk) }
        if let hit = s.cacheHit { reading("cache", String(format: "%.0f%%", hit <= 1 ? hit * 100 : hit), Ink.teal) }
        let strip = Make.stack(.horizontal, 9, align: .center, parts)
        let box = UIView()
        box.backgroundColor = Ink.ivory
        let top = Make.rule(), bottom = Make.rule()
        box.add(strip, top, bottom)
        strip.fill(box, UIEdgeInsets(top: 9, left: 8, bottom: 9, right: 8))
        NSLayoutConstraint.activate([
            top.topAnchor.constraint(equalTo: box.topAnchor), top.widthAnchor.constraint(equalTo: box.widthAnchor),
            bottom.bottomAnchor.constraint(equalTo: box.bottomAnchor), bottom.widthAnchor.constraint(equalTo: box.widthAnchor),
        ])
        rows.addArrangedSubview(box)
    }

    private func laptop(_ s: SystemState) {
        section("Laptop", trailing: [])
        var lines: [String] = []
        if s.bootedMs > 0 {
            lines.append("Asahi M1  booted " + Self.date.string(from: Date(timeIntervalSince1970: s.bootedMs / 1000)))
        }
        if let mb = s.freeMemoryMB { lines.append(String(format: "%.1f GB free RAM", mb / 1024)) }
        if let l = model.laptop { lines.append("\(l.host):\(l.port)") }
        let text = Make.label(lines.joined(separator: "\n"), Face.ui(14), Ink.ink, lines: 0)
        let reboot = Make.button("Reboot laptop\u{2026}", .outlined(Ink.claret), font: Face.ui(14, .semibold), radius: 22) { [weak self] in self?.confirmReboot() }
        reboot.isEnabled = s.canReboot && model.isConnected && !s.bootID.isEmpty
        rows.addArrangedSubview(line(text, reboot))
        rows.addArrangedSubview(line(Make.label(model.isPaired ? "Paired" : "Not paired", Face.ui(14), Ink.muted), Make.button("Pairing", .plain(Ink.teal)) { [weak self] in
            guard let self else { return }
            present(PairSheet(model: model), animated: false)
        }))
        rows.addArrangedSubview(Make.rule())
    }

    private func biogate() {
        let waiting = model.challenges
        section("Biogate", trailing: [Make.label("\(waiting.count) pending", Face.ui(13), waiting.isEmpty ? Ink.muted : Ink.claret)])
        for c in waiting {
            let command = Make.label(c.command, Face.mono(13), Ink.black, lines: 2)
            rows.addArrangedSubview(line(command, Make.button("Review", .plain(Ink.teal)) { [weak self] in self?.dock?.review(c) }))
        }
    }

    private static let date: DateFormatter = {
        let f = DateFormatter()
        f.setLocalizedDateFormatFromTemplate("MMMdHHmm")
        return f
    }()

    // MARK: acting

    private func openDocs() { navigationController?.pushViewController(DocsViewController(model: model), animated: true) }

    private func heavy(_ verb: AmpRequest.HeavyVerb, _ item: HeavyQueue.Item, _ place: String) {
        run(.heavy(verb, item.id, place: place, cmdID: AppModel.uuid()))
    }

    private func confirmStop(_ item: HeavyQueue.Item, place: String) {
        present(ConfirmSheet("Stop this run?", detail: item.command.isEmpty ? item.title : item.command, action: "Stop") { [weak self] in
            self?.heavy(.stop, item, place)
        }, animated: false)
    }

    private func confirmReboot() {
        let boot = model.system.bootID
        let running = model.system.queues.reduce(0) { $0 + $1.running.count }
        let work = running == 0 ? "" : running == 1 ? " One heavy run stops." : " \(running) heavy runs stop."
        present(ConfirmSheet("Reboot the laptop?", detail: "Every session on it ends." + work, action: "Reboot now") { [weak self] in
            self?.run(.reboot(bootID: boot))
        }, animated: false)
    }

    private func run(_ r: AmpRequest) {
        model.json(r) { [weak self] result in
            guard let self else { return }
            if case .failure(let e) = result { problem = e.message } else { problem = nil }
            reload()
            model.refreshSystem()
        }
    }
}

/// Load over time with no axes; the newest reading is the dot.
final class Sparkline: UIView {
    private let values: [Double]

    init(_ values: [Double]) {
        self.values = values
        super.init(frame: .zero)
        backgroundColor = .clear
        contentMode = .redraw
        isAccessibilityElement = false
        let w = widthAnchor.constraint(equalToConstant: 48)
        w.priority = .defaultHigh
        NSLayoutConstraint.activate([w, heightAnchor.constraint(equalToConstant: 16)])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    override func draw(_ rect: CGRect) {
        guard let last = values.last else { return }
        let low = min(values.min() ?? 0, last), span = max((values.max() ?? 0) - low, 0.5)
        let box = bounds.insetBy(dx: 3, dy: 3)
        let points = values.enumerated().map { i, v in
            CGPoint(
                x: values.count == 1 ? box.maxX : box.minX + box.width * CGFloat(i) / CGFloat(values.count - 1),
                y: box.maxY - box.height * CGFloat((v - low) / span))
        }
        Ink.teal.set()
        let path = UIBezierPath()
        path.lineWidth = 1.5
        path.lineJoinStyle = .round
        path.move(to: points[0])
        points.dropFirst().forEach(path.addLine)
        path.stroke()
        UIBezierPath(arcCenter: points[points.count - 1], radius: 2.2, startAngle: 0, endAngle: 2 * .pi, clockwise: true).fill()
    }
}

/// The second step of anything that cannot be taken back.
final class ConfirmSheet: GlassSheet {
    private let heading, detail, action: String
    private let act: () -> Void

    init(_ heading: String, detail: String, action: String, act: @escaping () -> Void) {
        (self.heading, self.detail, self.action, self.act) = (heading, detail, action, act)
        super.init()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        title(heading)
        stack.addArrangedSubview(Make.label(detail, Face.ui(15), Ink.ink, lines: 0))
        buttons([
            Make.button("Cancel", .outlined(Ink.teal)) { [weak self] in self?.close() },
            Make.button(action, .outlined(Ink.claret)) { [weak self] in
                guard let self else { return }
                close(act)
            },
        ])
    }
}

/// One privileged action, exactly as the laptop will run it, and the face that allows it.
final class BiogateSheet: GlassSheet {
    private let model: AppModel
    private let challenge: BiogateChallenge
    private let left = Make.label("", Face.mono(12.5), Ink.black)
    private let problem = Make.label("", Face.ui(14), Ink.claret, lines: 0)
    private var approve: UIButton?
    private var clock: Timer?

    init(model: AppModel, challenge: BiogateChallenge) {
        self.model = model
        self.challenge = challenge
        super.init()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        let face = UIImageView(image: UIImage(systemName: "faceid", withConfiguration: UIImage.SymbolConfiguration(pointSize: 30, weight: .regular)))
        face.tintColor = Ink.teal
        face.contentMode = .center
        stack.addArrangedSubview(face)
        let heading = Make.label("Approve privileged action", Face.serif(20), Ink.black, lines: 2)
        heading.textAlignment = .center
        heading.accessibilityTraits = .header
        stack.addArrangedSubview(heading)

        // Never shortened: what is hidden here would be approved unseen.
        let command = Make.label(challenge.command, Face.mono(13.5, bold: true), Ink.black, lines: 0)
        command.lineBreakMode = .byCharWrapping
        let scroll = UIScrollView()
        scroll.add(command)
        command.fill(scroll)
        let whole = scroll.heightAnchor.constraint(equalTo: command.heightAnchor)
        whole.priority = .defaultHigh
        NSLayoutConstraint.activate([
            command.widthAnchor.constraint(equalTo: scroll.widthAnchor), whole, scroll.heightAnchor.constraint(lessThanOrEqualToConstant: 220),
        ])
        let host = Make.label("host: " + challenge.host, Face.mono(12.5), Ink.muted)
        let request = Make.label("req: " + String(challenge.id.prefix(12)), Face.mono(12.5), Ink.claret)
        let facts = Make.stack(.horizontal, 8, [host, Make.gap(), request, Make.gap(), left])
        let card = UIView()
        card.backgroundColor = Ink.ivory
        card.layer.cornerRadius = 12
        let inside = Make.stack(.vertical, 10, [scroll, Make.rule(), facts])
        card.add(inside)
        inside.fill(card, UIEdgeInsets(top: 12, left: 12, bottom: 12, right: 12))
        stack.addArrangedSubview(card)
        problem.isHidden = true
        stack.addArrangedSubview(problem)

        let yes = Make.button("Approve with Face ID", icon: "faceid", .filled, radius: 22) { [weak self] in self?.sign() }
        approve = yes
        buttons([
            Make.button("Deny", .outlined(Ink.ink), radius: 22) { [weak self] in
                guard let self else { return }
                model.answer(challenge, approve: false, signature: [])
                close()
            },
            yes,
        ])
        tick()
        let t = Timer(timeInterval: 1, repeats: true) { [weak self] _ in self?.tick() }
        RunLoop.main.add(t, forMode: .common)
        clock = t
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        clock?.invalidate()
        clock = nil
    }

    private func tick() {
        let seconds = Int((challenge.expiresMs / 1000 - Date().timeIntervalSince1970).rounded(.up))
        left.text = "expires \(max(0, seconds))s"
        guard seconds <= 0 else { return }
        clock?.invalidate()
        clock = nil
        model.expire(challenge)
        close()
    }

    private func sign() {
        approve?.isEnabled = false
        BiogateSigner.approve(challenge) { [weak self] result in
            guard let self else { return }
            approve?.isEnabled = true
            switch result {
            case .success(let signature):
                Haptics.shared.success()
                model.answer(challenge, approve: true, signature: signature)
                close()
            case .failure:
                problem.text = "Nothing was approved. If the enrolled faces changed, make a new approval key in System, Pairing."
                problem.isHidden = false
            }
        }
    }
}

/// Which laptop this phone talks to, and the two keys the laptop must know.
final class PairSheet: GlassSheet {
    private let model: AppModel
    private let host = Make.field("100.x.y.z or laptop.tailnet.ts.net", font: Face.mono(14))
    private let port = Make.field(String(Amp.port), font: Face.mono(14))
    private let key = Make.field("agents-gw public key, 64 hex digits", font: Face.mono(14))
    private let problem = Make.label("", Face.ui(14), Ink.claret, lines: 0)
    private let keys = Make.stack(.vertical, 4)

    init(model: AppModel) {
        self.model = model
        super.init()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        title("Pair with the laptop", done: true)
        host.text = model.laptop?.host
        port.text = model.laptop.map { String($0.port) }
        key.text = model.laptop.map { PeerIdentity.hex($0.key) }
        host.keyboardType = .URL
        port.keyboardType = .numberPad
        for (f, name) in [(host, "Laptop address"), (port, "Port"), (key, "Laptop key")] {
            Make.exactText(f)
            f.accessibilityLabel = name
            f.backgroundColor = Ink.ivory
            f.borderStyle = .roundedRect
            stack.addArrangedSubview(f.sized(height: 44))
        }
        stack.addArrangedSubview(keys)
        showKeys()
        problem.isHidden = true
        stack.addArrangedSubview(problem)
        buttons([
            Make.button("New approval key", .outlined(Ink.claret)) { [weak self] in
                BiogateSigner.reset()
                self?.showKeys()
            },
            Make.button("Pair", .filled) { [weak self] in self?.pair() },
        ])
    }

    private func showKeys() {
        keys.arrangedSubviews.forEach { $0.removeFromSuperview() }
        let phone = (try? PeerIdentity.deviceKey()).map { PeerIdentity.hex([UInt8]($0.publicKey.rawRepresentation)) }
        let approval = (try? BiogateSigner.publicKey()).map(PeerIdentity.hex)
        for (name, value) in [("Phone key", phone), ("Approval key", approval)] {
            let l = Make.label(name + "  " + (value.map { $0.prefix(12) + "\u{2026}" } ?? "unavailable"), Face.mono(12.5), Ink.muted)
            var row: [UIView] = [l, Make.gap()]
            if let value {
                let copy = Make.button("Copy", .plain(Ink.teal)) { UIPasteboard.general.string = value }
                copy.accessibilityLabel = "Copy " + name.lowercased()
                row.append(copy)
            }
            keys.addArrangedSubview(Make.stack(.horizontal, 8, align: .center, row))
        }
    }

    private func pair() {
        let address = (host.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let number = (port.text ?? "").isEmpty ? Amp.port : UInt16(port.text ?? "") ?? 0
        guard !address.isEmpty, number > 0, let bytes = PeerIdentity.bytes(hex: key.text ?? "") else {
            problem.text = "An address, a port and the laptop's 64 hex digits are needed."
            problem.isHidden = false
            return
        }
        close { [model] in model.pair(host: address, port: number, key: bytes) }
    }
}
#endif
