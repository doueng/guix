#if canImport(UIKit) && canImport(WebKit)
import AgentsCore
import AgentsMetal
import UIKit
import WebKit

/// The explainers on the laptop, newest first.
final class DocsViewController: UIViewController, DockPage, UITableViewDataSource, UITableViewDelegate, UISearchTextFieldDelegate {
    private let model: AppModel
    private var docs: [DocInfo] = [] { didSet { reload() } }
    private var shown: [DocInfo] = []
    private var problem: String?
    private let search = UISearchTextField()
    private let table = UITableView()

    init(model: AppModel) {
        self.model = model
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    var orb: (icon: String, label: String, act: () -> Void)? { ("magnifyingglass", "Search docs", { [weak self] in self?.search.becomeFirstResponder() }) }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Ink.paper
        let back = Make.button("", icon: "chevron.left", .plain(Ink.teal)) { [weak self] in self?.navigationController?.popViewController(animated: true) }
        back.accessibilityLabel = "Back"
        let masthead = Make.label("Docs", Face.serif(28), Ink.black)
        masthead.accessibilityTraits = .header
        let head = Make.stack(.horizontal, 2, align: .center, [back, masthead, Make.gap()])
        search.placeholder = "Search docs"
        search.font = Face.ui(16)
        search.backgroundColor = Ink.wheat
        search.tintColor = Ink.claret
        search.delegate = self
        search.addAction(UIAction { [weak self] _ in self?.reload() }, for: .editingChanged)
        let rule = Make.rule(Ink.black, 1)
        view.add(head, search, rule, table)
        table.dataSource = self
        table.delegate = self
        table.backgroundColor = .clear
        table.separatorStyle = .none
        table.rowHeight = UITableView.automaticDimension
        table.estimatedRowHeight = 90
        table.keyboardDismissMode = .onDrag
        table.showsVerticalScrollIndicator = false
        table.register(DocCell.self, forCellReuseIdentifier: "doc")
        table.register(UITableViewCell.self, forCellReuseIdentifier: "note")
        NSLayoutConstraint.activate([
            head.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 4),
            head.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 4),
            head.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            search.topAnchor.constraint(equalTo: head.bottomAnchor, constant: 6),
            search.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            search.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            search.heightAnchor.constraint(equalToConstant: 44),
            rule.topAnchor.constraint(equalTo: search.bottomAnchor, constant: 12),
            rule.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            rule.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            table.topAnchor.constraint(equalTo: rule.bottomAnchor),
            table.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            table.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            table.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        docs = DocShelf.listing(model)
        DocShelf.refresh(model) { [weak self] result in
            switch result {
            case .success(let list): self?.docs = list
            case .failure(let r):
                self?.problem = r.message
                self?.reload()
            }
        }
    }

    private func reload() {
        shown = docs.filter { $0.matches(search.text ?? "") }
        table.reloadData()
    }

    func textFieldShouldReturn(_ f: UITextField) -> Bool { f.resignFirstResponder() }

    func tableView(_ t: UITableView, numberOfRowsInSection section: Int) -> Int { max(1, shown.count) }

    func tableView(_ t: UITableView, cellForRowAt at: IndexPath) -> UITableViewCell {
        guard !shown.isEmpty else {
            let cell = t.dequeueReusableCell(withIdentifier: "note", for: at)
            var c = cell.defaultContentConfiguration()
            c.text = docs.isEmpty ? problem ?? "Loading" : "No doc matches"
            c.textProperties.font = Face.serif(16)
            c.textProperties.color = Ink.muted
            cell.contentConfiguration = c
            cell.backgroundColor = .clear
            cell.selectionStyle = .none
            return cell
        }
        let cell = t.dequeueReusableCell(withIdentifier: "doc", for: at) as! DocCell
        cell.show(shown[at.row])
        return cell
    }

    func tableView(_ t: UITableView, didSelectRowAt at: IndexPath) {
        guard shown.indices.contains(at.row) else { return }
        navigationController?.pushViewController(DocReaderViewController(model: model, path: shown[at.row].path), animated: true)
    }
}

final class DocCell: UITableViewCell {
    private let name = Make.label("", Face.serif(18), Ink.black, lines: 2)
    private let about = Make.label("", Face.ui(14), Ink.muted, lines: 2)
    private let source = Make.label("", Face.mono(11.5), Ink.muted)
    private let age = Make.label("", Face.mono(12), Ink.muted)

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        backgroundColor = .clear
        selectionStyle = .none
        source.lineBreakMode = .byTruncatingHead
        age.setContentCompressionResistancePriority(.required, for: .horizontal)
        let foot = Make.stack(.horizontal, 10, align: .firstBaseline, [source, Make.gap(), age])
        let stack = Make.stack(.vertical, 5, [name, about, foot])
        let rule = Make.rule()
        contentView.add(stack, rule)
        stack.fill(contentView, UIEdgeInsets(top: 14, left: 16, bottom: 14, right: 16))
        NSLayoutConstraint.activate([
            rule.leadingAnchor.constraint(equalTo: stack.leadingAnchor),
            rule.trailingAnchor.constraint(equalTo: stack.trailingAnchor),
            rule.bottomAnchor.constraint(equalTo: contentView.bottomAnchor),
        ])
        accessibilityTraits = .button
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func show(_ d: DocInfo) {
        name.text = d.title
        about.text = d.description
        about.isHidden = d.description.isEmpty
        let s = NSMutableAttributedString(
            string: d.thread.isEmpty ? "" : d.thread + " ", attributes: [.font: Face.mono(11.5, bold: true), .foregroundColor: Ink.claret])
        s.append(NSAttributedString(string: DocShelf.short(d.path), attributes: [.font: Face.mono(11.5), .foregroundColor: Ink.muted]))
        source.attributedText = s
        age.text = Time.age(Date().timeIntervalSince1970 * 1000 - d.modifiedMs)
    }
}

