#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import UIKit

/// What a screen tells the dock around it.
protocol DockPage: UIViewController {
    /// The round button beside the tabs; nil leaves it out.
    var orb: (icon: String, label: String, act: () -> Void)? { get }
    /// True where the bottom of the screen is the screen's own.
    var hidesDock: Bool { get }
}

extension DockPage {
    var orb: (icon: String, label: String, act: () -> Void)? { nil }
    var hidesDock: Bool { false }
}

/// The app's one frame: four tabs, the glass pill that switches them, and the undo pill above it.
public final class LiquidDockController: UIViewController, UINavigationControllerDelegate, UIGestureRecognizerDelegate {
    enum Tab: Int, CaseIterable {
        case inbox, term, jj, system
        var title: String { ["Inbox", "Term", "jj", "System"][rawValue] }
        var icon: String { ["tray", "terminal", "arrow.triangle.branch", "cpu"][rawValue] }
    }

    private let model: AppModel
    private var stacks: [UINavigationController] = []
    private(set) var tab = Tab.inbox
    private var before = Tab.inbox

    private let bar = UIView()
    private let pill = GlassChrome(.capsule)
    private let orb = GlassChrome(.capsule, interactive: true)
    private let orbButton = UIButton(type: .system)
    private var buttons: [UIButton] = []
    private let undo = UndoPillView()
    private var undoClear: NSLayoutConstraint?
    private var undoAboveDock: NSLayoutConstraint?
    private var openBiogate: String?
    private var askedBiogate: Set<String> = []
    private var offeredPairing = false

    public init(model: AppModel) {
        self.model = model
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    public override var preferredStatusBarStyle: UIStatusBarStyle { .darkContent }

    public override func viewDidLoad() {
        super.viewDidLoad()
        overrideUserInterfaceStyle = .light
        view.backgroundColor = Ink.paper
        let roots: [UIViewController] = [
            InboxViewController(model: model), TermViewController(model: model), JjViewController(model: model),
            SystemViewController(model: model),
        ]
        stacks = roots.map {
            let n = UINavigationController(rootViewController: $0)
            n.setNavigationBarHidden(true, animated: false)
            n.delegate = self
            n.interactivePopGestureRecognizer?.delegate = self
            return n
        }
        layOutDock()
        select(.inbox)
        undo.onUndo = { [weak self] in self?.model.undo($0) }
        model.listen(self) { [weak self] change in
            switch change {
            case .inbox: self?.showUndo()
            case .biogate: self?.showBiogate()
            default: break
            }
        }
    }

    public override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        guard !model.isPaired, !offeredPairing else { return }
        offeredPairing = true
        present(PairSheet(model: model), animated: false)
    }

