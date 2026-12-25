#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import UIKit

/// A repo's changes on a drawn rail, the files of the picked one, and every command shown before it runs.
final class JjViewController: UIViewController, DockPage, UITableViewDataSource, UITableViewDelegate, UITextFieldDelegate {
    private enum Item {
        case change(JjRow)
        case file(path: String, status: String, added: Int, removed: Int, open: Bool)
        case line(DiffLine, CodeLanguage)
        case note(String)
        case more
    }

    private struct File { var path: String, status: String, added: Int, removed: Int }

    private static let pageStep = 60
    private static let trunkAndMine = "mutable() | trunk()"

    private let model: AppModel
    private var repos: [String] = []
    private var repo = "" { didSet { showRepo() } }
    private var revset = JjViewController.trunkAndMine
    private var log: [JjRow] = []
    private var hasMore = false
    private var problem: String?
    private var picked: String?
    private var files: [File]?
    private var open: String?
    private var diff: [DiffLine] = []
    private var diffParsed = 0.0
    private var moving: JjRow?
    private var items: [Item] = []
    /// Names the newest question, so an answer that a newer one overtook is dropped.
    private var asked = 0

    private let picker = Make.button("", icon: "chevron.down", .plain(Ink.ink), font: Face.ui(14, .medium), radius: 16) {}
    private let field = Make.field("Revset", font: Face.mono(13))
    private let notice = Make.label("", Face.ui(14, .medium), Ink.claret, lines: 2)
    private let table = UITableView()