/// The last listing and the pages already read, kept so that both open without the laptop.
enum DocShelf {
    private static func file(_ model: AppModel, _ name: String) -> URL {
        let folder = model.caches.appendingPathComponent("docs", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        // File names stop at 255 bytes; the end of a path is what tells two docs apart.
        let plain = name.unicodeScalars.map { $0.isASCII && $0 != "/" ? Character($0) : "_" }
        return folder.appendingPathComponent(String(plain.suffix(200)))
    }

    private static func parse(_ bytes: [UInt8]) -> [DocInfo] { (JSON(bytes)?.array ?? []).map(DocInfo.init) }

    static func listing(_ model: AppModel) -> [DocInfo] {
        (try? Data(contentsOf: file(model, "listing.json"))).map { parse([UInt8]($0)) } ?? []
    }

    static func refresh(_ model: AppModel, done: @escaping (Result<[DocInfo], Refusal>) -> Void) {
        model.ask(.docs) { result in
            done(
                result.map { bytes in
                    try? Data(bytes).write(to: file(model, "listing.json"), options: .atomic)
                    return parse(bytes)
                })
        }
    }

    static func page(_ model: AppModel, _ path: String) -> Data? { try? Data(contentsOf: file(model, path)) }

    static func fetch(_ model: AppModel, _ path: String, done: @escaping (Result<Data, Refusal>) -> Void) {
        model.ask(.doc(path)) { result in
            done(
                result.map { bytes in
                    try? Data(bytes).write(to: file(model, path), options: .atomic)
                    return Data(bytes)
                })
        }
    }

    static func short(_ path: String) -> String {
        path.replacingOccurrences(of: "^/home/[^/]+/(guix/)?", with: "", options: .regularExpression)
    }
}

/// One explainer, set as the rest of the app is, with nothing over it but glass corners and a pill.
final class DocReaderViewController: UIViewController, DockPage, WKNavigationDelegate, UIScrollViewDelegate {
    private let model: AppModel
    /// Absolute on the laptop, or as a thread or terminal wrote it.
    private var path: String
    private var html: Data?
    private var web: WKWebView!
    private let note = Make.label("Loading", Face.serif(17), Ink.muted, lines: 0)
    private let pill = GlassChrome(.capsule)
    private let contents = Make.button("Contents", icon: "chevron.down", .plain(Ink.ink), font: Face.ui(15, .medium)) {}
    private var pillAway = false

