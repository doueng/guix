#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import UIKit

/// How the terminal shows itself; kept between launches.
struct TermSettings {
    enum Display: String, CaseIterable { case screen, reader, table }

    var display = Display.screen
    var reflow = KajMetalView.Reflow.wrap
    var scrollback = false
    var pointSize: CGFloat = 13
    var autoCommands = true

    static let sizes: ClosedRange<CGFloat> = 9...20

    init(_ model: AppModel) {
        reflow = model[setting: "term-reflow"].flatMap(KajMetalView.Reflow.init) ?? .wrap
        pointSize = model[setting: "term-size"].flatMap(Double.init).map { CGFloat($0) } ?? 13
        autoCommands = model[setting: "term-auto"] != "off"
    }

    func save(_ model: AppModel) {
        model[setting: "term-reflow"] = reflow.rawValue
        model[setting: "term-size"] = "\(pointSize)"
        model[setting: "term-auto"] = autoCommands ? "on" : "off"
    }
}

final class TermViewController: UIViewController, DockPage, UITextFieldDelegate {
    private let model: AppModel
    private var settings: TermSettings
    private var pad = KeyPad()

    private let badge = Make.label("", Face.mono(13, bold: true), Ink.black)
    private let screen: KajMetalView?
    private let reader = ReaderView()
    private let table = TableModeView()
    private let sink = KeySink()
    private let panes = PaneStrip()
    private let commands = CommandDock()
    private let keys = KeyGrid()
    private let bar = Make.field("Type or tap /command…", font: Face.mono(14))
    private var shownPane: UInt16?

    init(model: AppModel) {
        self.model = model
        settings = TermSettings(model)
        screen = KajMetalView(cache: model.caches)
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    /// The keys own the bottom of the screen; the masthead's back arrow leaves.
    var hidesDock: Bool { true }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Ink.paper
        let back = Make.button("Term", icon: "chevron.left", .plain(Ink.black), font: Face.serif(20, .semibold)) { [weak self] in
            self?.sink.resignFirstResponder()
            self?.dock?.goBack()
        }
        back.accessibilityLabel = "Leave the terminal"
        let pill = UIView()
        pill.backgroundColor = Ink.wheat
        pill.layer.cornerRadius = 14
        pill.add(badge)
        badge.fill(pill, UIEdgeInsets(top: 5, left: 11, bottom: 5, right: 11))
        let look = Make.button("View", .plain(Ink.teal)) { [weak self] in self?.openView() }
        let head = UIView().sized(height: 48)
        head.add(back, pill, look)

        let paper = UIView()
        paper.backgroundColor = Ink.ivory
        for v in [screen, reader, table] as [UIView?] {
            guard let v else { continue }
            paper.add(v)
            v.fill(paper)
        }
        if screen == nil {
            let l = Make.label("This phone has no Metal device, so only Reader works.", Face.ui(15), Ink.muted, lines: 0)
            paper.add(l)
            l.centerXAnchor.constraint(equalTo: paper.centerXAnchor).isActive = true
            l.centerYAnchor.constraint(equalTo: paper.centerYAnchor).isActive = true
        }

        let keyboard = Make.button("", icon: "keyboard", .outlined(Ink.teal)) { [weak self] in self?.toggleKeyboard() }
        keyboard.accessibilityLabel = "Keyboard"
        let field = UIView()
        field.backgroundColor = Ink.card
        field.layer.cornerRadius = 8
        field.layer.borderWidth = 1
        field.layer.borderColor = Ink.rule.cgColor
        field.add(bar)
        bar.fill(field, UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 8))
        bar.returnKeyType = .send
        bar.delegate = self
        Make.exactText(bar)
        let send = Make.button("Send", .filled) { [weak self] in self?.sendLine() }
        for b in [keyboard, send] { b.setContentHuggingPriority(.required, for: .horizontal) }
        let line = Make.stack(.horizontal, 8, [keyboard, field, send])
        line.isLayoutMarginsRelativeArrangement = true
        line.directionalLayoutMargins = .init(top: 6, leading: 10, bottom: 6, trailing: 10)

