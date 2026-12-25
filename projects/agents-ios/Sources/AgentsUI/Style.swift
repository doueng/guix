#if canImport(UIKit)
import AgentsCore
import AgentsMetal
import CoreHaptics
import UIKit

enum Ink {
    static let paper = UIColor(Paper.paper), wheat = UIColor(Paper.wheat), ivory = UIColor(Paper.ivory)
    static let card = UIColor(Paper.card), ink = UIColor(Paper.ink), black = UIColor(Paper.black)
    static let muted = UIColor(Paper.muted), rule = UIColor(Paper.rule), claret = UIColor(Paper.claret)
    static let teal = UIColor(Paper.teal), tealDark = UIColor(Paper.tealDark), added = UIColor(Paper.added)
    static let deleted = UIColor(Paper.deleted)
}

enum Face {
    static func serif(_ size: CGFloat, _ weight: UIFont.Weight = .regular) -> UIFont {
        let base = UIFont.systemFont(ofSize: size, weight: weight)
        return scaled(base.fontDescriptor.withDesign(.serif).map { UIFont(descriptor: $0, size: size) } ?? base)
    }

    static func ui(_ size: CGFloat, _ weight: UIFont.Weight = .regular) -> UIFont {
        scaled(.monospacedDigitSystemFont(ofSize: size, weight: weight))
    }

    static func mono(_ size: CGFloat, bold: Bool = false) -> UIFont {
        scaled(
            UIFont(name: bold ? "JetBrainsMono-Bold" : "JetBrainsMono-Regular", size: size)
                ?? .monospacedSystemFont(ofSize: size, weight: bold ? .bold : .regular))
    }

    /// Follows the phone's text size, but stops where the terminal chrome would no longer fit.
    private static func scaled(_ f: UIFont) -> UIFont {
        UIFontMetrics.default.scaledFont(for: f, maximumPointSize: f.pointSize * 1.35)
    }
}

extension UIView {
    func add(_ views: UIView...) {
        for v in views {
            v.translatesAutoresizingMaskIntoConstraints = false
            addSubview(v)
        }
    }

    func fill(_ other: UIView, _ insets: UIEdgeInsets = .zero) {
        NSLayoutConstraint.activate([
            topAnchor.constraint(equalTo: other.topAnchor, constant: insets.top),
            leadingAnchor.constraint(equalTo: other.leadingAnchor, constant: insets.left),
            trailingAnchor.constraint(equalTo: other.trailingAnchor, constant: -insets.right),
            bottomAnchor.constraint(equalTo: other.bottomAnchor, constant: -insets.bottom),
        ])
    }

    /// `self`, at a fixed height or width.
    func sized(width: CGFloat? = nil, height: CGFloat? = nil) -> Self {
        translatesAutoresizingMaskIntoConstraints = false
        if let width { widthAnchor.constraint(equalToConstant: width).isActive = true }
        if let height { heightAnchor.constraint(equalToConstant: height).isActive = true }
        return self
    }
}

enum Make {
    static func label(_ text: String = "", _ font: UIFont, _ color: UIColor = Ink.ink, lines: Int = 1) -> UILabel {
        let l = UILabel()
        l.text = text
        l.font = font
        l.textColor = color
        l.numberOfLines = lines
        l.adjustsFontForContentSizeCategory = true
        return l
    }

    static func rule(_ color: UIColor = Ink.rule, _ height: CGFloat = 0.5) -> UIView {
        let v = UIView().sized(height: height)
        v.backgroundColor = color
        return v
    }

    static func stack(
        _ axis: NSLayoutConstraint.Axis, _ spacing: CGFloat = 0, align: UIStackView.Alignment = .fill, _ views: [UIView] = []
    ) -> UIStackView {
        let s = UIStackView(arrangedSubviews: views)
        s.axis = axis
        s.spacing = spacing
        s.alignment = align
        return s
    }

    static func gap() -> UIView {
        let v = UIView()
        v.setContentHuggingPriority(.init(1), for: .horizontal)
        v.setContentCompressionResistancePriority(.init(1), for: .horizontal)
        return v
    }

    enum Look { case filled, outlined(UIColor), plain(UIColor) }