    init(model: AppModel, path: String) {
        self.model = model
        self.path = path
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    var hidesDock: Bool { true }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Ink.paper
        let setup = WKWebViewConfiguration()
        setup.websiteDataStore = .nonPersistent()
        web = WKWebView(frame: .zero, configuration: setup)
        web.navigationDelegate = self
        web.isOpaque = false
        web.backgroundColor = Ink.paper
        web.isFindInteractionEnabled = true
        web.scrollView.delegate = self
        web.scrollView.showsVerticalScrollIndicator = false
        web.scrollView.contentInset = UIEdgeInsets(top: 58, left: 0, bottom: 72, right: 0)
        if let zoom = model[setting: "doc-zoom"].flatMap(Double.init) { web.pageZoom = zoom }

        let back = Make.glassButton("Docs", icon: "chevron.left") { [weak self] in self?.navigationController?.popViewController(animated: true) }
        let size = Make.glassButton("Aa", font: Face.serif(17)) { [weak self] in self?.nextSize() }
        contents.configuration?.imagePlacement = .trailing
        contents.configuration?.preferredSymbolConfigurationForImage = .init(pointSize: 11, weight: .semibold)
        contents.showsMenuAsPrimaryAction = true
        contents.isEnabled = false
        let find = Make.button("", icon: "magnifyingglass", .plain(Ink.ink)) { [weak self] in
            self?.web.findInteraction?.presentFindNavigator(showingReplace: false)
        }
        find.accessibilityLabel = "Search this doc"
        let share = Make.button("", icon: "square.and.arrow.up", .plain(Ink.ink)) {}
        share.accessibilityLabel = "Share"
        share.addAction(UIAction { [weak self, weak share] _ in self?.share(from: share) }, for: .touchUpInside)
        let row = Make.stack(.horizontal, 4, align: .center, [contents, find, share])
        pill.contentView.add(row)
        row.fill(pill.contentView, UIEdgeInsets(top: 2, left: 8, bottom: 2, right: 8))

        view.add(web, note, back, size, pill)
        web.fill(view)
        let safe = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            note.topAnchor.constraint(equalTo: safe.topAnchor, constant: 72),
            note.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 18),
            note.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -18),
            back.topAnchor.constraint(equalTo: safe.topAnchor, constant: 6),
            back.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 12),
            size.topAnchor.constraint(equalTo: back.topAnchor),
            size.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -12),
            pill.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            pill.bottomAnchor.constraint(equalTo: safe.bottomAnchor, constant: -8),
        ])
        let known = DocShelf.listing(model)
        if resolve(in: known) { load() } else {
            DocShelf.refresh(model) { [weak self] result in
                guard let self else { return }
                if case .success(let list) = result, resolve(in: list) { load() } else { note.text = "No doc at \(path)" }
            }
        }
    }

    /// The laptop serves only the exact paths it listed, and links are often written from a repo's root.
    private func resolve(in list: [DocInfo]) -> Bool {
        if path.hasPrefix("/") { return true }
        let tail = "/" + path.trimmingCharacters(in: CharacterSet(charactersIn: "./~"))
        guard let d = list.first(where: { $0.path.hasSuffix(tail) }) else { return false }
        path = d.path
        return true
    }

    private func load() {
        if let kept = DocShelf.page(model, path) { show(kept) }
        DocShelf.fetch(model, path) { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let page): if page != html { show(page) }
            case .failure(let r): if html == nil { note.text = r.message }
            }
        }
    }

    private func show(_ page: Data) {
        html = page
        note.isHidden = true
        let info = DocShelf.listing(model).first { $0.path == path }
        let day = info.map { Date(timeIntervalSince1970: $0.modifiedMs / 1000).formatted(.dateTime.month(.abbreviated).day()) } ?? ""
        web.configuration.userContentController.removeAllUserScripts()
        web.configuration.userContentController.addUserScript(
            WKUserScript(
                source: DocStyle.script(thread: info?.thread ?? "", source: DocShelf.short(path), day: day), injectionTime: .atDocumentEnd, forMainFrameOnly: true))
        web.loadHTMLString(DocStyle.sealed(String(decoding: page, as: UTF8.self)), baseURL: URL(fileURLWithPath: path))
    }

    private func nextSize() {
        let sizes = [1.0, 1.15, 1.3, 0.9]
        let at = sizes.firstIndex { abs($0 - Double(web.pageZoom)) < 0.01 } ?? 0
        let next = sizes[(at + 1) % sizes.count]
        web.pageZoom = next
        model[setting: "doc-zoom"] = String(next)
    }

    private func share(from button: UIView?) {
        guard let html else { return }
        let file = FileManager.default.temporaryDirectory.appendingPathComponent((path as NSString).lastPathComponent)
        guard (try? html.write(to: file, options: .atomic)) != nil else { return }
        let sheet = UIActivityViewController(activityItems: [file], applicationActivities: nil)
        sheet.popoverPresentationController?.sourceView = button
        present(sheet, animated: true)
    }

    // MARK: the page

    func webView(_ w: WKWebView, didFinish navigation: WKNavigation!) {
        w.evaluateJavaScript("[...document.querySelectorAll('h2')].map(h => h.textContent.trim())") { [weak self] found, _ in
            guard let self, let heads = found as? [String] else { return }
            contents.isEnabled = !heads.isEmpty
            contents.menu = UIMenu(
                children: heads.enumerated().map { i, head in
                    UIAction(title: head) { [weak self] _ in self?.go(to: i) }
                })
        }
    }

    private func go(to heading: Int) {
        web.evaluateJavaScript("document.querySelectorAll('h2')[\(heading)].getBoundingClientRect().top + window.scrollY") { [weak self] at, _ in
            guard let self, let y = at as? Double else { return }
            let s = web.scrollView, least = -s.adjustedContentInset.top
            let most = max(least, s.contentSize.height + s.adjustedContentInset.bottom - s.bounds.height)
            s.setContentOffset(CGPoint(x: 0, y: min(most, max(least, y * s.zoomScale + least))), animated: false)
        }
    }

    func webView(_ w: WKWebView, decidePolicyFor action: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard action.navigationType == .linkActivated, let url = action.request.url else { return decisionHandler(.allow) }
        if url.isFileURL {
            if url.path == path { return decisionHandler(.allow) }
            if url.pathExtension == "html" { dock?.open(.doc(url.path)) }
        } else {
            dock?.open(.url(url.absoluteString))
        }
        decisionHandler(.cancel)
    }

    /// The pill leaves on the way down and is back with the first pull up.
    func scrollViewDidScroll(_ s: UIScrollView) {
        guard s.isDragging else { return }
        let speed = s.panGestureRecognizer.velocity(in: view).y
        let atTop = s.contentOffset.y <= -s.adjustedContentInset.top
        let away = atTop ? false : abs(speed) < 60 ? pillAway : speed < 0
        guard away != pillAway else { return }
        pillAway = away
        Spring.run { [self] in pill.transform = away ? CGAffineTransform(translationX: 0, y: 130) : .identity }
    }
}
#endif
