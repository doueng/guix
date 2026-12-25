#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import PhotosUI
import UIKit

/// Live agent sessions side by side: pull sideways to change session, write at the bottom.
final class SessionViewController: UIViewController, DockPage, UITextFieldDelegate, PHPickerViewControllerDelegate, UIGestureRecognizerDelegate {
    private let model: AppModel
    /// A session id, or a thread whose session is wanted.
    private var wanted: String
    private var sessions: [SessionInfo] = []
    private var at = 0
    private var pages: [String: TranscriptView] = [:]

    private let strip = SessionStrip()
    private let latency = Make.label("", Face.mono(12.5), Ink.teal)
    private let stage = UIView()
    private let field = Make.field("Message…", font: Face.ui(16))
    private let chip = UIImageView()
    private let chipBox = UIView()
    private var photo: Data?

    init(model: AppModel, wanted: String) {
        self.model = model
        self.wanted = wanted
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    var hidesDock: Bool { true }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Ink.paper
        let back = Make.glassButton("Inbox", icon: "chevron.left") { [weak self] in self?.navigationController?.popViewController(animated: true) }
        let title = Make.label("Sessions", Face.serif(19, .semibold), Ink.black)
        title.accessibilityTraits = .header
        let line = Make.rule()
        let composer = makeComposer()
        makeChip()
        stage.clipsToBounds = true
        view.add(stage, back, title, latency, strip, line, chipBox, composer)
        let safe = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            back.topAnchor.constraint(equalTo: safe.topAnchor, constant: 6), back.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 12),
            title.centerXAnchor.constraint(equalTo: view.centerXAnchor), title.centerYAnchor.constraint(equalTo: back.centerYAnchor),
            latency.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -18), latency.centerYAnchor.constraint(equalTo: back.centerYAnchor),
            strip.topAnchor.constraint(equalTo: back.bottomAnchor, constant: 8),
            strip.leadingAnchor.constraint(equalTo: view.leadingAnchor), strip.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            line.topAnchor.constraint(equalTo: strip.bottomAnchor),
            line.leadingAnchor.constraint(equalTo: view.leadingAnchor), line.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            stage.topAnchor.constraint(equalTo: line.bottomAnchor), stage.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            stage.leadingAnchor.constraint(equalTo: view.leadingAnchor), stage.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            composer.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 12), composer.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -12),
            composer.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor, constant: -8), composer.heightAnchor.constraint(equalToConstant: 56),
            chipBox.trailingAnchor.constraint(equalTo: composer.trailingAnchor), chipBox.bottomAnchor.constraint(equalTo: composer.topAnchor, constant: -8),
        ])
        strip.onPick = { [weak self] in self?.show($0) }
        let pan = UIPanGestureRecognizer(target: self, action: #selector(dragged))
        pan.delegate = self
        stage.addGestureRecognizer(pan)
        model.listen(self) { [weak self] change in
            switch change {
            case .sessions: self?.reload()
            case .link: self?.showLink()
            default: break
            }
        }
        showLink()
        reload()
        model.send(.sessions)
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        pages.values.forEach { $0.isLive = false }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        place(0)
    }

    private func showLink() {
        latency.text = model.isConnected ? model.roundTrip.map { "\(Int(($0 * 1000).rounded()))ms" } ?? "" : "offline"
        latency.textColor = model.isConnected ? Ink.teal : Ink.muted
    }

    // MARK: sessions

    private func reload() {
        sessions = model.sessions
        let handle = model.thread(wanted)?.handle ?? wanted
        let found = sessions.firstIndex { $0.id == wanted } ?? sessions.firstIndex { $0.title.contains(handle) }
        if found == nil {
            // A session the list leaves out can still be read by its id.
            sessions.insert(SessionInfo(["id": .string(wanted), "title": .string(handle)]), at: 0)
        }
        show(found ?? 0)
    }

    private func page(_ i: Int) -> TranscriptView? {
        guard sessions.indices.contains(i) else { return nil }
        let id = sessions[i].id
        if let p = pages[id] { return p }
        let p = TranscriptView(model: model, id: id)
        p.onLink = { [weak self] in self?.dock?.open($0) }
        pages[id] = p
        return p
    }

    private func show(_ i: Int) {
        guard sessions.indices.contains(i) else { return }
        at = i
        wanted = sessions[i].id
        strip.show(sessions, picked: i)
        field.placeholder = "Message \(sessions[i].title)…"
        for (id, p) in pages { p.isLive = id == wanted }
        page(i)?.isLive = true
        place(0)
    }

    /// The shown page and its neighbours, `dx` points from rest. Only pages in sight are in the tree.
    private func place(_ dx: CGFloat) {
        let w = stage.bounds.width
        guard w > 0 else { return }
        let near = [at - 1, at, at + 1].compactMap { i in page(i).map { (i, $0) } }
        for v in stage.subviews where !near.contains(where: { $0.1 === v }) { v.removeFromSuperview() }
        for (i, p) in near {
            if p.superview !== stage { stage.addSubview(p) }
            p.bounds.size = stage.bounds.size
            p.center = CGPoint(x: w / 2 + CGFloat(i - at) * w + dx, y: stage.bounds.midY)
        }
    }

    func gestureRecognizerShouldBegin(_ g: UIGestureRecognizer) -> Bool {
        guard let v = (g as? UIPanGestureRecognizer)?.velocity(in: stage) else { return true }
        return abs(v.x) > abs(v.y) * 1.4
    }

    @objc private func dragged(_ g: UIPanGestureRecognizer) {
        var dx = g.translation(in: stage).x
        let speed = g.velocity(in: stage).x, w = stage.bounds.width
        if !sessions.indices.contains(dx > 0 ? at - 1 : at + 1) { dx /= 4 }
        switch g.state {
        case .changed: place(dx)
        case .ended, .cancelled:
            // Where the finger would have carried it decides, so a short flick is enough.
            let reach = dx + speed * 0.12
            let next = g.state == .ended && abs(reach) > w / 2 ? at + (reach > 0 ? -1 : 1) : at
            guard sessions.indices.contains(next) else { return Spring.run { self.place(0) } }
            let left = CGFloat(at - next) * w
            Spring.run(velocity: left == dx ? 0 : speed / (left - dx)) { self.place(left) } done: { if next != self.at { self.show(next) } }
        default: break
        }
    }

    // MARK: writing

    private func makeComposer() -> UIView {
        let glass = GlassChrome(.capsule)
        let pick = Make.button("", icon: "photo", .plain(Ink.teal)) { [weak self] in
            var c = PHPickerConfiguration()
            c.filter = .images
            let p = PHPickerViewController(configuration: c)
            p.delegate = self
            self?.present(p, animated: true)
        }
        pick.accessibilityLabel = "Attach a photo"
        let send = Make.button("", icon: "arrow.up", .filled, radius: 22) { [weak self] in self?.send() }.sized(width: 44, height: 44)
        send.accessibilityLabel = "Send"
        field.returnKeyType = .send
        field.delegate = self
        let row = Make.stack(.horizontal, 4, align: .center, [pick, field, send])
        glass.contentView.add(row)
        row.fill(glass.contentView, UIEdgeInsets(top: 0, left: 6, bottom: 0, right: 6))
        pick.setContentHuggingPriority(.required, for: .horizontal)
        return glass
    }

    private func makeChip() {
        chipBox.backgroundColor = Ink.wheat
        chipBox.layer.cornerRadius = 12
        chipBox.isHidden = true
        chip.contentMode = .scaleAspectFill
        chip.clipsToBounds = true
        chip.layer.cornerRadius = 7
        let drop = Make.button("", icon: "xmark", .plain(Ink.claret)) { [weak self] in self?.attach(nil) }
        drop.accessibilityLabel = "Remove the photo"
        let row = Make.stack(.horizontal, 6, align: .center, [chip.sized(width: 58, height: 44), drop.sized(width: 44)])
        chipBox.add(row)
        row.fill(chipBox, UIEdgeInsets(top: 6, left: 6, bottom: 6, right: 4))
    }

    private func attach(_ image: UIImage?) {
        chip.image = image
        photo = image?.jpegData(compressionQuality: 0.8)
        chipBox.isHidden = photo == nil
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let item = results.first?.itemProvider, item.canLoadObject(ofClass: UIImage.self) else { return }
        item.loadObject(ofClass: UIImage.self) { [weak self] image, _ in
            guard let image = image as? UIImage else { return }
            // A model reads no more detail than this, and cellular uploads cost seconds.
            let k = min(1, 1600 / max(image.size.width, image.size.height, 1))
            let size = CGSize(width: image.size.width * k, height: image.size.height * k)
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            let small = UIGraphicsImageRenderer(size: size, format: format).image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
            DispatchQueue.main.async { self?.attach(small) }
        }
    }

    private func send() {
        let text = (field.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty || photo != nil, sessions.indices.contains(at) else { return }
        let id = sessions[at].id, sent = photo
        if let sent { model.upload(sent) }
        model.json(.send(text, to: id, images: sent.map { [$0.count] } ?? [], cmdID: AppModel.uuid())) { [weak self] result in
            guard let self, case .failure(let r) = result else { return }
            // Back in the field, so nothing written is lost.
            if field.text?.isEmpty ?? true { field.text = text }
            complain(r.message)
        }
        field.text = ""
        attach(nil)
        Haptics.shared.tick()
        pages[id]?.poll()
    }

    func textFieldShouldReturn(_ f: UITextField) -> Bool {
        send()
        return false
    }
}

