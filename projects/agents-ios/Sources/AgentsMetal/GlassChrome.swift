#if canImport(UIKit)
import AgentsCore
import UIKit

extension UIColor {
    public convenience init(_ c: RGB, alpha: Double = 1) {
        self.init(red: c.red, green: c.green, blue: c.blue, alpha: alpha)
    }
}

/// Floating chrome of warm Liquid Glass. Content goes in `contentView`; paper stays below it.
///
/// iOS 26 draws the material itself. Before that a blur, the same tint and a drawn rim stand in.
public final class GlassChrome: UIView {
    public enum Shape { case capsule, rounded(CGFloat) }

    public var contentView: UIView { effectView.contentView }

    private let effectView: UIVisualEffectView
    private let shape: Shape
    private let tint = UIView()
    private let rim = CAGradientLayer()
    private let rimMask = CAShapeLayer()
    private let drawsRim: Bool

    /// `dark` is the undo pill's ink glass.
    public init(_ shape: Shape, dark: Bool = false, interactive: Bool = false) {
        self.shape = shape
        let color = dark ? UIColor(Paper.ink, alpha: 0.86) : UIColor(Paper.glass, alpha: Paper.glassAlpha)
        if #available(iOS 26.0, *), !UIAccessibility.isReduceTransparencyEnabled {
            let glass = UIGlassEffect(style: .regular)
            glass.tintColor = color
            glass.isInteractive = interactive
            effectView = UIVisualEffectView(effect: glass)
            drawsRim = false
        } else {
            effectView = UIVisualEffectView(effect: UIBlurEffect(style: dark ? .systemThinMaterialDark : .systemThinMaterialLight))
            drawsRim = true
        }
        super.init(frame: .zero)
        effectView.frame = bounds
        effectView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        addSubview(effectView)
        guard drawsRim else { return }

        tint.backgroundColor = UIAccessibility.isReduceTransparencyEnabled ? color.withAlphaComponent(1) : color
        tint.isUserInteractionEnabled = false
        tint.frame = bounds
        tint.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        effectView.contentView.addSubview(tint)
        // The light comes from the top left and is gone before the far corner.
        rim.colors = [
            UIColor(white: 1, alpha: dark ? 0.35 : Paper.rimAlpha).cgColor, UIColor(white: 1, alpha: 0.12).cgColor,
            UIColor(Paper.rule, alpha: 0.5).cgColor,
        ]
        rim.locations = [0, 0.45, 1]
        rim.startPoint = CGPoint(x: 0, y: 0)
        rim.endPoint = CGPoint(x: 1, y: 1)
        rimMask.fillColor = nil
        rimMask.strokeColor = UIColor.black.cgColor
        rimMask.lineWidth = 1
        rim.mask = rimMask
        layer.addSublayer(rim)
        layer.shadowColor = UIColor(Paper.ink).cgColor
        layer.shadowOpacity = 0.14
        layer.shadowRadius = 14
        layer.shadowOffset = CGSize(width: 0, height: 5)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    public override func layoutSubviews() {
        super.layoutSubviews()
        let radius: CGFloat =
            switch shape {
            case .capsule: bounds.height / 2
            case .rounded(let r): min(r, bounds.height / 2)
            }
        effectView.layer.cornerCurve = .continuous
        effectView.layer.cornerRadius = radius
        if #available(iOS 26.0, *), !drawsRim {
            effectView.cornerConfiguration = .corners(radius: .fixed(radius))
            return
        }
        effectView.clipsToBounds = true
        let edge = UIBezierPath(roundedRect: bounds.insetBy(dx: 0.5, dy: 0.5), cornerRadius: radius - 0.5).cgPath
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        rim.frame = bounds
        rimMask.path = edge
        layer.shadowPath = edge
        CATransaction.commit()
    }
}
#endif
