#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import UIKit

/// A floating Liquid Glass sheet: a stack of rows that a thumb can throw away.
class GlassSheet: UIViewController, UIViewControllerTransitioningDelegate {
    let stack = Make.stack(.vertical, 14)
    var onClose: (() -> Void)?

    private let glass = GlassChrome(.rounded(28))
    private let scrim = CAGradientLayer()
    private var bottom: NSLayoutConstraint?

    init() {
        super.init(nibName: nil, bundle: nil)
        modalPresentationStyle = .overFullScreen
        modalTransitionStyle = .crossDissolve
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        // Darkest at the bottom, so no row peeks through behind the home indicator.
        scrim.colors = [UIColor(Paper.ink, alpha: 0.12).cgColor, UIColor(Paper.ink, alpha: 0.42).cgColor]
        view.layer.addSublayer(scrim)
        let outside = UITapGestureRecognizer(target: self, action: #selector(tappedOutside))
        let catcher = UIView()
        catcher.addGestureRecognizer(outside)
        view.add(catcher, glass)
        catcher.fill(view)
        glass.contentView.add(stack)
        stack.fill(glass.contentView, UIEdgeInsets(top: 20, left: 18, bottom: 18, right: 18))
        let b = glass.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor, constant: -10)
        bottom = b
        NSLayoutConstraint.activate([
            b,
            glass.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 10),
            glass.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -10),
            glass.topAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.topAnchor, constant: 10),
        ])
        glass.addGestureRecognizer(UIPanGestureRecognizer(target: self, action: #selector(dragged)))
        glass.accessibilityViewIsModal = true
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        scrim.frame = view.bounds
    }

    override func accessibilityPerformEscape() -> Bool {
        close()
        return true
    }

    @objc private func tappedOutside() { close() }

    func close(_ then: (() -> Void)? = nil) {
        let closed = onClose
        onClose = nil
        dismiss(animated: false) {
            closed?()
            then?()
        }
    }

    @objc private func dragged(_ g: UIPanGestureRecognizer) {
        let dy = g.translation(in: view).y, speed = g.velocity(in: view).y
        switch g.state {
        case .changed:
            // Upward it gives a little and holds.
            glass.transform = CGAffineTransform(translationX: 0, y: dy > 0 ? dy : dy / 6)
        case .ended, .cancelled:
            let away = view.bounds.height - glass.frame.minY + dy
            if g.state == .ended, dy > glass.bounds.height / 3 || speed > 900 {
                Spring.run(velocity: speed / max(1, away - dy)) { [glass] in
                    glass.transform = CGAffineTransform(translationX: 0, y: away)
                } done: { [weak self] in self?.close() }
            } else {
                Spring.run(velocity: dy == 0 ? 0 : -speed / dy) { [glass] in glass.transform = .identity }
            }
        default: break
        }
    }

    // MARK: rows

    func title(_ text: String, done: Bool = false) {
        let head = Make.label(text, Face.serif(20), Ink.black, lines: 2)
        head.accessibilityTraits = .header
        let row = Make.stack(.horizontal, 8, align: .center, [head, Make.gap()])
        if done { row.addArrangedSubview(Make.button("Done", .plain(Ink.teal)) { [weak self] in self?.close() }) }
        stack.addArrangedSubview(row)
    }

    func buttons(_ views: [UIView]) {
        let row = Make.stack(.horizontal, 10, views)
        row.distribution = .fillProportionally
        stack.addArrangedSubview(row)
    }
}

/// A sheet with one line to write, for the router and for an answer in the person's own words.
final class SaySheet: GlassSheet, UITextViewDelegate {
    private let heading: String
    private let action: String
    private let say: (String) -> Void
    private let text = UITextView()
    private var button: UIButton?

    init(_ heading: String, action: String, say: @escaping (String) -> Void) {
        self.heading = heading
        self.action = action
        self.say = say
        super.init()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        title(heading)
        text.font = Face.serif(17)
        text.textColor = Ink.ink
        text.tintColor = Ink.claret
        text.backgroundColor = Ink.ivory
        text.layer.cornerRadius = 10
        text.textContainerInset = UIEdgeInsets(top: 12, left: 8, bottom: 12, right: 8)
        text.delegate = self
        text.accessibilityLabel = heading
        stack.addArrangedSubview(text.sized(height: 120))
        let b = Make.button(action, .filled) { [weak self] in
            guard let self else { return }
            let said = text.text.trimmingCharacters(in: .whitespacesAndNewlines)
            close { self.say(said) }
        }
        b.isEnabled = false
        button = b
        buttons([Make.button("Cancel", .outlined(Ink.teal)) { [weak self] in self?.close() }, b])
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        text.becomeFirstResponder()
    }

    func textViewDidChange(_ textView: UITextView) {
        button?.isEnabled = !textView.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
}
#endif