    init(model: AppModel) {
        self.model = model
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    var orb: (icon: String, label: String, act: () -> Void)? { ("command", "Commands", { [weak self] in self?.offerCommands() }) }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Ink.paper
        let masthead = Make.label("jj", Face.serif(28, .bold), Ink.black)
        masthead.accessibilityTraits = .header
        picker.configuration?.background.backgroundColor = Ink.wheat
        picker.configuration?.imagePlacement = .trailing
        picker.configuration?.preferredSymbolConfigurationForImage = .init(pointSize: 10, weight: .semibold)
        picker.showsMenuAsPrimaryAction = true
        let ops = Make.button("Ops", .plain(Ink.teal), font: Face.ui(16)) { [weak self] in self?.showOps() }
        let head = Make.stack(.horizontal, 12, align: .center, [masthead, picker, Make.gap(), ops])

        let glass = UIImageView(image: UIImage(systemName: "magnifyingglass"))
        glass.tintColor = Ink.muted
        glass.setContentHuggingPriority(.required, for: .horizontal)
        field.text = revset
        field.returnKeyType = .search
        field.delegate = self
        field.accessibilityLabel = "Revset"
        Make.exactText(field)
        let box = UIView().sized(height: 44)
        box.backgroundColor = Ink.wheat
        box.layer.cornerRadius = 9
        let search = Make.stack(.horizontal, 10, align: .center, [glass, field])
        box.add(search)
        search.fill(box, UIEdgeInsets(top: 0, left: 14, bottom: 0, right: 8))

        notice.isHidden = true
        let top = Make.stack(.vertical, 10, [head, box, notice])
        let rule = Make.rule()
        view.add(top, rule, table)
        table.dataSource = self
        table.delegate = self
        table.backgroundColor = .clear
        table.separatorStyle = .none
        table.rowHeight = UITableView.automaticDimension
        table.estimatedRowHeight = 60
        table.showsVerticalScrollIndicator = false
        table.keyboardDismissMode = .onDrag
        table.register(ChangeCell.self, forCellReuseIdentifier: "change")
        table.register(FileCell.self, forCellReuseIdentifier: "file")
        table.register(DiffCell.self, forCellReuseIdentifier: "line")
        table.register(UITableViewCell.self, forCellReuseIdentifier: "note")
        let pull = UIRefreshControl()
        pull.addAction(UIAction { [weak self] _ in self?.load() }, for: .valueChanged)
        table.refreshControl = pull
        NSLayoutConstraint.activate([
            top.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 8),
            top.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            top.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            rule.topAnchor.constraint(equalTo: top.bottomAnchor, constant: 10),
            rule.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            rule.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            table.topAnchor.constraint(equalTo: rule.bottomAnchor),
            table.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            table.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            table.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        repo = model[setting: "jj-repo"] ?? ""
        model.listen(self) { [weak self] change in
            guard let self, change == .link, model.isConnected, repos.isEmpty else { return }
            loadRepos()
        }
        loadRepos()
    }

    // MARK: loading

    private func loadRepos() {
        model.json(.repos) { [weak self] result in
            guard let self else { return }
            switch result {
            case .failure(let r): fail(r)
            case .success(let j):
                repos = j["repos"].array.map { $0["name"].text }
                if !repos.contains(repo) { repo = j["default"].string ?? repos.first ?? "" } else { showRepo() }
                load()
            }
        }
    }

    private func load(more: Bool = false) {
        guard !repo.isEmpty else { return loadRepos() }
        asked += 1
        let mine = asked, have = log.filter(\.isNode).count
        let limit = more ? Self.pageStep : max(Self.pageStep, min(have, 400))
        model.json(.log(repo, revset: revset, from: more ? have : 0, limit: limit)) { [weak self] result in
            guard let self, mine == asked else { return }
            table.refreshControl?.endRefreshing()
            switch result {
            case .failure(let r): fail(r)
            case .success(let j):
                problem = nil
                let rows = j["rows"].array.map(JjRow.init)
                log = more ? log + rows : rows
                hasMore = j["more"].bool
                build()
            }
        }
    }

    private func fail(_ r: Refusal) {
        table.refreshControl?.endRefreshing()
        problem = r.message
        build()
    }

    private func pick(_ row: JjRow) {
        if let from = moving {
            endMove()
            if from.commit != row.commit { plan("Rebase \(from.short) onto \(name(row))", JjAction(.rebase, rev: from.commit, onto: row.commit)) }
            return
        }
        (files, open, diff) = (nil, nil, [])
        picked = picked == row.commit ? nil : row.commit
        build()
        guard let commit = picked else { return }
        model.json(.change(repo, commit)) { [weak self] result in
            guard let self, picked == commit else { return }
            switch result {
            case .failure(let r): complain(r.message)
            case .success(let j):
                files = j["files"].array.map {
                    File(path: $0["path"].text, status: $0["status"].text, added: $0["added"].int ?? 0, removed: $0["removed"].int ?? 0)
                }
                if let first = files?.first { show(first.path) } else { build() }
            }
        }
    }

    private func show(_ path: String) {
        (open, diff, diffParsed) = (open == path ? nil : path, [], 0)
        build()
        guard open == path, let commit = picked else { return }
        let take = { [weak self] (bytes: [UInt8]) in
            guard let self, picked == commit, open == path else { return }
            diff = DiffLine.parse(String(decoding: bytes, as: UTF8.self))
            build()
        }
        model.ask(.diff(repo, commit, path: path)) { [weak self] soFar in
            // A long diff shows its start early, without being read again for every datagram.
            let now = CACurrentMediaTime()
            guard let self, now - diffParsed > 0.25 else { return }
            diffParsed = now
            take(soFar)
        } done: { [weak self] result in
            switch result {
            case .success(let all): take(all)
            case .failure(let r): self?.complain(r.message)
            }
        }
    }

    // MARK: commands

    private func name(_ row: JjRow) -> String { row.bookmarks.first ?? row.short }

    /// Nothing runs from here: the laptop says what the command would be, and the sheet asks.
    private func plan(_ title: String, _ action: JjAction) {
        let repo = repo
        model.json(.plan(repo, action)) { [weak self] result in
            guard let self else { return }
            switch result {
            case .failure(let r): complain(r.message)
            case .success(let j):
                present(
                    PlanSheet(title, JjPlan(j)) { [weak self] in
                        self?.model.json(.run(repo, action, cmdID: AppModel.uuid())) { result in
                            guard let self else { return }
                            switch result {
                            case .failure(let r): complain(r.message)
                            case .success:
                                Haptics.shared.success()
                                (picked, files, open, diff) = (nil, nil, nil, [])
                                load()
                            }
                        }
                    }, animated: false)
            }
        }
    }

    private func verbs(_ row: JjRow) -> [(title: String, icon: String, act: () -> Void)] {
        let id = row.commit, short = row.short
        var out: [(title: String, icon: String, act: () -> Void)] = [
            ("New on top", "plus", { [weak self] in self?.plan("New change on \(short)", JjAction(.new, rev: id)) })
        ]
        guard !row.immutable else { return out }
        out.append(("Edit", "pencil", { [weak self] in self?.plan("Edit \(short)", JjAction(.edit, rev: id)) }))
        out.append(("Squash into parent", "arrow.down.to.line", { [weak self] in self?.plan("Squash \(short)", JjAction(.squash, rev: id)) }))
        out.append(("Rebase onto…", "arrow.triangle.swap", { [weak self] in self?.beginMove(row) }))
        out.append(("Abandon", "trash", { [weak self] in self?.plan("Abandon \(short)", JjAction(.abandon, rev: id)) }))
        return out
    }

    private func beginMove(_ row: JjRow) {
        moving = row
        notice.text = "Tap the change to put \(row.short) on, or tap here to stop"
        notice.isHidden = false
        notice.isUserInteractionEnabled = true
        if notice.gestureRecognizers?.isEmpty ?? true {
            notice.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(endMove)))
        }
    }

    @objc private func endMove() {
        moving = nil
        notice.isHidden = true
    }

    private func offerCommands() {
        let row = log.first { $0.isNode && $0.commit == picked } ?? log.first(where: \.current)
        let sheet = GlassSheet()
        sheet.loadViewIfNeeded()
        sheet.title(row.map { $0.title.isEmpty ? $0.short : $0.title } ?? "jj", done: true)
        let undo = (title: "Undo the last operation", icon: "arrow.uturn.backward", act: { [weak self] in
            self?.plan("Undo the last operation", JjAction(.undo)) ?? ()
        })
        for v in (row.map(verbs) ?? []) + [undo] {
            let b = Make.button(v.title, icon: v.icon, .plain(v.title == "Abandon" ? Ink.claret : Ink.ink), font: Face.ui(16)) { [weak sheet] in
                sheet?.close(v.act)
            }
            b.contentHorizontalAlignment = .leading
            sheet.stack.addArrangedSubview(b)
        }
        present(sheet, animated: false)
    }

    private func showOps() {
        model.json(.oplog(repo)) { [weak self] result in
            guard let self else { return }
            switch result {
            case .failure(let r): complain(r.message)
            case .success(let j):
                let sheet = GlassSheet()
                sheet.loadViewIfNeeded()
                sheet.title("Operations", done: true)
                let now = Date().timeIntervalSince1970 * 1000
                for op in j["ops"].array.prefix(8) {
                    let what = Make.label(op["description"].text, Face.serif(16), Ink.ink, lines: 2)
                    let when = Make.label(Time.age(now - Time.ms(op["time"])), Face.mono(12), Ink.muted)
                    when.setContentCompressionResistancePriority(.required, for: .horizontal)
                    sheet.stack.addArrangedSubview(Make.stack(.horizontal, 10, align: .firstBaseline, [what, Make.gap(), when]))
                }
                sheet.buttons([
                    Make.button("Undo last", .outlined(Ink.claret)) { [weak self, weak sheet] in
                        sheet?.close { self?.plan("Undo the last operation", JjAction(.undo)) }
                    }
                ])
                present(sheet, animated: false)
            }
        }
    }

    // MARK: rows

    private func showRepo() {
        picker.configuration?.attributedTitle = AttributedString(repo, attributes: AttributeContainer([.font: Face.ui(14, .medium)]))
        picker.accessibilityLabel = "Repository \(repo)"
        picker.menu = UIMenu(
            children: repos.map { r in
                UIAction(title: r, state: r == repo ? .on : .off) { [weak self] _ in
                    guard let self, r != repo else { return }
                    model[setting: "jj-repo"] = r
                    (log, picked, files, open, diff) = ([], nil, nil, nil, [])
                    endMove()
                    repo = r
                    build()
                    load()
                }
            })
    }

    private func build() {
        var out: [Item] = problem.map { [.note($0)] } ?? []
        for row in log {
            out.append(.change(row))
            guard row.isNode, row.commit == picked else { continue }
            guard let files else {
                out.append(.note("Reading the change"))
                continue
            }
            if files.isEmpty { out.append(.note("No files changed")) }
            for f in files {
                out.append(.file(path: f.path, status: f.status, added: f.added, removed: f.removed, open: f.path == open))
                guard f.path == open else { continue }
                let language = CodeLanguage(path: f.path)
                out += diff.map { .line($0, language) }
            }
        }
        if hasMore { out.append(.more) }
        if out.isEmpty { out = [.note("No changes match")] }
        items = out
        table.reloadData()
    }

    func tableView(_ t: UITableView, numberOfRowsInSection section: Int) -> Int { items.count }

    func tableView(_ t: UITableView, cellForRowAt at: IndexPath) -> UITableViewCell {
        switch items[at.row] {
        case .change(let row):
            let cell = t.dequeueReusableCell(withIdentifier: "change", for: at) as! ChangeCell
            cell.show(row, picked: row.isNode && row.commit == picked)
            return cell
        case .file(let path, let status, let added, let removed, let open):
            let cell = t.dequeueReusableCell(withIdentifier: "file", for: at) as! FileCell
            cell.show(path: path, status: status, added: added, removed: removed, open: open)
            return cell
        case .line(let line, let language):
            let cell = t.dequeueReusableCell(withIdentifier: "line", for: at) as! DiffCell
            cell.show(line, language)
            return cell
        case .note(let text): return note(t, at, text, Ink.muted)
        case .more: return note(t, at, "Older changes", Ink.teal)
        }
    }

    private func note(_ t: UITableView, _ at: IndexPath, _ text: String, _ color: UIColor) -> UITableViewCell {
        let cell = t.dequeueReusableCell(withIdentifier: "note", for: at)
        var c = cell.defaultContentConfiguration()
        c.text = text
        c.textProperties.font = Face.serif(16)
        c.textProperties.color = color
        cell.contentConfiguration = c
        cell.backgroundColor = .clear
        cell.selectionStyle = .none
        return cell
    }

    func tableView(_ t: UITableView, didSelectRowAt at: IndexPath) {
        switch items[at.row] {
        case .change(let row): if row.isNode { pick(row) }
        case .file(let path, _, _, _, _): show(path)
        case .more: load(more: true)
        default: break
        }
    }

    func tableView(_ t: UITableView, trailingSwipeActionsConfigurationForRowAt at: IndexPath) -> UISwipeActionsConfiguration? {
        guard case .change(let row) = items[at.row], row.isNode, !row.immutable else { return nil }
        let actions = [("Abandon", JjAction.Op.abandon, Ink.claret), ("Squash", .squash, Ink.teal), ("Edit", .edit, Ink.muted)].map { title, op, color in
            let a = UIContextualAction(style: .normal, title: title) { [weak self] _, _, done in
                self?.plan("\(title) \(row.short)", JjAction(op, rev: row.commit))
                done(true)
            }
            a.backgroundColor = color
            return a
        }
        let c = UISwipeActionsConfiguration(actions: actions)
        c.performsFirstActionWithFullSwipe = false
        return c
    }

    func tableView(_ t: UITableView, contextMenuConfigurationForRowAt at: IndexPath, point: CGPoint) -> UIContextMenuConfiguration? {
        guard case .change(let row) = items[at.row], row.isNode else { return nil }
        let actions = verbs(row).map { v in UIAction(title: v.title, image: UIImage(systemName: v.icon)) { _ in v.act() } }
        return UIContextMenuConfiguration(identifier: nil, previewProvider: nil) { _ in UIMenu(children: actions) }
    }

    func textFieldShouldReturn(_ f: UITextField) -> Bool {
        f.resignFirstResponder()
        let typed = f.text?.trimmingCharacters(in: .whitespaces) ?? ""
        revset = typed.isEmpty ? Self.trunkAndMine : typed
        f.text = revset
        (log, picked) = ([], nil)
        load()
        return true
    }
}

