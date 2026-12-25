#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import UIKit

extension Make {
    /// A round-ended button of glass, for the corners of a page.
    static func glassButton(_ title: String, icon: String? = nil, font: UIFont = Face.ui(15, .medium), _ act: @escaping () -> Void) -> GlassChrome {
        let g = GlassChrome(.capsule, interactive: true)
        let b = button(title, icon: icon, .plain(Ink.ink), font: font, act)
        g.contentView.add(b)
        b.fill(g.contentView)
        b.widthAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
        return g
    }
}

/// One thread as an article: what it asks, then how it got here.
final class ThreadViewController: UIViewController, DockPage {
    private struct Entry: Equatable { var time: Double, text: String }

    /// Everything the page is made of; the page is only rebuilt when it differs.
    private struct Shown: Equatable {
        var thread: InboxThread?
        var progress: [Entry] = []
        var project = "", worker = ""
        var picked: [String: Int] = [:]
        var open: Set<String> = []
        var refused: String?
        var note: String?
    }

    private let model: AppModel
    private let id: String
    private var want = Shown() { didSet { if want != oldValue { build() } } }
    private var written: [String: String] = [:]
    private let scroll = UIScrollView()
    private let page = Make.stack(.vertical, 12)
    private let state = Make.label("", Face.ui(14, .semibold))