        let bottom = Make.stack(.vertical, 0, [Make.rule(Ink.black, 1), panes, commands, keys, line])
        let top = Make.rule(Ink.black, 1)
        view.add(sink, head, top, paper, bottom)
        let safe = view.safeAreaLayoutGuide
        view.keyboardLayoutGuide.usesBottomSafeArea = true
        NSLayoutConstraint.activate([
            head.topAnchor.constraint(equalTo: safe.topAnchor),
            head.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            head.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            back.leadingAnchor.constraint(equalTo: head.leadingAnchor),
            back.centerYAnchor.constraint(equalTo: head.centerYAnchor),
            pill.centerXAnchor.constraint(equalTo: head.centerXAnchor),
            pill.centerYAnchor.constraint(equalTo: head.centerYAnchor),
            look.trailingAnchor.constraint(equalTo: head.trailingAnchor, constant: -6),
            look.centerYAnchor.constraint(equalTo: head.centerYAnchor),
            top.topAnchor.constraint(equalTo: head.bottomAnchor),
            top.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            top.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            paper.topAnchor.constraint(equalTo: top.bottomAnchor),
            paper.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            paper.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            paper.bottomAnchor.constraint(equalTo: bottom.topAnchor),
            bottom.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            bottom.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            bottom.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),
        ])
        wire()
        apply()
        showScreen()
        panes.show(model.tabs, active: model.term?.pane)
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        Haptics.shared.warm()
        model.send(.kajStatus)
    }

    private func wire() {
        screen?.onTap = { [weak self] in self?.toggleKeyboard() }
        screen?.onLink = { [weak self] in self?.dock?.open($0) }
        screen?.onHold = { row in
            UIPasteboard.general.string = row.trimmingCharacters(in: .whitespaces)
            Haptics.shared.tick()
        }
        reader.onLink = { [weak self] in self?.dock?.open($0) }
        sink.onText = { [weak self] in self?.press(text: $0) }
        sink.onDelete = { [weak self] in self?.press(.backspace) }
        sink.onPaste = { [weak self] in self?.model.type(Array($0.utf8), paste: true) }
        panes.onPick = { [weak self] in self?.model.open(pane: $0) }
        panes.onNew = { [weak self] in self?.model.send(.kaj(.newTab)) }
        panes.onClose = { [weak self] in self?.model.send(.kaj(.closeTab, $0)) }
        commands.onRun = { [weak self] in self?.run($0) }
        keys.onMod = { [weak self] mod in
            guard let self else { return }
            pad.tap(mod)
            if pad[mod] == .lock { Haptics.shared.lock() }
            keys.show(pad)
        }
        keys.onKey = { [weak self] in self?.press($0) }
        keys.onText = { [weak self] in self?.press(text: $0) }
        keys.onInterrupt = { [weak self] in self?.model.type([3]) }
        model.listen(self) { [weak self] change in
            guard let self else { return }
            switch change {
            case .screen: showScreen()
            case .tabs: panes.show(model.tabs, active: model.term?.pane)
            case .link: showBadge()
            default: break
            }
        }
    }

    // MARK: showing

    private var kind: AppKind { model.term?.grid.appKind ?? .unknown }

    private func showScreen() {
        if let term = model.term { screen?.show(term.grid, overlay: term.overlay) }
        if shownPane != model.term?.pane {
            shownPane = model.term?.pane
            panes.show(model.tabs, active: shownPane)
            if settings.display != .screen { apply() }
        }
        showBadge()
        commands.show(settings.autoCommands ? kind : .shell, model: model)
    }

    private func showBadge() {
        let text = NSMutableAttributedString(string: AppCommands.badge(kind))
        let ms = model.isConnected ? model.roundTrip.map { " \(Int(($0 * 1000).rounded()))ms" } ?? "" : " offline"
        text.append(NSAttributedString(string: ms, attributes: [.foregroundColor: model.isConnected ? Ink.teal : Ink.claret]))
        badge.attributedText = text
    }

    /// Puts the settings into effect.
    private func apply() {
        screen?.reflow = settings.reflow
        screen?.pointSize = settings.pointSize
        screen?.isHidden = settings.display != .screen || settings.scrollback
        reader.isHidden = !(settings.display == .reader || settings.display == .screen && settings.scrollback)
        table.isHidden = settings.display != .table
        guard let pane = model.term?.pane else { return }
        if !reader.isHidden {
            let prose = settings.display == .reader
            let grid = model.term?.grid.lines() ?? []
            reader.show(grid, prose: prose, size: settings.pointSize)
            model.scrollback(pane) { [weak self] lines in
                guard let self, shownPane == pane, !lines.isEmpty, !reader.isHidden else { return }
                reader.show(lines, prose: prose, size: settings.pointSize)
            }
        }
        if !table.isHidden {
            model.json(.table(pane)) { [weak self] result in
                guard let self, shownPane == pane else { return }
                switch result {
                case .success(let j): table.show(SkalTable(j))
                case .failure(let r): table.show(nil, note: r.message)
                }
            }
        }
    }

    private func openView() {
        sink.resignFirstResponder()
        let size = screen?.dimensions ?? (0, 0)
        let gpu = screen?.gpuMilliseconds.map { String(format: "  %.2f ms GPU", $0.p50) } ?? ""
        let sheet = TermViewSheet(
            settings, app: AppCommands.badge(kind), commands: model.dock(kind).prefix(5).map(\.label), rows: table.count,
            footer: "\(size.0)×\(size.1)\(gpu)")
        sheet.onChange = { [weak self] s in
            guard let self else { return }
            settings = s
            s.save(model)
            apply()
            showScreen()
        }
        sheet.onCopy = { [weak self] in UIPasteboard.general.string = self?.model.term?.grid.lines().joined(separator: "\n") }
        present(sheet, animated: false)
    }

    // MARK: input

    private func toggleKeyboard() {
        if sink.isFirstResponder || bar.isFirstResponder { view.endEditing(true) } else { sink.becomeFirstResponder() }
    }

    private func press(_ key: KeyPad.Key) {
        model.type(pad.bytes(key))
        keys.show(pad)
    }

    private func press(text: String) {
        model.type(pad.bytes(text))
        keys.show(pad)
    }

    private func run(_ command: AppCommand) {
        Haptics.shared.tick()
        model.used(command.label, in: kind)
        switch command.act {
        case .send(let s): model.type(Array(s.utf8))
        case .fill(let s):
            bar.text = s
            bar.becomeFirstResponder()
        case .local(.scrollUp): screen?.scrollPageUp()
        case .local(.newTab): model.send(.kaj(.newTab))
        case .local(.copyErrors):
            let bad = (model.term?.grid.lines() ?? []).filter { $0.range(of: "error|fail|panic", options: [.regularExpression, .caseInsensitive]) != nil }
            if !bad.isEmpty { UIPasteboard.general.string = bad.joined(separator: "\n") }
        }
    }

    private func sendLine() {
        let line = bar.text ?? ""
        if let name = AppCommands.learnable(line, in: kind) { model.used(name, in: kind) }
        model.type(Array(line.utf8) + [13])
        bar.text = ""
        Haptics.shared.tick()
    }

    func textFieldShouldReturn(_ f: UITextField) -> Bool {
        sendLine()
        return false
    }
}

