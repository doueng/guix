#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import UIKit

/// A pane's text to read: Markdown as an article, or its history as it was printed.
final class ReaderView: UIView {
    var onLink: ((TermLink.Target) -> Void)? {
        get { text.onLink }
        set { text.onLink = newValue }
    }
    private let text = ProseView(scrolls: true)

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = Ink.ivory
        text.textContainerInset = UIEdgeInsets(top: 14, left: 16, bottom: 14, right: 16)
        text.keyboardDismissMode = .interactive
        add(text)
        text.fill(self)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ lines: [String], prose: Bool, size: CGFloat) {
        let all = lines.joined(separator: "\n")
        text.show(prose ? Editorial.markdown(all, size: size + 4) : Code.highlighted(all, .plain, font: Face.mono(size)))
        layoutIfNeeded()
        // The newest line is what a terminal is read for.
        text.contentOffset.y = max(0, text.contentSize.height - text.bounds.height)
    }
}

/// A skal value as a ruled table: tap a head to sort, type to filter.
final class TableModeView: UIView, UITableViewDataSource, UITextFieldDelegate {
    private let filter = Make.field("Filter rows…", font: Face.ui(15))
    private let counted = Make.label("", Face.mono(12.5), Ink.muted)
    private let head = Make.stack(.horizontal, 10)
    private let list = UITableView()
    private let note = Make.label("", Face.serif(17), Ink.muted, lines: 0)
    private var table: SkalTable?
    private var rows: [[JSON]] = []
    private var sort: (column: Int, down: Bool)?

    var count: Int { table?.rows.count ?? 0 }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = Ink.card
        let search = UIView()
        search.backgroundColor = Ink.card
        search.layer.cornerRadius = 8
        let glass = UIImageView(image: UIImage(systemName: "magnifyingglass"))
        glass.tintColor = Ink.muted
        glass.setContentHuggingPriority(.required, for: .horizontal)
        let inside = Make.stack(.horizontal, 8, align: .center, [glass, filter])
        search.add(inside)
        inside.fill(search, UIEdgeInsets(top: 0, left: 10, bottom: 0, right: 10))
        counted.setContentHuggingPriority(.required, for: .horizontal)
        counted.setContentCompressionResistancePriority(.required, for: .horizontal)
        let top = Make.stack(.horizontal, 10, [search.sized(height: 44), counted])
        top.isLayoutMarginsRelativeArrangement = true
        top.directionalLayoutMargins = .init(top: 6, leading: 12, bottom: 6, trailing: 12)
        top.backgroundColor = Ink.paper
        Make.exactText(filter)
        filter.clearButtonMode = .whileEditing
        filter.returnKeyType = .done
        filter.delegate = self
        filter.addTarget(self, action: #selector(filtered), for: .editingChanged)
        head.isLayoutMarginsRelativeArrangement = true
        head.directionalLayoutMargins = .init(top: 0, leading: 14, bottom: 0, trailing: 14)
        list.dataSource = self
        list.rowHeight = 38
        list.separatorStyle = .none
        list.backgroundColor = .clear
        list.showsVerticalScrollIndicator = false
        list.allowsSelection = false
        list.keyboardDismissMode = .onDrag
        list.register(TableRowCell.self, forCellReuseIdentifier: "row")
        let all = Make.stack(.vertical, 0, [top, head.sized(height: 44), Make.rule(Ink.black, 2), list])
        add(all, note)
        all.fill(self)
        NSLayoutConstraint.activate([
            note.centerYAnchor.constraint(equalTo: list.centerYAnchor),
            note.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 24),
            note.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -24),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ table: SkalTable?, note said: String = "This pane shows no table") {
        if table?.columns != self.table?.columns { sort = nil }
        self.table = table
        note.text = table == nil ? said : ""
        filter.placeholder = "Filter \(count) rows…"
        reload()
    }