    private func layOutDock() {
        let row = Make.stack(.horizontal, 0)
        row.distribution = .fillEqually
        for t in Tab.allCases {
            var c = UIButton.Configuration.plain()
            c.image = UIImage(systemName: t.icon)
            c.imagePlacement = .top
            c.imagePadding = 3
            c.contentInsets = .init(top: 6, leading: 2, bottom: 6, trailing: 2)
            c.preferredSymbolConfigurationForImage = .init(pointSize: 17, weight: .medium)
            c.attributedTitle = AttributedString(t.title, attributes: AttributeContainer([.font: UIFont.systemFont(ofSize: 10, weight: .semibold)]))
            c.background.cornerRadius = 25
            c.cornerStyle = .fixed
            let b = UIButton(configuration: c, primaryAction: UIAction { [weak self] _ in self?.tapped(t) })
            b.configurationUpdateHandler = { b in
                b.configuration?.baseForegroundColor = b.isSelected ? Ink.teal : Ink.muted
                b.configuration?.background.backgroundColor = b.isSelected ? Ink.teal.withAlphaComponent(0.13) : .clear
            }
            b.accessibilityLabel = t.title
            buttons.append(b)
            row.addArrangedSubview(b)
        }
        pill.contentView.add(row)
        row.fill(pill.contentView, UIEdgeInsets(top: 5, left: 5, bottom: 5, right: 5))
        orbButton.tintColor = Ink.teal
        orbButton.addAction(UIAction { [weak self] _ in self?.page?.orb?.act() }, for: .touchUpInside)
        orb.contentView.add(orbButton)
        orbButton.fill(orb.contentView)

        view.add(bar, undo)
        bar.add(pill, orb)
        let clear = undo.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -8)
        let above = undo.bottomAnchor.constraint(equalTo: bar.topAnchor, constant: -10)
        (undoClear, undoAboveDock) = (clear, above)
        NSLayoutConstraint.activate([
            bar.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            bar.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            bar.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: 8),
            bar.heightAnchor.constraint(equalToConstant: Self.barHeight),
            pill.leadingAnchor.constraint(equalTo: bar.leadingAnchor),
            pill.topAnchor.constraint(equalTo: bar.topAnchor),
            pill.bottomAnchor.constraint(equalTo: bar.bottomAnchor),
            orb.trailingAnchor.constraint(equalTo: bar.trailingAnchor),
            orb.topAnchor.constraint(equalTo: bar.topAnchor),
            orb.bottomAnchor.constraint(equalTo: bar.bottomAnchor),
            orb.widthAnchor.constraint(equalTo: orb.heightAnchor),
            // The orb keeps its place when a screen has none, so the tabs never move under a thumb.
            pill.trailingAnchor.constraint(equalTo: orb.leadingAnchor, constant: -10),
            undo.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            undo.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
        ])
    }

    private static let barHeight: CGFloat = 60

    // MARK: tabs

    private var stackShown: UINavigationController { stacks[tab.rawValue] }
    private var page: DockPage? { stackShown.topViewController as? DockPage }

    private func tapped(_ t: Tab) {
        if t == tab { stackShown.popToRootViewController(animated: false) } else { select(t) }
    }

    /// No animation: the tab under the thumb is there on the next frame.
    func select(_ t: Tab) {
        if t != tab { before = tab }
        let old = children.first
        old?.willMove(toParent: nil)
        old?.view.removeFromSuperview()
        old?.removeFromParent()
        tab = t
        let n = stackShown
        addChild(n)
        n.view.frame = view.bounds
        n.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.insertSubview(n.view, at: 0)
        n.didMove(toParent: self)
        for (i, b) in buttons.enumerated() { b.isSelected = i == t.rawValue }
        refresh()
    }

    func goBack() { select(before == tab ? .inbox : before) }

    /// Asks the shown screen again what it wants around it.
    func refresh() {
        let hidden = page?.hidesDock ?? false
        bar.isHidden = hidden
        orb.isHidden = page?.orb == nil
        orbButton.setImage(
            page?.orb.flatMap { UIImage(systemName: $0.icon, withConfiguration: UIImage.SymbolConfiguration(pointSize: 20, weight: .medium)) },
            for: .normal)
        orbButton.accessibilityLabel = page?.orb?.label
        undoAboveDock?.isActive = false
        undoClear?.isActive = false
        (hidden ? undoClear : undoAboveDock)?.isActive = true
        makeRoom()
    }

    /// Content ends above whatever floats over it.
    private func makeRoom() {
        var room: CGFloat = page?.hidesDock ?? false ? 0 : Self.barHeight
        if undo.isShown { room += UndoPillView.height + 24 }
        for s in stacks where s.additionalSafeAreaInsets.bottom != room { s.additionalSafeAreaInsets.bottom = room }
    }

    public func navigationController(_ n: UINavigationController, willShow v: UIViewController, animated: Bool) { refresh() }
    public func navigationController(_ n: UINavigationController, didShow v: UIViewController, animated: Bool) { refresh() }
    public func gestureRecognizerShouldBegin(_ g: UIGestureRecognizer) -> Bool { stackShown.viewControllers.count > 1 }

    // MARK: going places

    public func open(_ target: TermLink.Target) {
        switch target {
        case .url(let s): URL(string: s).map { UIApplication.shared.open($0) }
        case .thread(let id): stackShown.pushViewController(ThreadViewController(model: model, id: id), animated: true)
        case .doc(let path): stackShown.pushViewController(DocReaderViewController(model: model, path: path), animated: true)
        }
    }

    // MARK: undo and biogate

    private func showUndo() {
        let was = undo.isShown
        undo.show(model.undo)
        if undo.isShown != was { makeRoom() }
    }

    private func showBiogate() {
        let now = Date().timeIntervalSince1970 * 1000
        // A challenge asks once by itself; one put aside waits in System.
        guard let c = model.challenges.first(where: { !askedBiogate.contains($0.id) && $0.expiresMs > now }) else { return }
        review(c)
    }

    func review(_ c: BiogateChallenge) {
        guard openBiogate == nil else { return }
        openBiogate = c.id
        askedBiogate.insert(c.id)
        let sheet = BiogateSheet(model: model, challenge: c)
        sheet.onClose = { [weak self] in
            self?.openBiogate = nil
            self?.showBiogate()
        }
        var top: UIViewController = self
        while let next = top.presentedViewController { top = next }
        top.present(sheet, animated: false)
    }
}