/// Session tabs in small capitals, a claret rule under the open one and a claret square on a busy one.
final class SessionStrip: UIScrollView {
    var onPick: ((Int) -> Void)?
    private let row = Make.stack(.horizontal, 0)

    override init(frame: CGRect) {
        super.init(frame: frame)
        showsHorizontalScrollIndicator = false
        add(row)
        row.fill(self)
        row.heightAnchor.constraint(equalTo: frameLayoutGuide.heightAnchor).isActive = true
        heightAnchor.constraint(equalToConstant: 54).isActive = true
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ sessions: [SessionInfo], picked: Int) {
        row.arrangedSubviews.forEach { $0.removeFromSuperview() }
        for (i, s) in sessions.enumerated() {
            let head = NSMutableAttributedString(
                string: (s.project.isEmpty ? "session" : s.project).uppercased(), attributes: [.font: Face.ui(12, .bold), .foregroundColor: Ink.black])
            if s.busy { head.append(NSAttributedString(string: "  ■", attributes: [.font: Face.ui(10), .foregroundColor: Ink.claret])) }
            var c = UIButton.Configuration.plain()
            c.attributedTitle = AttributedString(head)
            c.attributedSubtitle = AttributedString(String(s.title.prefix(28)), attributes: AttributeContainer([.font: Face.ui(12), .foregroundColor: Ink.muted]))
            c.titleAlignment = .leading
            c.contentInsets = .init(top: 0, leading: 14, bottom: 0, trailing: 18)
            c.background.cornerRadius = 0
            c.background.backgroundColor = i == picked ? Ink.wheat : .clear
            let b = UIButton(configuration: c, primaryAction: UIAction { [weak self] _ in self?.onPick?(i) })
            b.accessibilityTraits = i == picked ? [.button, .selected] : .button
            if i == picked {
                let line = Make.rule(Ink.claret, 2.5)
                b.add(line)
                NSLayoutConstraint.activate([
                    line.leadingAnchor.constraint(equalTo: b.leadingAnchor), line.trailingAnchor.constraint(equalTo: b.trailingAnchor),
                    line.bottomAnchor.constraint(equalTo: b.bottomAnchor),
                ])
            }
            row.addArrangedSubview(b)
        }
        layoutIfNeeded()
        if row.arrangedSubviews.indices.contains(picked) { scrollRectToVisible(row.arrangedSubviews[picked].frame, animated: false) }
    }
}