/// The exact command, its warnings, and a button that runs it.
final class PlanSheet: GlassSheet {
    private let heading: String
    private let plan: JjPlan
    private let run: () -> Void

    init(_ heading: String, _ plan: JjPlan, run: @escaping () -> Void) {
        self.heading = heading
        self.plan = plan
        self.run = run
        super.init()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        title(heading)
        let command = Make.label(plan.commandLine, Face.mono(13.5), Ink.ink, lines: 0)
        command.lineBreakMode = .byCharWrapping
        stack.addArrangedSubview(boxed(command, Ink.ivory))
        for w in plan.warnings { stack.addArrangedSubview(boxed(Make.label(w, Face.ui(14), Ink.ink, lines: 0), Ink.wheat)) }
        if let refused = plan.refused {
            stack.addArrangedSubview(boxed(Make.label(refused, Face.ui(14, .medium), Ink.claret, lines: 0), Ink.wheat))
            buttons([Make.button("OK", .filled) { [weak self] in self?.close() }])
        } else {
            let verb = plan.argv.dropFirst().first ?? "command"
            buttons([
                Make.button("Cancel", .outlined(Ink.teal)) { [weak self] in self?.close() },
                Make.button("Run \(verb)", .filled) { [weak self] in
                    guard let self else { return }
                    close(run)
                },
            ])
        }
    }