    /// Every button is at least 44 points tall, whatever it looks like.
    static func button(
        _ title: String, icon: String? = nil, _ look: Look, font: UIFont = Face.ui(15, .semibold), radius: CGFloat = 8,
        _ act: @escaping () -> Void
    ) -> UIButton {
        var c: UIButton.Configuration
        switch look {
        case .filled:
            c = .filled()
            c.baseBackgroundColor = Ink.teal
            c.baseForegroundColor = .white
        case .outlined(let color):
            c = .plain()
            c.baseForegroundColor = color
            c.background.strokeColor = color
            c.background.strokeWidth = 1
        case .plain(let color):
            c = .plain()
            c.baseForegroundColor = color
        }
        c.background.cornerRadius = radius
        c.cornerStyle = .fixed
        c.attributedTitle = title.isEmpty ? nil : AttributedString(title, attributes: AttributeContainer([.font: font]))
        c.image = icon.flatMap { UIImage(systemName: $0) }
        c.imagePadding = 8
        c.preferredSymbolConfigurationForImage = .init(pointSize: 15, weight: .medium)
        let b = UIButton(configuration: c, primaryAction: UIAction { _ in act() })
        b.configurationUpdateHandler = { b in
            guard case .filled = look else {
                b.alpha = b.isHighlighted ? 0.5 : 1
                return
            }
            b.configuration?.baseBackgroundColor = b.isHighlighted ? Ink.tealDark : Ink.teal
        }
        b.heightAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
        return b
    }

    static func field(_ placeholder: String, font: UIFont) -> UITextField {
        let f = UITextField()
        f.font = font
        f.textColor = Ink.ink
        f.tintColor = Ink.claret
        f.attributedPlaceholder = NSAttributedString(string: placeholder, attributes: [.foregroundColor: Ink.muted, .font: font])
        f.adjustsFontForContentSizeCategory = true
        return f
    }

    static func exactText(_ f: UITextField) {
        f.autocorrectionType = .no
        f.autocapitalizationType = .none
        f.smartQuotesType = .no
        f.smartDashesType = .no
        f.spellCheckingType = .no
    }
}

enum Code {
    /// Program text as warm-paper ink.
    static func highlighted(_ text: String, _ language: CodeLanguage, font: UIFont) -> NSAttributedString {
        let out = NSMutableAttributedString(string: text, attributes: [.font: font, .foregroundColor: Ink.ink])
        for line in text.split(separator: "\n", omittingEmptySubsequences: true) {
            Syntax.scan(line.utf8, as: language) { range, token in
                guard token != .text else { return }
                out.addAttribute(.foregroundColor, value: UIColor(token.color), range: NSRange(range, in: text))
            }
        }
        return out
    }
}

/// Finger-tracked movement only; everything else changes at once.
enum Spring {
    static func run(velocity: CGFloat = 0, _ change: @escaping () -> Void, done: (() -> Void)? = nil) {
        guard !UIAccessibility.isReduceMotionEnabled else {
            change()
            done?()
            return
        }
        // response 0.28 s and damping 0.88 as mass, stiffness and damping.
        let w = 2 * CGFloat.pi / 0.28
        let timing = UISpringTimingParameters(
            mass: 1, stiffness: w * w, damping: 2 * 0.88 * w, initialVelocity: CGVector(dx: velocity, dy: velocity))
        let a = UIViewPropertyAnimator(duration: 0, timingParameters: timing)
        a.addAnimations(change)
        if let done { a.addCompletion { _ in done() } }
        a.startAnimation()
    }
}

/// Key ticks have to land with the press, so the engine and its patterns are ready before the first one.
final class Haptics {
    static let shared = Haptics()

    private var engine: CHHapticEngine?
    private var tickPlayer, lockPlayer, successPlayer: CHHapticPatternPlayer?

    func warm() {
        guard CHHapticEngine.capabilitiesForHardware().supportsHaptics else { return }
        if engine == nil {
            engine = try? CHHapticEngine()
            engine?.playsHapticsOnly = true
            engine?.resetHandler = { [weak self] in DispatchQueue.main.async { self?.start() } }
        }
        start()
    }

    private func start() {
        try? engine?.start()
        tickPlayer = player([(0, 0.35, 0.9)])
        lockPlayer = player([(0, 0.55, 0.9), (0.045, 0.75, 0.9)])
        successPlayer = player([(0, 0.5, 0.4), (0.09, 0.9, 0.6)])
    }

    private func player(_ hits: [(at: Double, intensity: Float, sharpness: Float)]) -> CHHapticPatternPlayer? {
        let events = hits.map {
            CHHapticEvent(
                eventType: .hapticTransient,
                parameters: [
                    .init(parameterID: .hapticIntensity, value: $0.intensity),
                    .init(parameterID: .hapticSharpness, value: $0.sharpness),
                ], relativeTime: $0.at)
        }
        return (try? CHHapticPattern(events: events, parameters: [])).flatMap { try? engine?.makePlayer(with: $0) }
    }

    func tick() { try? tickPlayer?.start(atTime: CHHapticTimeImmediate) }
    func lock() { try? lockPlayer?.start(atTime: CHHapticTimeImmediate) }
    func success() { try? successPlayer?.start(atTime: CHHapticTimeImmediate) }
}
#endif