    init(model: AppModel, id: String) {
        self.model = model
        self.id = id
        super.init(nibName: nil, bundle: nil)
        want.thread = model.thread(id)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Ink.paper
        scroll.alwaysBounceVertical = true
        scroll.showsVerticalScrollIndicator = false
        scroll.keyboardDismissMode = .interactive
        view.add(scroll)
        scroll.add(page)
        let pill = GlassChrome(.capsule)
        pill.contentView.add(state)
        state.fill(pill.contentView, UIEdgeInsets(top: 0, left: 14, bottom: 0, right: 14))
        let back = Make.glassButton("Inbox", icon: "chevron.left") { [weak self] in self?.navigationController?.popViewController(animated: true) }
        let transcript = Make.glassButton("Transcript") { [weak self] in
            guard let self else { return }
            navigationController?.pushViewController(SessionViewController(model: model, wanted: want.thread?.id ?? id), animated: true)
        }
        view.add(back, pill, transcript)
        let safe = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.topAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),
            page.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 64),
            page.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -24),
            page.leadingAnchor.constraint(equalTo: scroll.frameLayoutGuide.leadingAnchor, constant: 18),
            page.trailingAnchor.constraint(equalTo: scroll.frameLayoutGuide.trailingAnchor, constant: -18),
            page.widthAnchor.constraint(equalTo: scroll.contentLayoutGuide.widthAnchor, constant: -36),
            back.topAnchor.constraint(equalTo: safe.topAnchor, constant: 6),
            back.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 12),
            pill.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            pill.centerYAnchor.constraint(equalTo: back.centerYAnchor),
            pill.heightAnchor.constraint(equalToConstant: 38),
            transcript.topAnchor.constraint(equalTo: back.topAnchor),
            transcript.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -12),
        ])
        build()
        model.listen(self) { [weak self] change in if change == .inbox { self?.refresh() } }
        refresh()
        load()
    }

    private func refresh() {
        var next = want
        next.thread = model.thread(id) ?? want.thread
        next.refused = next.thread.flatMap { model.inbox.queue.refused[$0.id] }
        want = next
    }

    private func load() {
        model.json(.thread(id)) { [weak self] result in
            guard let self else { return }
            switch result {
            case .failure(let r): if want.thread == nil { want.note = r.message }
            case .success(let j):
                let t = j["thread"].isNull ? j : j["thread"]
                var next = want
                if next.thread == nil { next.thread = InboxThread(t) }
                next.project = t["project"].name ?? ""
                next.worker = t["worker"]["id"].string ?? t["worker"].string ?? ""
                next.progress = (t["progress"].isNull ? t["history"] : t["progress"]).array.compactMap { e in
                    let text = e["text"].string ?? e["summary"].string ?? e["event"].name ?? ""
                    return text.isEmpty ? nil : Entry(time: Time.ms(e["at"]), text: text)
                }.sorted { $0.time > $1.time }
                want = next
            }
        }
        if let t = want.thread, t.unread { model.send(.mark(t.id, .read, cmdID: AppModel.uuid())) }
    }

    // MARK: the page

    private func build() {
        guard isViewLoaded else { return }
        page.arrangedSubviews.forEach { $0.removeFromSuperview() }
        guard let t = want.thread else {
            state.text = id
            page.addArrangedSubview(Make.label(want.note ?? "Loading \(id)", Face.serif(17.5), Ink.muted, lines: 0))
            return
        }
        let head = NSMutableAttributedString(string: t.handle + "  ", attributes: [.font: Face.mono(13), .foregroundColor: Ink.ink])
        head.append(NSAttributedString(
            string: t.needsYou ? "Needs you" : t.working ? "Working" : "Quiet",
            attributes: [.font: Face.ui(14, .semibold), .foregroundColor: t.needsYou ? Ink.claret : Ink.muted]))
        state.attributedText = head

        let title = Make.label(t.title, Face.serif(25, .semibold), Ink.black, lines: 0)
        title.accessibilityTraits = .header
        page.addArrangedSubview(title)
        let age = Time.age(Date().timeIntervalSince1970 * 1000 - t.updatedMs) + " ago"
        page.addArrangedSubview(Make.label([want.worker, want.project, age].filter { !$0.isEmpty }.joined(separator: "   "), Face.mono(12.5), Ink.muted))
        if let refused = want.refused { page.addArrangedSubview(Make.label("Not accepted: " + refused, Face.ui(15, .medium), Ink.claret, lines: 0)) }
        for card in t.liveCards { page.addArrangedSubview(cardView(card, t)) }
        if t.liveCards.isEmpty, !t.preview.isEmpty { page.addArrangedSubview(prose(Editorial.markdown(t.preview))) }

        guard !want.progress.isEmpty else { return }
        page.setCustomSpacing(26, after: page.arrangedSubviews.last!)
        page.addArrangedSubview(Make.label("Progress", Face.ui(15, .bold), Ink.black))
        let clock = DateFormatter()
        clock.dateFormat = "HH:mm"
        for e in want.progress {
            page.addArrangedSubview(Make.rule())
            let when = Make.label(e.time > 0 ? clock.string(from: Date(timeIntervalSince1970: e.time / 1000)) : "", Face.mono(12.5), Ink.muted).sized(width: 48)
            page.addArrangedSubview(Make.stack(.horizontal, 8, align: .firstBaseline, [when, Make.label(e.text, Face.ui(15), Ink.ink, lines: 0)]))
        }
    }

    private func prose(_ text: NSAttributedString) -> ProseView {
        let v = ProseView()
        v.show(text)
        v.onLink = { [weak self] in self?.dock?.open($0) }
        return v
    }

    private func cardView(_ card: DecisionCard, _ t: InboxThread) -> UIView {
        let choices = card.actions
        let rows = Make.stack(.vertical, 12)
        rows.addArrangedSubview(Make.label(card.kind.prefix(1).uppercased() + card.kind.dropFirst(), Face.ui(13, .semibold), Ink.claret))
        rows.addArrangedSubview(Make.label(card.text, Face.serif(19, .semibold), Ink.black, lines: 0))
        if !card.details.isEmpty || !card.evidence.isEmpty { addEvidence(card, to: rows) }

        func decide(_ c: DecisionChoice) { model.decide([.init(thread: t.id, card: card, choice: c)]) }
        var primary: (String, () -> Void)?
        if choices.contains(.pick), !card.options.isEmpty {
            // The recommended option starts picked, so agreeing is one tap.
            let picked = want.picked[card.id] ?? card.options.first(where: \.recommended)?.number
            for o in card.options { rows.addArrangedSubview(option(o, on: o.number == picked) { [weak self] in self?.want.picked[card.id] = o.number }) }
            if let o = card.options.first(where: { $0.number == picked }) {
                let lands = o.label.lowercased().hasPrefix("land")
                primary = (lands ? "Confirm & Land \(t.handle)" : "Confirm choice", { decide(.init(action: .pick, label: o.label, option: o.number)) })
            }
        } else if choices.contains(.approve) || choices.contains(.accept) {
            let action: DecisionCard.Action = choices.contains(.approve) ? .approve : .accept
            let label = card.recommendedChoice?.label ?? (action == .approve ? "Approve" : "Accept")
            primary = ("\(label) \(t.handle)", { decide(.init(action: action, label: label)) })
        }
        for action in [DecisionCard.Action.answer, .send] where choices.contains(action) {
            let field = Make.field("Own answer", font: Face.ui(15))
            field.text = written[card.id] ?? (action == .send ? card.draft : nil)
            field.addAction(UIAction { [weak self] a in self?.written[card.id] = (a.sender as? UITextField)?.text }, for: .editingChanged)
            let box = UIView()
            box.layer.borderWidth = 1
            box.layer.borderColor = Ink.rule.cgColor
            box.add(field)
            field.fill(box, UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 8))
            let send = Make.button("Send", .outlined(Ink.black), radius: 0) { [weak self, weak field] in
                let said = (field?.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                guard !said.isEmpty else { return }
                self?.written[card.id] = nil
                decide(.init(action: action, label: "Answered", text: said))
            }
            send.setContentHuggingPriority(.required, for: .horizontal)
            rows.addArrangedSubview(Make.stack(.horizontal, 8, [box, send]))
        }
        if let (title, act) = primary { rows.addArrangedSubview(Make.button(title, .filled, radius: 0, act)) }
        let lesser = [(DecisionCard.Action.discard, "Discard"), (.defer, "Later"), (.dismiss, "Dismiss")].filter { choices.contains($0.0) }
        if !lesser.isEmpty {
            let row = Make.stack(.horizontal, 8, lesser.map { a, title in Make.button(title, .outlined(Ink.muted), radius: 0) { decide(.init(action: a, label: title)) } })
            row.distribution = .fillEqually
            rows.addArrangedSubview(row)
        }

        let box = UIView()
        box.backgroundColor = Ink.card
        box.layer.borderWidth = 1
        box.layer.borderColor = Ink.rule.cgColor
        let bar = Make.rule(Ink.black, 3)
        box.add(rows, bar)
        rows.fill(box, UIEdgeInsets(top: 18, left: 16, bottom: 18, right: 16))
        NSLayoutConstraint.activate([
            bar.topAnchor.constraint(equalTo: box.topAnchor), bar.leadingAnchor.constraint(equalTo: box.leadingAnchor),
            bar.trailingAnchor.constraint(equalTo: box.trailingAnchor),
        ])
        return box
    }

    private func addEvidence(_ card: DecisionCard, to rows: UIStackView) {
        let open = want.open.contains(card.id)
        let more = Make.button("Details and evidence", icon: open ? "chevron.up" : "chevron.down", .plain(Ink.teal)) { [weak self] in
            self?.want.open.formSymmetricDifference([card.id])
        }
        more.contentHorizontalAlignment = .leading
        more.accessibilityValue = open ? "shown" : "hidden"
        for v in [Make.rule(), more] { rows.addArrangedSubview(v) }
        if open {
            if !card.details.isEmpty { rows.addArrangedSubview(prose(Editorial.markdown(card.details, size: 15))) }
            if !card.evidence.isEmpty { rows.addArrangedSubview(prose(NSAttributedString(string: card.evidence, attributes: [.font: Face.mono(12.5), .foregroundColor: Ink.ink]))) }
        }
        rows.addArrangedSubview(Make.rule())
    }

    private func option(_ o: DecisionOption, on: Bool, _ pick: @escaping () -> Void) -> UIView {
        var c = UIButton.Configuration.plain()
        c.attributedTitle = AttributedString(o.label, attributes: AttributeContainer([.font: Face.ui(15, .medium), .foregroundColor: Ink.black]))
        if o.recommended { c.attributedSubtitle = AttributedString("Recommended", attributes: AttributeContainer([.font: Face.ui(12, .semibold), .foregroundColor: Ink.tealDark])) }
        c.image = UIImage(systemName: on ? "largecircle.fill.circle" : "circle")
        c.baseForegroundColor = on ? Ink.teal : Ink.muted
        c.imagePadding = 10
        c.titleAlignment = .leading
        c.contentInsets = .init(top: 12, leading: 12, bottom: 12, trailing: 12)
        c.background.cornerRadius = 0
        c.background.backgroundColor = on ? Ink.wheat : Ink.card
        c.background.strokeColor = on ? Ink.teal : Ink.rule
        c.background.strokeWidth = 1
        let b = UIButton(configuration: c, primaryAction: UIAction { _ in pick() })
        b.contentHorizontalAlignment = .leading
        b.accessibilityTraits = on ? [.button, .selected] : .button
        return b
    }
}
#endif
