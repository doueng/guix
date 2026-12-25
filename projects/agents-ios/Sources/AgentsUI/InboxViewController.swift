#if canImport(UIKit)
import AgentsCore
import UIKit

/// Everything that waits for the person, ranked. The rows come from the mapped snapshot, so the first
/// frame already has them and nothing fades in.
final class InboxViewController: UIViewController, DockPage, UITableViewDataSource, UITableViewDelegate {
    private enum Row {
        case batch(DecisionBatch)
        case thread(InboxThread, quiet: Bool)
        case followup(Followup)
        case vent(Vent)
        case empty(String)
    }

    private let model: AppModel
    private let latency = Make.label("", Face.mono(12.5), Ink.teal)
    private let strip = FilterStrip()
    private let table = UITableView(frame: .zero, style: .plain)
    private var filter = DecisionInbox.Filter.needsYou
    private var rows: [Row] = []

    init(model: AppModel) {
        self.model = model
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    var orb: (icon: String, label: String, act: () -> Void)? { ("square.and.pencil", "Say something to the router", { [weak self] in self?.compose() }) }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Ink.paper
        let masthead = Make.label("Agents", Face.serif(28), Ink.black)
        masthead.accessibilityTraits = .header
        let head = Make.stack(.horizontal, 6, align: .lastBaseline, [masthead, Make.gap(), latency])
        let line = Make.rule()
        view.add(head, strip, line, table)
        strip.onPick = { [weak self] i in
            self?.filter = DecisionInbox.Filter(rawValue: i) ?? .needsYou
            self?.reload()
            self?.table.setContentOffset(.zero, animated: false)
        }
        table.dataSource = self
        table.delegate = self
        table.backgroundColor = .clear
        table.separatorStyle = .none
        table.rowHeight = UITableView.automaticDimension
        table.estimatedRowHeight = 92
        table.showsVerticalScrollIndicator = false
        table.register(ThreadCell.self, forCellReuseIdentifier: "thread")
        table.register(BatchCell.self, forCellReuseIdentifier: "batch")
        table.register(UITableViewCell.self, forCellReuseIdentifier: "empty")
        let safe = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            head.topAnchor.constraint(equalTo: safe.topAnchor, constant: 8),
            head.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 20),
            head.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -20),
            strip.topAnchor.constraint(equalTo: head.bottomAnchor, constant: 8),
            strip.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            strip.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            line.topAnchor.constraint(equalTo: strip.bottomAnchor),
            line.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            line.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            table.topAnchor.constraint(equalTo: line.bottomAnchor),
            table.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            table.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            table.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        // Docs has no tab of its own; it lies to the left of the inbox.
        let docs = UISwipeGestureRecognizer(target: self, action: #selector(openDocs))
        docs.direction = .right
        head.addGestureRecognizer(docs)
        strip.addGestureRecognizer({
            let g = UISwipeGestureRecognizer(target: self, action: #selector(openDocs))
            g.direction = .right
            return g
        }())
        model.listen(self) { [weak self] change in
            switch change {
            case .inbox: self?.reload()
            case .link: self?.showLink()
            default: break
            }
        }
        reload()
        showLink()
    }

    @objc private func openDocs() { navigationController?.pushViewController(DocsViewController(model: model), animated: true) }

    private func compose() {
        present(
            SaySheet("Say to the router", action: "Send") { [weak self] text in
                self?.model.json(.say(text, cmdID: AppModel.uuid())) { result in
                    if case .failure(let r) = result { self?.complain(r.message) }
                }
            }, animated: false)
    }

    private func showLink() {
        latency.text = model.isConnected ? "● " + (model.roundTrip.map { "\(Int(($0 * 1000).rounded()))ms" } ?? "") : "○ offline"
        latency.textColor = model.isConnected ? Ink.teal : Ink.muted
    }

    private func reload() {
        let page = model.inbox.page(filter)
        switch filter {
        case .backlog: rows = model.inbox.followups.map(Row.followup)
        case .vents: rows = model.inbox.vents.filter { $0.status == "open" }.map(Row.vent)
        default:
            rows = page.batches.map(Row.batch) + page.threads.map { .thread($0, quiet: $0.working) }
                + page.working.map { .thread($0, quiet: true) }
        }
        if rows.isEmpty { rows = [.empty(filter == .needsYou ? "Nothing needs you" : "Nothing here")] }
        strip.show(DecisionInbox.Filter.allCases.map { ($0.title, $0 == .needsYou || $0 == .vents ? model.inbox.count($0) : 0) }, picked: filter.rawValue)
        table.reloadData()
    }

    // MARK: rows

    func tableView(_ t: UITableView, numberOfRowsInSection section: Int) -> Int { rows.count }

    func tableView(_ t: UITableView, cellForRowAt at: IndexPath) -> UITableViewCell {
        switch rows[at.row] {
        case .batch(let b):
            let cell = t.dequeueReusableCell(withIdentifier: "batch", for: at) as! BatchCell
            cell.show(b) { [weak self] in self?.model.decide(b) }
            return cell
        case .thread(let thread, let quiet):
            let cell = t.dequeueReusableCell(withIdentifier: "thread", for: at) as! ThreadCell
            let refused = model.inbox.queue.refused[thread.id]
            cell.show(
                id: thread.handle, title: thread.title, preview: quiet ? "" : refused ?? thread.liveCards.first?.text ?? thread.preview,
                right: quiet ? "Working" : Time.age(Date().timeIntervalSince1970 * 1000 - thread.updatedMs),
                mark: quiet ? .working : thread.needsYou || refused != nil ? .needsYou : thread.unread ? .unread : .none)
            return cell
        case .followup(let f):
            let cell = t.dequeueReusableCell(withIdentifier: "thread", for: at) as! ThreadCell
            cell.show(id: f.thread.isEmpty ? f.id : f.thread, title: f.title, preview: f.why, right: f.severity, mark: .none)
            return cell
        case .vent(let v):
            let cell = t.dequeueReusableCell(withIdentifier: "thread", for: at) as! ThreadCell
            cell.show(id: v.id, title: v.text, preview: v.area, right: v.count > 1 ? "\(v.count)×" : "", mark: .none)
            return cell
        case .empty(let text):
            let cell = t.dequeueReusableCell(withIdentifier: "empty", for: at)
            var c = cell.defaultContentConfiguration()
            c.text = text
            c.textProperties.font = Face.serif(17.5)
            c.textProperties.color = Ink.muted
            c.directionalLayoutMargins = .init(top: 28, leading: 20, bottom: 28, trailing: 20)
            cell.contentConfiguration = c
            cell.backgroundColor = .clear
            cell.selectionStyle = .none
            return cell
        }
    }

    func tableView(_ t: UITableView, didSelectRowAt at: IndexPath) {
        t.deselectRow(at: at, animated: false)
        switch rows[at.row] {
        case .thread(let thread, _): push(thread.id)
        case .followup(let f): if !f.thread.isEmpty { push(f.thread) }
        default: break
        }
    }

    private func push(_ id: String) {
        navigationController?.pushViewController(ThreadViewController(model: model, id: id), animated: true)
    }

    func tableView(_ t: UITableView, leadingSwipeActionsConfigurationForRowAt at: IndexPath) -> UISwipeActionsConfiguration? {
        guard case .thread(let thread, _) = rows[at.row] else { return nil }
        return swipe([("Read", Ink.teal, { $0.send(.mark(thread.id, .read, cmdID: AppModel.uuid())) })])
    }

    func tableView(_ t: UITableView, trailingSwipeActionsConfigurationForRowAt at: IndexPath) -> UISwipeActionsConfiguration? {
        switch rows[at.row] {
        case .thread(let thread, _):
            var actions: [(String, UIColor, (AppModel) -> Void)] = [
                ("Archive", Ink.muted, { $0.send(.mark(thread.id, .archive, cmdID: AppModel.uuid())) })
            ]
            if let card = thread.liveCards.first, let choice = card.recommendedChoice {
                actions.insert((choice.label, Ink.teal, { $0.decide([.init(thread: thread.id, card: card, choice: choice)]) }), at: 0)
            }
            // A full swipe may not decide anything: it is too easy to do by accident.
            return swipe(actions)
        case .followup(let f):
            return swipe([
                ("Start", Ink.teal, { $0.send(.followup(f.id, .accept, cmdID: AppModel.uuid())) }),
                ("Later", Ink.muted, { $0.send(.followup(f.id, .defer, cmdID: AppModel.uuid())) }),
                ("Dismiss", Ink.claret, { $0.send(.followup(f.id, .dismiss, cmdID: AppModel.uuid())) }),
            ])
        case .vent(let v):
            return swipe([
                ("Follow up", Ink.teal, { $0.send(.vent(v.id, .followup, cmdID: AppModel.uuid())) }),
                ("Close", Ink.muted, { $0.send(.vent(v.id, .close, cmdID: AppModel.uuid())) }),
            ])
        default: return nil
        }
    }

    private func swipe(_ actions: [(String, UIColor, (AppModel) -> Void)]) -> UISwipeActionsConfiguration {
        let c = UISwipeActionsConfiguration(
            actions: actions.map { title, color, act in
                let a = UIContextualAction(style: .normal, title: title) { [model] _, _, done in
                    act(model)
                    done(true)
                }
                a.backgroundColor = color
                return a
            })
        c.performsFirstActionWithFullSwipe = false
        return c
    }

    func tableView(_ t: UITableView, contextMenuConfigurationForRowAt at: IndexPath, point: CGPoint) -> UIContextMenuConfiguration? {
        guard case .thread(let thread, _) = rows[at.row] else { return nil }
        let copy = UIAction(title: "Copy \(thread.handle)", image: UIImage(systemName: "doc.on.doc")) { _ in
            UIPasteboard.general.string = thread.handle
        }
        return UIContextMenuConfiguration(
            previewProvider: { [model] in ThreadViewController(model: model, id: thread.id) }, actionProvider: { _ in UIMenu(children: [copy]) })
    }
}