/// Takes the system keyboard's keys one by one, with no text of its own.
final class KeySink: UIView, UIKeyInput {
    var onText: ((String) -> Void)?
    var onDelete: (() -> Void)?
    var onPaste: ((String) -> Void)?

    override var canBecomeFirstResponder: Bool { true }
    /// Always true, or the keyboard would not send its delete key.
    var hasText: Bool { true }
    var autocorrectionType = UITextAutocorrectionType.no
    var autocapitalizationType = UITextAutocapitalizationType.none
    var smartQuotesType = UITextSmartQuotesType.no
    var smartDashesType = UITextSmartDashesType.no
    var spellCheckingType = UITextSpellCheckingType.no
    var keyboardType = UIKeyboardType.asciiCapable

    func insertText(_ text: String) { onText?(text) }
    func deleteBackward() { onDelete?() }

    override func canPerformAction(_ action: Selector, withSender sender: Any?) -> Bool { action == #selector(paste(_:)) }
    override func paste(_ sender: Any?) { UIPasteboard.general.string.map { onPaste?($0) } }
}

/// `1 agy | 2 skal | +`, the shown pane open to the paper above it.
final class PaneStrip: UIView {
    var onPick: ((UInt16) -> Void)?
    var onNew: (() -> Void)?
    var onClose: ((UInt16) -> Void)?
    private let row = Make.stack(.horizontal, 0)
    private var shown: ([KajTab], UInt16?) = ([], nil)