/// One session's transcript, newest at the bottom.
final class TranscriptView: UIView, UITableViewDataSource, UITableViewDelegate {
    private enum Row {
        case prompt(String)
        case prose(String)
        case call(TranscriptMessage.Call, output: String?)
    }

    var onLink: ((TermLink.Target) -> Void)?
    /// Whether it follows the session; only the page in front does.
    var isLive = false {
        didSet {
            guard isLive != oldValue else { return }
            timer?.invalidate()
            timer = nil
            guard isLive else { return }
            poll()
            timer = Timer.scheduledTimer(withTimeInterval: 1.5, repeats: true) { [weak self] _ in self?.poll() }
        }
    }

    private let model: AppModel
    private let id: String
    private var messages: [TranscriptMessage] = []
    private var rows: [Row] = []
    private var open: Set<String> = []
    private var asking = false
    private var timer: Timer?
    private let list = UITableView()

    init(model: AppModel, id: String) {
        self.model = model
        self.id = id
        super.init(frame: .zero)
        list.dataSource = self
        list.delegate = self
        list.backgroundColor = .clear
        list.separatorStyle = .none
        list.showsVerticalScrollIndicator = false
        list.estimatedRowHeight = 120
        list.keyboardDismissMode = .interactive
        list.contentInset = UIEdgeInsets(top: 8, left: 0, bottom: 120, right: 0)
        list.register(BlockCell.self, forCellReuseIdentifier: "block")
        list.frame = bounds
        list.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        addSubview(list)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    deinit { timer?.invalidate() }

    func poll() {
        guard !asking else { return }
        asking = true
        // The last message may still be growing, so it is asked for again.
        model.json(.transcript(id, from: messages.last?.index ?? 0)) { [weak self] result in
            guard let self else { return }
            asking = false
            guard case .success(let j) = result else { return }
            let next = TranscriptMessage.merge(messages, j["messages"].array.map(TranscriptMessage.init))
            guard next != messages else { return }
            messages = next
            reload()
        }
    }

    private func reload() {
        var outputs: [String: String] = [:]
        for m in messages { if let call = m.answers { outputs[call] = m.text } }
        rows = messages.flatMap { m -> [Row] in
            switch m.role {
            case .user: return m.text.isEmpty ? [] : [.prompt(m.text)]
            case .assistant: return (m.text.isEmpty ? [] : [.prose(m.text)]) + m.calls.map { .call($0, output: outputs[$0.id]) }
            case .tool: return []
            }
        }
        let follow = list.contentOffset.y >= list.contentSize.height - list.bounds.height - 40
        list.reloadData()
        if follow, !rows.isEmpty, !list.isTracking { list.scrollToRow(at: IndexPath(row: rows.count - 1, section: 0), at: .bottom, animated: false) }
    }

    func tableView(_ t: UITableView, numberOfRowsInSection section: Int) -> Int { rows.count }

    func tableView(_ t: UITableView, cellForRowAt at: IndexPath) -> UITableViewCell {
        let cell = t.dequeueReusableCell(withIdentifier: "block", for: at) as! BlockCell
        cell.onLink = onLink
        switch rows[at.row] {
        case .prompt(let s): cell.show(prompt: s)
        case .prose(let s): cell.show(prose: s)
        case .call(let c, let output): cell.show(call: c, output: output, open: open.contains(c.id))
        }
        return cell
    }

    func tableView(_ t: UITableView, didSelectRowAt at: IndexPath) {
        guard case .call(let c, _) = rows[at.row] else { return }
        open.formSymmetricDifference([c.id])
        UIView.performWithoutAnimation { t.reloadRows(at: [at], with: .none) }
    }
}

final class BlockCell: UITableViewCell {
    var onLink: ((TermLink.Target) -> Void)?
    private let stack = Make.stack(.vertical, 8)

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        backgroundColor = .clear
        selectionStyle = .none
        contentView.add(stack)
        stack.fill(contentView, UIEdgeInsets(top: 6, left: 18, bottom: 6, right: 18))
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    private func set(_ views: [UIView]) {
        stack.arrangedSubviews.forEach { $0.removeFromSuperview() }
        views.forEach(stack.addArrangedSubview)
    }

