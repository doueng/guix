#if canImport(UIKit)
import AgentsCore
import UIKit

/// Text that can be selected, with every T#, doc and web address in it a link.
final class ProseView: UITextView, UITextViewDelegate {
    var onLink: ((TermLink.Target) -> Void)?
    private var targets: [TermLink.Target] = []

    init(scrolls: Bool = false) {
        super.init(frame: .zero, textContainer: nil)
        isEditable = false
        isScrollEnabled = scrolls
        backgroundColor = .clear
        textContainerInset = .zero
        textContainer.lineFragmentPadding = 0
        showsVerticalScrollIndicator = false
        linkTextAttributes = [.foregroundColor: Ink.teal, .underlineStyle: NSUnderlineStyle.single.rawValue]
        delegate = self
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ text: NSAttributedString) {
        let out = NSMutableAttributedString(attributedString: text)
        targets = []
        // Offsets count scalars there and UTF-16 units here.
        let scalars = Array(text.string.unicodeScalars)
        var at = 0, units = 0
        for (range, target) in TermLink.find(scalars: scalars.map(\.value)) where range.lowerBound >= at {
            units += scalars[at..<range.lowerBound].reduce(0) { $0 + UTF16.width($1) }
            let length = scalars[range].reduce(0) { $0 + UTF16.width($1) }
            out.addAttribute(.link, value: URL(string: "agents-link:\(targets.count)")!, range: NSRange(location: units, length: length))
            targets.append(target)
            at = range.upperBound
            units += length
        }
        attributedText = out
    }

    func textView(_ v: UITextView, primaryActionFor item: UITextItem, defaultAction: UIAction) -> UIAction? {
        guard case .link(let url) = item.content else { return defaultAction }
        guard url.scheme == "agents-link", let i = Int(url.absoluteString.dropFirst("agents-link:".count)), targets.indices.contains(i) else {
            return defaultAction
        }
        let target = targets[i]
        return UIAction { [weak self] _ in self?.onLink?(target) }
    }
}

enum Editorial {
    static func paragraph(_ size: CGFloat, leading: CGFloat = 1.32) -> NSParagraphStyle {
        let p = NSMutableParagraphStyle()
        p.lineHeightMultiple = leading * 0.84
        p.paragraphSpacing = size * 0.5
        return p
    }

    /// Markdown as an article: serif prose, black heads, and code in colour on wheat.
    static func markdown(_ text: String, size: CGFloat = 17) -> NSAttributedString {
        let out = NSMutableAttributedString()
        var fence: CodeLanguage?
        for line in text.split(separator: "\n", omittingEmptySubsequences: false) {
            let bare = line.drop { $0 == " " }
            if bare.hasPrefix("```") {
                fence = fence == nil ? CodeLanguage(path: "x." + bare.dropFirst(3)) : nil
                continue
            }
            if let fence {
                let code = NSMutableAttributedString(attributedString: Code.highlighted(String(line) + "\n", fence, font: Face.mono(size - 4)))
                code.addAttribute(.backgroundColor, value: Ink.wheat, range: NSRange(location: 0, length: code.length))
                out.append(code)
                continue
            }
            let level = bare.prefix { $0 == "#" }.count
            let isHead = (1...6).contains(level) && bare.dropFirst(level).hasPrefix(" ")
            let isItem = bare.hasPrefix("- ") || bare.hasPrefix("* ")
            let said = isHead ? String(bare.dropFirst(level + 1)) : isItem ? "•  " + bare.dropFirst(2) : String(line)
            let font = isHead ? Face.serif(size + CGFloat(max(1, 5 - level)), .semibold) : Face.serif(size)
            out.append(inline(said, font, isHead ? Ink.black : Ink.ink))
            out.append(NSAttributedString(string: "\n", attributes: [.font: font, .paragraphStyle: paragraph(size)]))
        }
        return out
    }

    private static func inline(_ text: String, _ font: UIFont, _ color: UIColor) -> NSAttributedString {
        let plain: [NSAttributedString.Key: Any] = [.font: font, .foregroundColor: color, .paragraphStyle: paragraph(font.pointSize)]
        guard let parsed = try? AttributedString(markdown: text, options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace)) else {
            return NSAttributedString(string: text, attributes: plain)
        }
        let out = NSMutableAttributedString()
        for run in parsed.runs {
            var a = plain
            let intent = run.inlinePresentationIntent ?? []
            if intent.contains(.code) {
                a[.font] = Face.mono(font.pointSize - 2)
                a[.backgroundColor] = Ink.wheat
            } else {
                var traits: UIFontDescriptor.SymbolicTraits = []
                if intent.contains(.stronglyEmphasized) { traits.insert(.traitBold) }
                if intent.contains(.emphasized) { traits.insert(.traitItalic) }
                if !traits.isEmpty, let d = font.fontDescriptor.withSymbolicTraits(traits) { a[.font] = UIFont(descriptor: d, size: 0) }
            }
            if let link = run.link { a[.link] = link }
            out.append(NSAttributedString(string: String(parsed[run.range].characters), attributes: a))
        }
        return out
    }
}
#endif