    override init(frame: CGRect) {
        super.init(frame: frame)
        let scroll = UIScrollView()
        scroll.showsHorizontalScrollIndicator = false
        let plus = Make.button("", icon: "plus", .plain(Ink.teal)) { [weak self] in self?.onNew?() }.sized(width: 48)
        plus.accessibilityLabel = "New pane"
        add(scroll, plus)
        scroll.add(row)
        row.fill(scroll)
        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 44),
            row.heightAnchor.constraint(equalTo: scroll.frameLayoutGuide.heightAnchor),
            scroll.topAnchor.constraint(equalTo: topAnchor), scroll.bottomAnchor.constraint(equalTo: bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: leadingAnchor), scroll.trailingAnchor.constraint(equalTo: plus.leadingAnchor),
            plus.trailingAnchor.constraint(equalTo: trailingAnchor), plus.centerYAnchor.constraint(equalTo: centerYAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ tabs: [KajTab], active: UInt16?) {
        guard shown.0 != tabs || shown.1 != active else { return }
        shown = (tabs, active)
        row.arrangedSubviews.forEach { $0.removeFromSuperview() }
        for (i, t) in tabs.enumerated() {
            let on = t.id == active
            let text = NSMutableAttributedString(
                string: "\(i + 1) ", attributes: [.font: Face.mono(13, bold: on), .foregroundColor: on ? Ink.claret : Ink.muted])
            text.append(NSAttributedString(string: t.title, attributes: [.font: Face.mono(13, bold: on), .foregroundColor: on ? Ink.black : Ink.muted]))
            var c = UIButton.Configuration.plain()
            c.attributedTitle = AttributedString(text)
            c.contentInsets = .init(top: 0, leading: 13, bottom: 0, trailing: 13)
            c.background.backgroundColor = on ? Ink.ivory : Ink.paper
            c.background.cornerRadius = 0
            let b = UIButton(configuration: c, primaryAction: UIAction { [weak self] _ in self?.onPick?(t.id) })
            b.menu = UIMenu(children: [
                UIAction(title: "Close \(t.title)", image: UIImage(systemName: "xmark"), attributes: .destructive) { [weak self] _ in self?.onClose?(t.id) }
            ])
            b.accessibilityTraits = on ? [.button, .selected] : .button
            row.addArrangedSubview(b)
            let line = UIView().sized(width: 1)
            line.backgroundColor = Ink.rule
            row.addArrangedSubview(line)
        }
    }
}

/// The running program's own commands on a glass strip.
final class CommandDock: UIView {
    var onRun: ((AppCommand) -> Void)?
    private let glass = GlassChrome(.rounded(16))
    private let badge = UIButton(type: .system)
    private let scroll = UIScrollView()
    private let row = Make.stack(.horizontal, 6, align: .center)
    private var kind: AppKind?
    private var shown: [AppCommand] = []