    private func reload() {
        rows = table?.view(filter: filter.text ?? "", sortedBy: sort?.column, descending: sort?.down ?? false) ?? []
        counted.text = "\(rows.count) rows"
        head.arrangedSubviews.forEach { $0.removeFromSuperview() }
        for (i, name) in (table?.columns ?? []).enumerated() {
            let on = sort?.column == i
            let b = UIButton(type: .system, primaryAction: UIAction { [weak self] _ in self?.sortBy(i) })
            b.setTitle(name.uppercased() + (on ? sort!.down ? " ↓" : " ↑" : ""), for: .normal)
            b.titleLabel?.font = Face.ui(11.5, .bold)
            b.titleLabel?.lineBreakMode = .byTruncatingTail
            b.setTitleColor(on ? Ink.teal : Ink.black, for: .normal)
            b.contentHorizontalAlignment = i == 0 ? .leading : .trailing
            head.addArrangedSubview(b)
        }
        TableRowCell.setWidths(of: head)
        list.reloadData()
    }

    private func sortBy(_ i: Int) {
        // Numbers are mostly read from the largest.
        sort = sort?.column == i ? (i, !sort!.down) : (i, table?.isNumeric(i) ?? false)
        reload()
    }

    @objc private func filtered() { reload() }

    func textFieldShouldReturn(_ f: UITextField) -> Bool {
        f.resignFirstResponder()
        return true
    }

    func tableView(_ t: UITableView, numberOfRowsInSection section: Int) -> Int { rows.count }

    func tableView(_ t: UITableView, cellForRowAt at: IndexPath) -> UITableViewCell {
        let cell = t.dequeueReusableCell(withIdentifier: "row", for: at) as! TableRowCell
        cell.show(rows[at.row], shaded: at.row % 2 == 1)
        return cell
    }
}