    private func boxed(_ v: UIView, _ color: UIColor) -> UIView {
        let box = UIView()
        box.backgroundColor = color
        box.layer.cornerRadius = 10
        box.add(v)
        v.fill(box, UIEdgeInsets(top: 12, left: 12, bottom: 12, right: 12))
        return box
    }
}

/// One row's piece of the history rail. Strokes run to the row's edges, so rows join without a gap.
final class RailView: UIView {
    static let column: CGFloat = 15
    static let nodeY: CGFloat = 22

    private var graph: [GraphCell] = []
    private var below: [GraphCell] = []
    private var hasNode = true

    override init(frame: CGRect) {
        super.init(frame: frame)
        isOpaque = false
        contentMode = .redraw
        isAccessibilityElement = false
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ row: JjRow) {
        (graph, below, hasNode) = (row.graph, row.below, row.isNode)
        setNeedsDisplay()
    }

    static func width(_ row: JjRow) -> CGFloat {
        CGFloat((row.graph + row.below).map(\.column).max() ?? 0) * column + 24
    }

    private func x(_ column: Int) -> CGFloat { 13 + CGFloat(column) * Self.column }

    override func draw(_ rect: CGRect) {
        guard let c = UIGraphicsGetCurrentContext() else { return }
        c.setLineWidth(1.5)
        c.setStrokeColor(Ink.black.cgColor)
        // Text under a change makes its row taller, so the second graph line takes all the height left.
        let split = below.isEmpty ? bounds.height : hasNode ? min(bounds.height, Self.nodeY * 2) : bounds.height / 2
        strokes(graph, top: 0, center: hasNode ? Self.nodeY : split / 2, bottom: split, in: c)
        if !below.isEmpty { strokes(below, top: split, center: (split + bounds.height) / 2, bottom: bounds.height, in: c) }
        for g in graph { if let n = g.node { draw(n, at: CGPoint(x: x(g.column), y: Self.nodeY), in: c) } }
    }