    override init(frame: CGRect) {
        super.init(frame: frame)
        add(glass)
        glass.fill(self, UIEdgeInsets(top: 6, left: 8, bottom: 6, right: 8))
        badge.titleLabel?.font = Face.mono(12.5, bold: true)
        badge.tintColor = Ink.claret
        badge.backgroundColor = Ink.claret.withAlphaComponent(0.1)
        badge.layer.cornerRadius = 8
        badge.showsMenuAsPrimaryAction = true
        badge.setContentHuggingPriority(.required, for: .horizontal)
        badge.setContentCompressionResistancePriority(.required, for: .horizontal)
        scroll.showsHorizontalScrollIndicator = false
        scroll.add(row)
        row.fill(scroll)
        glass.contentView.add(badge, scroll)
        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 62),
            badge.leadingAnchor.constraint(equalTo: glass.contentView.leadingAnchor, constant: 8),
            badge.centerYAnchor.constraint(equalTo: glass.contentView.centerYAnchor),
            badge.heightAnchor.constraint(equalToConstant: 44),
            badge.widthAnchor.constraint(greaterThanOrEqualToConstant: 44),
            scroll.leadingAnchor.constraint(equalTo: badge.trailingAnchor, constant: 6),
            scroll.trailingAnchor.constraint(equalTo: glass.contentView.trailingAnchor, constant: -4),
            scroll.topAnchor.constraint(equalTo: glass.contentView.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: glass.contentView.bottomAnchor),
            row.heightAnchor.constraint(equalTo: scroll.frameLayoutGuide.heightAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    /// Called for every screen, so it only touches what changed. The learned chips stay where they
    /// are until the program changes: a chip may not move away under a thumb.
    func show(_ kind: AppKind, model: AppModel) {
        guard kind != self.kind else { return }
        self.kind = kind
        shown = model.dock(kind)
        badge.setTitle(AppCommands.badge(kind), for: .normal)
        badge.accessibilityLabel = "More \(AppCommands.badge(kind)) commands"
        badge.menu = UIMenu(children: AppCommands.secondary(kind).map { c in UIAction(title: c.title) { [weak self] _ in self?.onRun?(c) } })
        row.arrangedSubviews.forEach { $0.removeFromSuperview() }
        for (i, command) in shown.enumerated() {
            let pinned = i < AppCommands.pinned
            var c = UIButton.Configuration.plain()
            c.attributedTitle = AttributedString(command.title, attributes: AttributeContainer([.font: Face.mono(13)]))
            c.baseForegroundColor = pinned ? Ink.tealDark : Ink.black
            c.contentInsets = .init(top: 0, leading: 12, bottom: 0, trailing: 12)
            c.background.backgroundColor = Ink.card.withAlphaComponent(pinned ? 1 : 0.6)
            c.background.strokeColor = pinned ? Ink.teal.withAlphaComponent(0.45) : Ink.rule
            c.background.strokeWidth = 1
            c.cornerStyle = .capsule
            row.addArrangedSubview(UIButton(configuration: c, primaryAction: UIAction { [weak self] _ in self?.onRun?(command) }).sized(height: 44))
        }
        scroll.contentOffset = .zero
    }
}

/// Seven columns of keys ruled in black ink, right above the thumb.
final class KeyGrid: UIView {
    var onMod: ((KeyPad.Mod) -> Void)?
    var onKey: ((KeyPad.Key) -> Void)?
    var onText: ((String) -> Void)?
    var onInterrupt: (() -> Void)?

    private var mods: [KeyPad.Mod: KeyButton] = [:]
    private let extra = Make.stack(.horizontal, 1)
    private let rows = Make.stack(.vertical, 1)