extension UIViewController {
    func complain(_ message: String) {
        let sheet = GlassSheet()
        sheet.loadViewIfNeeded()
        sheet.title("That did not go through")
        sheet.stack.addArrangedSubview(Make.label(message, Face.ui(15), Ink.ink, lines: 0))
        sheet.buttons([Make.button("OK", .filled) { [weak sheet] in sheet?.close() }])
        present(sheet, animated: false)
    }
}

/// Text tabs with a claret line under the picked one.
final class FilterStrip: UIScrollView {
    var onPick: ((Int) -> Void)?
    private let row = Make.stack(.horizontal, 0)
    private var titles: [String] = []

    override init(frame: CGRect) {
        super.init(frame: frame)
        showsHorizontalScrollIndicator = false
        add(row)
        NSLayoutConstraint.activate([
            row.topAnchor.constraint(equalTo: contentLayoutGuide.topAnchor),
            row.bottomAnchor.constraint(equalTo: contentLayoutGuide.bottomAnchor),
            row.leadingAnchor.constraint(equalTo: contentLayoutGuide.leadingAnchor, constant: 12),
            row.trailingAnchor.constraint(equalTo: contentLayoutGuide.trailingAnchor, constant: -12),
            row.heightAnchor.constraint(equalTo: frameLayoutGuide.heightAnchor),
            heightAnchor.constraint(equalToConstant: 46),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ items: [(title: String, count: Int)], picked: Int) {
        let now = items.map { "\($0.title)\($0.count)" } + ["\(picked)"]
        guard now != titles else { return }
        titles = now
        row.arrangedSubviews.forEach { $0.removeFromSuperview() }
        for (i, item) in items.enumerated() {
            let on = i == picked
            let text = NSMutableAttributedString(
                string: item.title, attributes: [.font: Face.ui(14, on ? .semibold : .regular), .foregroundColor: on ? Ink.black : Ink.muted])
            if item.count > 0 {
                text.append(NSAttributedString(
                    string: " (\(item.count))", attributes: [.font: Face.mono(12), .foregroundColor: on ? Ink.ink : Ink.muted]))
            }
            let b = UIButton(type: .custom, primaryAction: UIAction { [weak self] _ in self?.onPick?(i) })
            b.setAttributedTitle(text, for: .normal)
            b.accessibilityTraits = on ? [.button, .selected] : .button
            let line = UIView()
            line.backgroundColor = on ? Ink.claret : .clear
            line.isUserInteractionEnabled = false
            b.add(line)
            guard let label = b.titleLabel else { continue }
            label.translatesAutoresizingMaskIntoConstraints = false
            NSLayoutConstraint.activate([
                label.leadingAnchor.constraint(equalTo: b.leadingAnchor, constant: 8),
                label.trailingAnchor.constraint(equalTo: b.trailingAnchor, constant: -8),
                label.centerYAnchor.constraint(equalTo: b.centerYAnchor),
                line.leadingAnchor.constraint(equalTo: label.leadingAnchor),
                line.trailingAnchor.constraint(equalTo: label.trailingAnchor),
                line.bottomAnchor.constraint(equalTo: b.bottomAnchor),
                line.heightAnchor.constraint(equalToConstant: 2),
            ])
            row.addArrangedSubview(b)
        }
    }
}

final class ThreadCell: UITableViewCell {
    enum Mark { case needsYou, unread, working, none }

    private let dot = UIView().sized(width: 8, height: 8)
    private let handle = Make.label("", Face.mono(12.5, bold: true), Ink.muted)
    private let right = Make.label("", Face.mono(12), Ink.muted)
    private let title = Make.label("", Face.serif(17.5), Ink.black, lines: 2)
    private let preview = Make.label("", Face.ui(14), Ink.muted, lines: 2)

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        selectionStyle = .none
        dot.layer.cornerRadius = 4
        let top = Make.stack(.horizontal, 8, align: .firstBaseline, [handle, Make.gap(), right])
        let body = Make.stack(.vertical, 3, [top, title, preview])
        let line = Make.rule()
        contentView.add(dot, body, line)
        NSLayoutConstraint.activate([
            dot.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 20),
            dot.centerYAnchor.constraint(equalTo: handle.centerYAnchor),
            body.leadingAnchor.constraint(equalTo: dot.trailingAnchor, constant: 12),
            body.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -20),
            body.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 14),
            body.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -14),
            line.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 20),
            line.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -20),
            line.bottomAnchor.constraint(equalTo: contentView.bottomAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(id: String, title text: String, preview: String, right: String, mark: Mark) {
        handle.text = id
        handle.textColor = mark == .unread ? Ink.claret : Ink.muted
        title.text = text
        title.textColor = mark == .working ? Ink.muted : Ink.black
        self.preview.text = preview
        self.preview.isHidden = preview.isEmpty
        self.right.text = right
        dot.isHidden = mark == .none || mark == .unread
        dot.backgroundColor = mark == .needsYou ? Ink.claret : .clear
        dot.layer.borderWidth = mark == .working ? 1.5 : 0
        dot.layer.borderColor = Ink.muted.cgColor
        backgroundColor = mark == .working ? Ink.wheat.withAlphaComponent(0.45) : Ink.paper
        accessibilityLabel = [mark == .needsYou ? "Needs you" : nil, id, text, preview, right].compactMap { $0 }.joined(separator: ", ")
        isAccessibilityElement = true
        accessibilityTraits = .button
    }
}

/// "3 threads ready to land", with what they are and one button.
final class BatchCell: UITableViewCell {
    private let holder = UIView()

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        selectionStyle = .none
        backgroundColor = .clear
        holder.backgroundColor = Ink.card
        holder.layer.cornerRadius = 12
        holder.layer.cornerCurve = .continuous
        holder.layer.borderColor = Ink.rule.cgColor
        holder.layer.borderWidth = 1
        contentView.add(holder)
        holder.fill(contentView, UIEdgeInsets(top: 16, left: 20, bottom: 14, right: 20))
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ batch: DecisionBatch, approve: @escaping () -> Void) {
        holder.subviews.forEach { $0.removeFromSuperview() }
        let ids = batch.items.map(\.thread).joined(separator: "  ")
        let stack = Make.stack(
            .vertical, 10,
            [
                Make.label(batch.title, Face.serif(18, .semibold), Ink.black, lines: 2), Make.label(ids, Face.mono(12.5), Ink.muted, lines: 2),
                Make.button(batch.button, .filled, approve),
            ])
        holder.add(stack)
        stack.fill(holder, UIEdgeInsets(top: 16, left: 16, bottom: 16, right: 16))
    }
}
#endif