    private func strokes(_ cells: [GraphCell], top: CGFloat, center y: CGFloat, bottom: CGFloat, in c: CGContext) {
        let half = Self.column / 2
        for g in cells {
            let x = x(g.column), e = g.edges
            c.setLineDash(phase: 0, lengths: g.elided ? [2, 3] : [])
            let sides = [(GraphCell.Edges.left, x - half), (.right, x + half)].filter { e.contains($0.0) }
            let ends = [(GraphCell.Edges.up, top), (.down, bottom)].filter { e.contains($0.0) }
            if ends.count == 1, sides.count == 1, g.node == nil {
                // A corner is one curve, with its bend where the two strokes would meet.
                c.move(to: CGPoint(x: x, y: ends[0].1))
                c.addQuadCurve(to: CGPoint(x: sides[0].1, y: y), control: CGPoint(x: x, y: y))
            } else {
                for (_, end) in ends {
                    c.move(to: CGPoint(x: x, y: y))
                    c.addLine(to: CGPoint(x: x, y: end))
                }
                for (_, side) in sides {
                    c.move(to: CGPoint(x: x, y: y))
                    c.addLine(to: CGPoint(x: side, y: y))
                }
            }
            c.strokePath()
        }
        c.setLineDash(phase: 0, lengths: [])
    }