    override init(frame: CGRect) {
        super.init(frame: frame)
        // The black behind the keys shows through the gaps as the rules.
        backgroundColor = Ink.black
        add(rows)
        rows.fill(self, UIEdgeInsets(top: 1, left: 0, bottom: 1, right: 0))
        extra.distribution = .fillEqually
        extra.isHidden = true
        for (t, k) in [("Home", .home), ("End", .end), ("PgUp", .pageUp), ("PgDn", .pageDown), ("Del", .delete)] as [(String, KeyPad.Key)] {
            extra.addArrangedSubview(key(t, k))
        }
        for t in ["/", "|"] { extra.addArrangedSubview(KeyButton(t) { [weak self] in self?.onText?(t) }) }

        let first = Make.stack(.horizontal, 1)
        first.distribution = .fillEqually
        for (t, m) in [("Ctrl", .ctrl), ("Alt", .alt), ("Shift", .shift)] as [(String, KeyPad.Mod)] {
            let b = KeyButton(t) { [weak self] in self?.onMod?(m) }
            mods[m] = b
            first.addArrangedSubview(b)
        }
        for v in [
            key("Esc", .escape), key("Tab", .tab), KeyButton("^C") { [weak self] in self?.onInterrupt?() },
            key("⌫", .backspace, repeats: true, says: "Backspace"),
        ] { first.addArrangedSubview(v) }

        let second = Make.stack(.horizontal, 1)
        let more = KeyButton("More") { [weak self] in self?.extra.isHidden.toggle() }
        more.rest = Ink.wheat
        let enter = key("Enter", .enter)
        let arrows = [
            key("←", .left, repeats: true, says: "Left"), key("↑", .up, repeats: true, says: "Up"),
            key("↓", .down, repeats: true, says: "Down"), key("→", .right, repeats: true, says: "Right"),
        ]
        for v in arrows + [enter, more] { second.addArrangedSubview(v) }
        for v in [extra, first, second] { rows.addArrangedSubview(v) }
        for v in arrows + [more] {
            v.widthAnchor.constraint(equalTo: arrows[0].widthAnchor).isActive = true
            v.widthAnchor.constraint(equalTo: rows.widthAnchor, multiplier: 1 / 7, constant: -6 / 7).isActive = v === arrows[0]
        }
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    private func key(_ title: String, _ k: KeyPad.Key, repeats: Bool = false, says: String? = nil) -> KeyButton {
        let b = KeyButton(title, repeats: repeats) { [weak self] in self?.onKey?(k) }
        b.accessibilityLabel = says ?? title
        return b
    }

    func show(_ pad: KeyPad) { for (m, b) in mods { b.hold = pad[m] } }
}

/// Acts when the finger lands, not when it leaves.
final class KeyButton: UIControl {
    var rest = Ink.ivory { didSet { paint() } }
    var hold = KeyPad.Hold.off { didSet { if hold != oldValue { paint() } } }
    private let act: () -> Void
    private let repeats: Bool
    private let label: UILabel
    private let mark = UIView()
    private var short: NSLayoutConstraint?
    private var full: NSLayoutConstraint?
    private var timer: Timer?

    init(_ title: String, repeats: Bool = false, _ act: @escaping () -> Void) {
        self.act = act
        self.repeats = repeats
        label = Make.label(title, Face.mono(13, bold: true), Ink.black)
        super.init(frame: .zero)
        label.textAlignment = .center
        label.adjustsFontSizeToFitWidth = true
        mark.isUserInteractionEnabled = false
        add(label, mark)
        label.fill(self, UIEdgeInsets(top: 0, left: 2, bottom: 0, right: 2))
        short = mark.widthAnchor.constraint(equalToConstant: 18)
        full = mark.widthAnchor.constraint(equalTo: widthAnchor)
        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 44), mark.heightAnchor.constraint(equalToConstant: 3),
            mark.centerXAnchor.constraint(equalTo: centerXAnchor), mark.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -3),
        ])
        addTarget(self, action: #selector(down), for: .touchDown)
        addTarget(self, action: #selector(up), for: [.touchUpInside, .touchUpOutside, .touchCancel])
        isAccessibilityElement = true
        accessibilityLabel = title
        accessibilityTraits = [.button, .keyboardKey]
        paint()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    override func accessibilityActivate() -> Bool {
        act()
        return true
    }

    /// White on teal with a short bar for the next key, white on claret with a full one while locked.
    private func paint() {
        backgroundColor = isTracking ? Ink.wheat : [.off: rest, .once: Ink.teal, .lock: Ink.claret][hold]
        label.textColor = hold == .off ? Ink.black : .white
        mark.backgroundColor = hold == .off ? .clear : .white
        short?.isActive = false
        full?.isActive = false
        (hold == .lock ? full : short)?.isActive = true
        accessibilityValue = [.off: nil, .once: "on for the next key", .lock: "locked"][hold] ?? nil
    }

    @objc private func down() {
        Haptics.shared.tick()
        backgroundColor = Ink.wheat
        act()
        guard repeats else { return }
        let t = Timer(fire: Date().addingTimeInterval(0.38), interval: 0.045, repeats: true) { [weak self] _ in self?.act() }
        RunLoop.main.add(t, forMode: .common)
        timer = t
    }

    @objc private func up() {
        timer?.invalidate()
        timer = nil
        backgroundColor = [.off: rest, .once: Ink.teal, .lock: Ink.claret][hold]
    }
}
#endif