    private func text(_ s: NSAttributedString) -> UIView {
        let v = ProseView()
        v.show(s)
        v.onLink = { [weak self] in self?.onLink?($0) }
        return v
    }

    func show(prompt: String) {
        set([Make.rule(Ink.black, 2), text(NSAttributedString(string: prompt, attributes: [.font: Face.serif(21), .foregroundColor: Ink.black]))])
    }

    func show(prose: String) { set([text(Editorial.markdown(prose))]) }

    func show(call: TranscriptMessage.Call, output: String?, open: Bool) {
        let first = call.text.split(separator: "\n").first.map(String.init) ?? ""
        let head = NSMutableAttributedString(string: (open ? "▾ " : "▸ ") + call.name + " ", attributes: [.font: Face.mono(13), .foregroundColor: Ink.muted])
        if !open { head.append(NSAttributedString(string: first, attributes: [.font: Face.mono(13), .foregroundColor: Ink.black])) }
        let l = Make.label("", Face.mono(13))
        l.attributedText = head
        l.accessibilityTraits = .button
        l.accessibilityHint = open ? "Hides the call" : "Shows the call"
        var views = [boxed(l)]
        if open {
            views.append(boxed(code(call.text, call.name == "bash" || call.name == "run" ? .shell : .clojure)))
            if let output, !output.isEmpty { views.append(boxed(code(String(output.prefix(4000)), output.hasPrefix("diff ") ? .diff : .plain))) }
        }
        set(views)
    }

    /// Long lines pull sideways and keep their columns.
    private func code(_ s: String, _ language: CodeLanguage) -> UIView {
        let l = Make.label("", Face.mono(12.5), Ink.ink, lines: 0)
        l.attributedText = Code.highlighted(s, language, font: Face.mono(12.5))
        l.lineBreakMode = .byClipping
        let scroll = UIScrollView()
        scroll.showsHorizontalScrollIndicator = false
        scroll.add(l)
        l.fill(scroll)
        scroll.heightAnchor.constraint(equalTo: l.heightAnchor).isActive = true
        return scroll
    }

    private func boxed(_ v: UIView) -> UIView {
        let box = UIView()
        box.backgroundColor = Ink.wheat
        box.layer.cornerRadius = 8
        box.add(v)
        v.fill(box, UIEdgeInsets(top: 11, left: 12, bottom: 11, right: 12))
        return box
    }
}
#endif