    private func draw(_ node: GraphCell.Node, at p: CGPoint, in c: CGContext) {
        let r: CGFloat = node == .workingCopy ? 5.5 : 4.5
        let ring = CGRect(x: p.x - r, y: p.y - r, width: 2 * r, height: 2 * r)
        c.setFillColor((node == .immutable ? Ink.teal : node == .conflict ? Ink.deleted : node == .workingCopy ? Ink.claret : Ink.paper).cgColor)
        c.fillEllipse(in: ring)
        guard node == .plain || node == .hidden else { return }
        c.setStrokeColor((node == .hidden ? Ink.muted : Ink.black).cgColor)
        c.strokeEllipse(in: ring)
        c.setStrokeColor(Ink.black.cgColor)
    }
}

final class ChangeCell: UITableViewCell {
    private let rail = RailView()
    private let id = Make.label("", Face.mono(13), Ink.muted)
    private let badges = Make.stack(.horizontal, 5, align: .center)
    private let age = Make.label("", Face.ui(12), Ink.muted)
    private let name = Make.label("", Face.serif(16.5), Ink.black, lines: 2)
    private let text = Make.stack(.vertical, 3)
    private let rule = Make.rule()
    private var railWidth: NSLayoutConstraint?

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        selectionStyle = .none
        id.setContentCompressionResistancePriority(.required, for: .horizontal)
        age.setContentCompressionResistancePriority(.required, for: .horizontal)
        text.addArrangedSubview(Make.stack(.horizontal, 7, align: .center, [id, badges, Make.gap(), age]))
        text.addArrangedSubview(name)
        contentView.add(rail, text, rule)
        let w = rail.widthAnchor.constraint(equalToConstant: 24)
        railWidth = w
        // A row that only carries the rail on has no text to give it a height.
        let least = contentView.heightAnchor.constraint(greaterThanOrEqualToConstant: 16)
        let end = text.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -10)
        end.priority = .init(999)
        NSLayoutConstraint.activate([
            w, least, end,
            rail.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 4),
            rail.topAnchor.constraint(equalTo: contentView.topAnchor),
            rail.bottomAnchor.constraint(equalTo: contentView.bottomAnchor),
            text.leadingAnchor.constraint(equalTo: rail.trailingAnchor, constant: 8),
            text.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -14),
            text.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 12),
            rule.leadingAnchor.constraint(equalTo: text.leadingAnchor),
            rule.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            rule.bottomAnchor.constraint(equalTo: contentView.bottomAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ row: JjRow, picked: Bool) {
        rail.show(row)
        railWidth?.constant = RailView.width(row)
        text.isHidden = !row.isNode
        rule.isHidden = !row.isNode
        backgroundColor = picked ? Ink.wheat : .clear
        accessibilityTraits = picked ? [.button, .selected] : .button
        isAccessibilityElement = row.isNode
        badges.arrangedSubviews.forEach { $0.removeFromSuperview() }
        guard row.isNode else { return }
        let s = NSMutableAttributedString(string: row.short, attributes: [.font: Face.mono(13, bold: true), .foregroundColor: Ink.claret])
        s.append(NSAttributedString(string: row.rest, attributes: [.font: Face.mono(13), .foregroundColor: Ink.muted]))
        id.attributedText = s
        for b in row.bookmarks.prefix(2) { badges.addArrangedSubview(Badge(b, Ink.teal, filled: false)) }
        for t in row.threads.prefix(1) { badges.addArrangedSubview(Badge(t, Ink.claret, filled: true)) }
        if row.conflict { badges.addArrangedSubview(Badge("conflict", Ink.deleted, filled: false)) }
        let title = row.title.isEmpty ? (row.empty ? "(empty, no description)" : "(no description)") : row.title
        name.text = title
        let font = Face.serif(16.5, row.current ? .semibold : .regular)
        name.font = row.title.isEmpty ? font.fontDescriptor.withSymbolicTraits(.traitItalic).map { UIFont(descriptor: $0, size: 0) } ?? font : font
        name.textColor = row.title.isEmpty ? Ink.muted : Ink.black
        age.text = Time.age(Date().timeIntervalSince1970 * 1000 - row.time)
        accessibilityLabel = ([title, row.short, age.text ?? ""] + row.bookmarks + row.threads + (row.conflict ? ["conflict"] : [])).joined(separator: ", ")
    }
}