extension UIViewController {
    var dock: LiquidDockController? {
        var v: UIViewController? = self
        while let at = v {
            if let d = at as? LiquidDockController { return d }
            v = at.parent ?? at.presentingViewController
        }
        return nil
    }
}

/// Its line runs out with the undo window, so nobody has to read the seconds.
final class UndoPillView: UIView {
    static let height: CGFloat = 52
    var onUndo: ((String) -> Void)?
    private(set) var isShown = false

    private let glass = GlassChrome(.capsule, dark: true)
    private let label = Make.label("", Face.ui(15, .medium), .white)
    private let line = UIView()
    private var button = UIButton()
    private var group: String?
    private var shownWidth: NSLayoutConstraint?

    override init(frame: CGRect) {
        super.init(frame: frame)
        isHidden = true
        add(glass)
        glass.fill(self)
        button = Make.button("Undo", icon: "arrow.uturn.backward", .plain(UIColor(RGB(0x9FE3E8)))) { [weak self] in
            if let g = self?.group { self?.onUndo?(g) }
        }
        let check = UIImageView(image: UIImage(systemName: "checkmark.circle"))
        check.tintColor = UIColor(RGB(0x8FD694))
        check.setContentHuggingPriority(.required, for: .horizontal)
        let row = Make.stack(.horizontal, 10, align: .center, [check, label, Make.gap(), button])
        glass.contentView.add(row, line)
        row.fill(glass.contentView, UIEdgeInsets(top: 0, left: 18, bottom: 0, right: 8))
        line.backgroundColor = UIColor(RGB(0x5FC4CC))
        let w = line.widthAnchor.constraint(equalToConstant: 0)
        shownWidth = w
        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: Self.height), w,
            line.leadingAnchor.constraint(equalTo: glass.contentView.leadingAnchor, constant: 24),
            line.bottomAnchor.constraint(equalTo: glass.contentView.bottomAnchor),
            line.heightAnchor.constraint(equalToConstant: 2),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ pill: DecisionQueue.UndoPill?) {
        guard let pill else {
            guard isShown else { return }
            isShown = false
            group = nil
            Spring.run { [self] in transform = CGAffineTransform(translationX: 0, y: Self.height * 3) } done: { [self] in
                isHidden = !isShown
            }
            return
        }
        group = pill.group
        label.text = pill.title
        button.configuration?.attributedTitle = AttributedString(
            "Undo \(pill.secondsLeft)s", attributes: AttributeContainer([.font: Face.ui(15, .semibold)]))
        shownWidth?.constant = max(0, bounds.width - 48) * pill.fraction
        guard !isShown else { return }
        isShown = true
        isHidden = false
        transform = CGAffineTransform(translationX: 0, y: Self.height * 3)
        Spring.run { [self] in transform = .identity }
        UIAccessibility.post(notification: .announcement, argument: pill.title)
    }
}
#endif
