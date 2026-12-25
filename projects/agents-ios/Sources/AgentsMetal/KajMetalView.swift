#if canImport(Metal) && canImport(UIKit)
import AgentsCore
import Metal
import QuartzCore
import UIKit

private struct TermUniforms {
    var viewport: SIMD2<Float>
    var origin: SIMD2<Float>
    var cell: SIMD2<Float>
    var line: Float
    var slotsPerRow: UInt16
}

/// A Kaj pane on ivory paper: one instanced draw per frame, and no frame when nothing changed.
public final class KajMetalView: UIView, UIScrollViewDelegate {
    public enum Reflow: String, Sendable { case wrap, columns }

    public var onLink: ((TermLink.Target) -> Void)?
    /// A tap beside every link.
    public var onTap: (() -> Void)?
    /// A long press, with the row's text.
    public var onHold: ((String) -> Void)?

    public var reflow: Reflow = .wrap {
        didSet { if reflow != oldValue { relayout() } }
    }
    public var pointSize: CGFloat = 13 {
        didSet { if pointSize != oldValue { rebuildAtlas() } }
    }

    public override class var layerClass: AnyClass { CAMetalLayer.self }
    private var metal: CAMetalLayer { layer as! CAMetalLayer }

    private var gpuTimes: [Double] = []

    private let device: MTLDevice
    private let commands: MTLCommandQueue
    private let pipeline: MTLRenderPipelineState
    private let cache: URL?
    private var atlas: GlyphAtlas?

    /// The GPU may still read two frames while the third is written.
    private static let inFlight = 3
    private let free = DispatchSemaphore(value: inFlight)
    private var buffers: [MTLBuffer?] = Array(repeating: nil, count: inFlight)
    private var turn = 0

    private var grid: TermGrid?
    private var overlay: PredictEcho.Overlay?
    private var links: [TermLink] = []
    private var layout: TermLayout?
    private var link: CADisplayLink?
    private var dirty = false
    private let scroller = UIScrollView()