/// A bookmark or thread name in a small round-ended box.
final class Badge: UIView {
    init(_ text: String, _ color: UIColor, filled: Bool) {
        super.init(frame: .zero)
        let l = Make.label(text, Face.mono(11, bold: filled), filled ? .white : color)
        add(l)
        l.fill(self, UIEdgeInsets(top: 2, left: 6, bottom: 2, right: 6))
        layer.cornerRadius = filled ? 4 : 9
        backgroundColor = filled ? color : .clear
        layer.borderWidth = filled ? 0 : 1
        layer.borderColor = color.cgColor
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }
}

final class FileCell: UITableViewCell {
    private let line = Make.label("", Face.mono(13), Ink.ink, lines: 0)
    private let counts = Make.label("", Face.mono(12.5, bold: true))

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        backgroundColor = Ink.card
        selectionStyle = .none
        line.lineBreakMode = .byCharWrapping
        counts.setContentCompressionResistancePriority(.required, for: .horizontal)
        let row = Make.stack(.horizontal, 10, align: .firstBaseline, [line, Make.gap(), counts])
        let top = Make.rule()
        contentView.add(row, top)
        row.fill(contentView, UIEdgeInsets(top: 13, left: 16, bottom: 13, right: 16))
        NSLayoutConstraint.activate([
            top.topAnchor.constraint(equalTo: contentView.topAnchor),
            top.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            top.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(path: String, status: String, added: Int, removed: Int, open: Bool) {
        let s = NSMutableAttributedString(
            string: (status.first.map { String($0).uppercased() } ?? "M") + " ", attributes: [.font: Face.mono(13, bold: true), .foregroundColor: Ink.teal])
        s.append(NSAttributedString(string: path, attributes: [.font: Face.mono(13), .foregroundColor: Ink.ink]))
        line.attributedText = s
        let n = NSMutableAttributedString(string: "+\(added)", attributes: [.foregroundColor: Ink.added])
        n.append(NSAttributedString(string: " -\(removed)", attributes: [.foregroundColor: Ink.deleted]))
        counts.attributedText = n
        accessibilityLabel = "\(path), \(added) added, \(removed) removed"
        accessibilityTraits = open ? [.button, .selected] : .button
    }
}

final class DiffCell: UITableViewCell {
    private let number = Make.label("", Face.mono(11), Ink.muted)
    private let code = Make.label("", Face.mono(12), Ink.ink, lines: 0)
    private let gutter = UIView()

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        selectionStyle = .none
        gutter.backgroundColor = Ink.wheat
        number.textAlignment = .right
        code.lineBreakMode = .byCharWrapping
        contentView.add(gutter, number, code)
        code.fill(contentView, UIEdgeInsets(top: 3, left: 50, bottom: 3, right: 10))
        NSLayoutConstraint.activate([
            gutter.topAnchor.constraint(equalTo: contentView.topAnchor),
            gutter.bottomAnchor.constraint(equalTo: contentView.bottomAnchor),
            gutter.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            gutter.widthAnchor.constraint(equalToConstant: 42),
            number.trailingAnchor.constraint(equalTo: gutter.trailingAnchor, constant: -6),
            number.firstBaselineAnchor.constraint(equalTo: code.firstBaselineAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ line: DiffLine, _ language: CodeLanguage) {
        number.text = String(line.number)
        let font = Face.mono(12)
        switch line.kind {
        case .hunk:
            code.attributedText = NSAttributedString(string: line.text, attributes: [.font: font, .foregroundColor: Ink.teal])
            backgroundColor = Ink.wheat
        case .context, .added, .deleted:
            // The sign keeps the meaning where the tint is not seen.
            let (sign, color, fill) =
                line.kind == .added ? ("+ ", Ink.added, Ink.added.withAlphaComponent(0.12))
                : line.kind == .deleted ? ("- ", Ink.deleted, Ink.deleted.withAlphaComponent(0.10)) : ("  ", Ink.muted, Ink.card)
            let s = NSMutableAttributedString(string: sign, attributes: [.font: font, .foregroundColor: color])
            s.append(Code.highlighted(line.text, language, font: font))
            code.attributedText = s
            backgroundColor = fill
        }
    }
}
#endif