final class TableRowCell: UITableViewCell {
    private let row = Make.stack(.horizontal, 10)

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        let line = Make.rule()
        contentView.add(row, line)
        row.fill(contentView, UIEdgeInsets(top: 0, left: 14, bottom: 0, right: 14))
        NSLayoutConstraint.activate([
            line.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            line.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            line.bottomAnchor.constraint(equalTo: contentView.bottomAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    /// The first column names the row, so it gets twice the room of the others.
    static func setWidths(of row: UIStackView) {
        let cells = row.arrangedSubviews
        guard cells.count > 1 else { return }
        for c in cells.dropFirst(2) { c.widthAnchor.constraint(equalTo: cells[1].widthAnchor).isActive = true }
        cells[0].widthAnchor.constraint(equalTo: cells[1].widthAnchor, multiplier: 2).isActive = true
    }

    func show(_ values: [JSON], shaded: Bool) {
        backgroundColor = shaded ? Ink.ivory : Ink.card
        if row.arrangedSubviews.count != values.count {
            row.arrangedSubviews.forEach { $0.removeFromSuperview() }
            for i in values.indices {
                let l = Make.label("", Face.mono(13), Ink.ink)
                l.textAlignment = i == 0 ? .left : .right
                row.addArrangedSubview(l)
            }
            Self.setWidths(of: row)
        }
        for (v, l) in zip(values, row.arrangedSubviews) {
            guard let l = l as? UILabel else { continue }
            l.text = v.text
            l.textColor =
                switch v.name {
                case "run", "running", "active": Ink.teal
                case "sleep", "sleeping", "idle": Ink.muted
                default: Ink.ink
                }
        }
    }
}

final class TermViewSheet: GlassSheet {
    var onChange: ((TermSettings) -> Void)?
    var onCopy: (() -> Void)?

    private var settings: TermSettings { didSet { onChange?(settings) } }
    private let app: String
    private let commands: [String]
    private let rows: Int
    private let footer: String
    private let size = Make.label("", Face.mono(13), Ink.ink)

    init(_ settings: TermSettings, app: String, commands: [String], rows: Int, footer: String) {
        self.settings = settings
        self.app = app
        self.commands = commands
        self.rows = rows
        self.footer = footer
        super.init()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        title("Terminal View", done: true)
        section("Display", choice(["Screen", "Reader", rows > 0 ? "Table (\(rows))" : "Table"], TermSettings.Display.allCases.firstIndex(of: settings.display) ?? 0, Ink.claret) { [weak self] in
            self?.settings.display = TermSettings.Display.allCases[$0]
        })
        section("Reflow", choice(["Wrap", "Columns"], settings.reflow == .wrap ? 0 : 1, Ink.card) { [weak self] in
            self?.settings.reflow = $0 == 0 ? .wrap : .columns
        })
        line("Scrollback", toggle("Scrollback", settings.scrollback) { [weak self] in self?.settings.scrollback = $0 })
        size.text = "\(Int(settings.pointSize)) px"
        line("Type size", Make.stack(.horizontal, 12, align: .center, [step("A−", -1, "Smaller type"), size, step("A+", 1, "Larger type")]))
        line("Auto commands (\(app))", toggle("Auto commands", settings.autoCommands) { [weak self] in self?.settings.autoCommands = $0 })
        stack.addArrangedSubview(Make.label(commands.joined(separator: "  "), Face.mono(12), Ink.muted, lines: 2))
        stack.addArrangedSubview(Make.rule())
        let copy = Make.button("Copy visible screen", icon: "doc.on.doc", .outlined(Ink.teal)) { [weak self] in
            self?.onCopy?()
            self?.close()
        }
        stack.addArrangedSubview(Make.stack(.horizontal, 10, align: .center, [copy, Make.gap(), Make.label(footer, Face.mono(12), Ink.muted)]))
    }

    private func section(_ name: String, _ control: UIView) {
        stack.addArrangedSubview(Make.stack(.vertical, 8, [Make.label(name, Face.ui(15), Ink.ink), control, Make.rule()]))
    }

    private func line(_ name: String, _ control: UIView) {
        stack.addArrangedSubview(Make.stack(.horizontal, 10, align: .center, [Make.label(name, Face.ui(15), Ink.ink), Make.gap(), control]))
        stack.addArrangedSubview(Make.rule())
    }

    private func choice(_ titles: [String], _ picked: Int, _ color: UIColor, _ act: @escaping (Int) -> Void) -> UIView {
        let s = UISegmentedControl(items: titles)
        s.selectedSegmentIndex = picked
        s.selectedSegmentTintColor = color
        s.backgroundColor = Ink.wheat
        s.setTitleTextAttributes([.foregroundColor: Ink.ink, .font: Face.ui(14)], for: .normal)
        s.setTitleTextAttributes([.foregroundColor: color == Ink.claret ? UIColor.white : Ink.black, .font: Face.ui(14, .semibold)], for: .selected)
        s.addAction(UIAction { a in (a.sender as? UISegmentedControl).map { act($0.selectedSegmentIndex) } }, for: .valueChanged)
        return s.sized(height: 44)
    }

    private func toggle(_ name: String, _ on: Bool, _ act: @escaping (Bool) -> Void) -> UIView {
        let s = UISwitch()
        s.isOn = on
        s.onTintColor = Ink.teal
        s.accessibilityLabel = name
        s.addAction(UIAction { a in (a.sender as? UISwitch).map { act($0.isOn) } }, for: .valueChanged)
        return s
    }

    private func step(_ title: String, _ by: CGFloat, _ says: String) -> UIView {
        let b = Make.button(title, .outlined(Ink.ink)) { [weak self] in
            guard let self else { return }
            settings.pointSize = min(max(settings.pointSize + by, TermSettings.sizes.lowerBound), TermSettings.sizes.upperBound)
            size.text = "\(Int(settings.pointSize)) px"
        }
        b.accessibilityLabel = says
        return b
    }
}
#endif