    public init?(cache: URL?) {
        guard let device = MTLCreateSystemDefaultDevice(), let commands = device.makeCommandQueue(),
            let source = Bundle.module.url(forResource: "TermShaders", withExtension: "metal"),
            let text = try? String(contentsOf: source, encoding: .utf8),
            let library = try? device.makeLibrary(source: text, options: nil)
        else { return nil }
        let d = MTLRenderPipelineDescriptor()
        d.vertexFunction = library.makeFunction(name: "term_vertex")
        d.fragmentFunction = library.makeFunction(name: "term_fragment")
        d.colorAttachments[0].pixelFormat = .bgra8Unorm
        guard let pipeline = try? device.makeRenderPipelineState(descriptor: d) else { return nil }
        self.device = device
        self.commands = commands
        self.pipeline = pipeline
        self.cache = cache
        super.init(frame: .zero)

        backgroundColor = UIColor(Paper.ivory)
        metal.device = device
        metal.pixelFormat = .bgra8Unorm
        metal.framebufferOnly = true
        metal.isOpaque = true
        metal.presentsWithTransaction = false
        metal.maximumDrawableCount = 3

        scroller.delegate = self
        scroller.backgroundColor = .clear
        scroller.showsVerticalScrollIndicator = false
        scroller.showsHorizontalScrollIndicator = false
        scroller.contentInsetAdjustmentBehavior = .never
        scroller.keyboardDismissMode = .interactive
        addSubview(scroller)
        scroller.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped)))
        scroller.addGestureRecognizer(UILongPressGestureRecognizer(target: self, action: #selector(held)))
        isAccessibilityElement = true
        accessibilityTraits = [.staticText, .updatesFrequently]
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    public override var accessibilityValue: String? {
        get { grid?.lines().joined(separator: "\n") }
        set {}
    }

    // MARK: content

    public func show(_ grid: TermGrid, overlay: PredictEcho.Overlay?) {
        let old = self.grid
        self.grid = grid
        self.overlay = overlay
        if old?.gen != grid.gen || old?.pane != grid.pane { links = TermLink.find(in: grid) }
        relayout(follow: old?.pane != grid.pane || atBottom)
    }

    public var dimensions: (cols: Int, rows: Int) { (grid?.cols ?? 0, grid?.rows ?? 0) }
    public var visibleText: String { grid?.lines().joined(separator: "\n") ?? "" }

    /// The median and the slowest hundredth of recent frames, on the GPU.
    public var gpuMilliseconds: (p50: Double, p99: Double)? {
        guard !gpuTimes.isEmpty else { return nil }
        let s = gpuTimes.sorted()
        return (s[s.count / 2], s[min(s.count - 1, s.count * 99 / 100)])
    }

    public func scrollPageUp() {
        var at = scroller.contentOffset
        at.y = max(0, at.y - bounds.height * 0.8)
        scroller.setContentOffset(at, animated: false)
    }

    private var scale: CGFloat { metal.contentsScale }
    private var cellSize: CGSize {
        CGSize(width: CGFloat(atlas?.cellWidth ?? 1) / scale, height: CGFloat(atlas?.cellHeight ?? 1) / scale)
    }
    private var atBottom: Bool {
        scroller.contentOffset.y >= scroller.contentSize.height - scroller.bounds.height - cellSize.height
    }

    private func rebuildAtlas() {
        atlas?.save()
        atlas = GlyphAtlas(device: device, pointSize: pointSize, scale: scale, cache: cache)
        relayout()
    }

    private func relayout(follow: Bool = true) {
        guard let grid, atlas != nil, bounds.width > 0 else { return }
        let fits = max(1, Int((bounds.width - Self.margin * 2) / cellSize.width))
        let next = TermLayout(grid: grid, wrapAt: reflow == .wrap ? fits : nil)
        layout = next
        scroller.contentSize = CGSize(
            width: reflow == .wrap ? bounds.width : CGFloat(next.width) * cellSize.width + Self.margin * 2,
            height: CGFloat(next.lines.count) * cellSize.height + Self.margin * 2)
        if follow, !scroller.isTracking, !scroller.isDecelerating {
            scroller.contentOffset.y = max(0, scroller.contentSize.height - scroller.bounds.height)
        }
        setNeedsFrame()
    }

    private static let margin: CGFloat = 8

    public override func layoutSubviews() {
        super.layoutSubviews()
        let scale = window?.screen.nativeScale ?? traitCollection.displayScale
        let changed = metal.contentsScale != scale || atlas == nil
        metal.contentsScale = scale
        metal.drawableSize = CGSize(
            width: (bounds.width * scale).rounded(), height: (bounds.height * scale).rounded())
        scroller.frame = bounds
        if changed { rebuildAtlas() } else { relayout() }
    }

    // MARK: frames

    public override func didMoveToWindow() {
        super.didMoveToWindow()
        link?.invalidate()
        link = nil
        guard window != nil else {
            atlas?.save()
            return
        }
        let l = CADisplayLink(target: self, selector: #selector(frame(_:)))
        l.preferredFrameRateRange = CAFrameRateRange(minimum: 80, maximum: 120, preferred: 120)
        l.isPaused = !dirty
        l.add(to: .main, forMode: .common)
        link = l
    }

    private func setNeedsFrame() {
        dirty = true
        link?.isPaused = false
    }

    public func scrollViewDidScroll(_ scrollView: UIScrollView) { setNeedsFrame() }

    @objc private func frame(_ link: CADisplayLink) {
        guard dirty else {
            link.isPaused = true
            return
        }
        if draw() { dirty = false }
    }

    /// Whether the frame was sent; a busy GPU leaves it for the next tick rather than stall the thumb.
    private func draw() -> Bool {
        guard let grid, let layout, let atlas, metal.drawableSize.width > 0 else { return true }
        guard free.wait(timeout: .now()) == .success else { return false }
        let need = max(1, layout.lines.count * layout.width)
        turn = (turn + 1) % Self.inFlight
        if (buffers[turn]?.length ?? 0) < need * MemoryLayout<GpuCell>.stride {
            buffers[turn] = device.makeBuffer(length: need * MemoryLayout<GpuCell>.stride * 5 / 4, options: .storageModeShared)
        }
        guard let buffer = buffers[turn], let drawable = metal.nextDrawable(), let work = commands.makeCommandBuffer() else {
            free.signal()
            return false
        }
        let room = UnsafeMutableBufferPointer(
            start: buffer.contents().bindMemory(to: GpuCell.self, capacity: need), count: need)
        let generation = atlas.generation
        var count = fill(room, layout, grid, atlas)
        // The atlas ran full halfway, so the cells before that name old slots.
        if atlas.generation != generation { count = fill(room, layout, grid, atlas) }

        let pass = MTLRenderPassDescriptor()
        pass.colorAttachments[0].texture = drawable.texture
        pass.colorAttachments[0].loadAction = .clear
        pass.colorAttachments[0].storeAction = .store
        pass.colorAttachments[0].clearColor = MTLClearColor(
            red: Paper.ivory.red, green: Paper.ivory.green, blue: Paper.ivory.blue, alpha: 1)
        guard let encoder = work.makeRenderCommandEncoder(descriptor: pass) else {
            free.signal()
            return false
        }
        var uniforms = TermUniforms(
            viewport: SIMD2(Float(metal.drawableSize.width), Float(metal.drawableSize.height)),
            origin: SIMD2(pixel(Self.margin - scroller.contentOffset.x), pixel(Self.margin - scroller.contentOffset.y)),
            cell: SIMD2(Float(atlas.cellWidth), Float(atlas.cellHeight)), line: Float(max(1, (scale / 2).rounded())),
            slotsPerRow: UInt16(atlas.slotsPerRow))
        encoder.setRenderPipelineState(pipeline)
        encoder.setVertexBuffer(buffer, offset: 0, index: 0)
        encoder.setVertexBytes(&uniforms, length: MemoryLayout<TermUniforms>.stride, index: 1)
        encoder.setFragmentBytes(&uniforms, length: MemoryLayout<TermUniforms>.stride, index: 1)
        encoder.setFragmentTexture(atlas.texture, index: 0)
        if count > 0 { encoder.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4, instanceCount: count) }
        encoder.endEncoding()
        work.present(drawable)
        work.addCompletedHandler { [weak self, free] done in
            free.signal()
            let ms = (done.gpuEndTime - done.gpuStartTime) * 1000
            DispatchQueue.main.async {
                guard let self else { return }
                self.gpuTimes.insert(ms, at: 0)
                if self.gpuTimes.count > 240 { self.gpuTimes.removeLast() }
            }
        }
        work.commit()
        return true
    }

    private func fill(
        _ room: UnsafeMutableBufferPointer<GpuCell>, _ layout: TermLayout, _ grid: TermGrid, _ atlas: GlyphAtlas
    ) -> Int {
        // The empty cell after a wide glyph shows that glyph's right half.
        var half: UInt16 = 0
        return layout.fill(room, grid: grid, overlay: overlay, links: links) { scalar, attrs in
            if scalar == 0 {
                defer { half = 0 }
                return half
            }
            let (slot, wide) = atlas.slot(scalar, bold: attrs.contains(.bold), italic: attrs.contains(.italic))
            half = wide ? slot + 1 : 0
            return slot
        }
    }

    private func pixel(_ points: CGFloat) -> Float { Float((points * scale).rounded()) }

    // MARK: touch

    private func cell(at point: CGPoint) -> (x: Int, y: Int)? {
        let p = CGPoint(x: point.x - Self.margin, y: point.y - Self.margin)
        guard p.x >= 0, p.y >= 0 else { return nil }
        return layout?.source(column: Int(p.x / cellSize.width), line: Int(p.y / cellSize.height))
    }

    @objc private func tapped(_ g: UITapGestureRecognizer) {
        let p = g.location(in: scroller)
        // A thumb is wider than a character, so the rows beside it count too.
        for dy in [0, -8, 8] as [CGFloat] {
            if let (x, y) = cell(at: CGPoint(x: p.x, y: p.y + dy)),
                let hit = links.first(where: { $0.row == y && $0.columns.contains(x) })
            {
                onLink?(hit.target)
                return
            }
        }
        onTap?()
    }

    @objc private func held(_ g: UILongPressGestureRecognizer) {
        guard g.state == .began, let grid, let (_, y) = cell(at: g.location(in: scroller)) else { return }
        let lines = grid.lines()
        if lines.indices.contains(y) { onHold?(lines[y]) }
    }
}
#endif
