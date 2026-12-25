#if canImport(Metal) && canImport(UIKit)
import AgentsCore
import CoreText
import Foundation
import Metal
import UIKit

/// JetBrains Mono as coverage in one 2048x2048 texture, one cell-sized slot per glyph.
///
/// The bitmap lives in a mapped cache file, so a launch after the first finds its glyphs drawn.
public final class GlyphAtlas {
    public static let side = 2048

    public let pointSize: CGFloat
    /// Whole pixels, so a glyph is read texel for pixel and never resampled.
    public let cellWidth: Int
    public let cellHeight: Int
    public let texture: MTLTexture
    /// Grows when the atlas ran full and began again: every slot given out before is void.
    public private(set) var generation = 0

    public var slotsPerRow: Int { Self.side / cellWidth }
    private var capacity: Int { min(Int(UInt16.max), slotsPerRow * (Self.side / cellHeight)) }

    private let fonts: [CTFont]
    private let baseline: CGFloat
    private let pixels: UnsafeMutablePointer<UInt8>
    private let index: URL?
    private var slots: [UInt64: UInt16] = [:]
    private var next = 1
    private var saved = 0

    public init?(device: MTLDevice, pointSize: CGFloat, scale: CGFloat, cache: URL?) {
        let size = pointSize * scale
        fonts = ["JetBrainsMono-Regular", "JetBrainsMono-Bold", "JetBrainsMono-Italic", "JetBrainsMono-BoldItalic"].map {
            CTFontCreateWithName($0 as CFString, size, nil)
        }
        self.pointSize = pointSize
        var m: UniChar = 0x4D, glyph: CGGlyph = 0, advance = CGSize.zero
        CTFontGetGlyphsForCharacters(fonts[0], &m, &glyph, 1)
        CTFontGetAdvancesForGlyphs(fonts[0], .horizontal, &glyph, &advance, 1)
        cellWidth = max(1, Int(advance.width.rounded()))
        cellHeight = max(1, Int((CTFontGetAscent(fonts[0]) + CTFontGetDescent(fonts[0])).rounded(.up)))
        baseline = CTFontGetDescent(fonts[0]).rounded()

        let d = MTLTextureDescriptor.texture2DDescriptor(
            pixelFormat: .r8Unorm, width: Self.side, height: Self.side, mipmapped: false)
        d.usage = .shaderRead
        d.storageMode = .shared
        guard let t = device.makeTexture(descriptor: d) else { return nil }
        texture = t

        let name = "atlas-\(cellWidth)x\(cellHeight)-\(Int(size.rounded()))"
        let bitmap = cache?.appendingPathComponent(name + ".r8")
        index = cache?.appendingPathComponent(name + ".idx")
        pixels = Self.map(bitmap)
        load()
    }

    deinit { munmap(pixels, Self.side * Self.side) }

    private static func map(_ file: URL?) -> UnsafeMutablePointer<UInt8> {
        let size = side * side
        if let file {
            let fd = open(file.path, O_RDWR | O_CREAT, 0o600)
            if fd >= 0 {
                defer { close(fd) }
                if ftruncate(fd, off_t(size)) == 0,
                    let p = mmap(nil, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0), p != MAP_FAILED
                {
                    return p.assumingMemoryBound(to: UInt8.self)
                }
            }
        }
        // Without a file (no room, first unlock pending) the atlas still works, only colder.
        guard let p = mmap(nil, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0), p != MAP_FAILED else {
            fatalError("no memory for the glyph atlas")
        }
        return p.assumingMemoryBound(to: UInt8.self)
    }

    /// The index names what the bitmap holds. It is written after the bitmap, so it never names a
    /// glyph that is not there.
    private func load() {
        guard let index, let data = try? Data(contentsOf: index), data.count % 10 == 0 else { return }
        for at in stride(from: 0, to: data.count, by: 10) {
            let key = (0..<8).reduce(UInt64(0)) { $0 | UInt64(data[at + $1]) << (8 * $1) }
            let slot = UInt16(data[at + 8]) | UInt16(data[at + 9]) << 8
            guard Int(slot) < capacity else {
                slots = [:]
                return
            }
            slots[key] = slot
        }
        next = Int(slots.values.max() ?? 0) + 2
        saved = slots.count
        upload(x: 0, y: 0, width: Self.side, height: Self.side)
    }

    /// Keeps the glyphs for the next launch.
    public func save() {
        guard let index, slots.count != saved else { return }
        msync(pixels, Self.side * Self.side, MS_SYNC)
        var data = Data(capacity: slots.count * 10)
        for (key, slot) in slots {
            for i in 0..<8 { data.append(UInt8(truncatingIfNeeded: key >> (8 * UInt64(i)))) }
            data.append(UInt8(slot & 0xFF))
            data.append(UInt8(slot >> 8))
        }
        if (try? data.write(to: index, options: .atomic)) != nil { saved = slots.count }
    }

    /// The slot of a glyph, drawing it on first use. A wide glyph owns the slot after its own too.
    public func slot(_ scalar: UInt32, bold: Bool, italic: Bool) -> (slot: UInt16, wide: Bool) {
        guard scalar > 32, let s = Unicode.Scalar(scalar) else { return (0, false) }
        let style = (bold ? 1 : 0) + (italic ? 2 : 0)
        let key = UInt64(scalar) | UInt64(style) << 32
        if let known = slots[key] { return (known, Self.isWide(scalar)) }
        let wide = Self.isWide(scalar)
        if next % slotsPerRow == slotsPerRow - 1, wide { next += 1 }
        if next + 1 >= capacity { restart() }
        let slot = next
        next += wide ? 2 : 1
        draw(s, font: fonts[style], slot: slot, cells: wide ? 2 : 1)
        slots[key] = UInt16(slot)
        return (UInt16(slot), wide)
    }

    private func restart() {
        if let index { try? FileManager.default.removeItem(at: index) }
        memset(pixels, 0, Self.side * Self.side)
        slots = [:]
        next = 1
        saved = 0
        generation += 1
    }

    private func draw(_ scalar: Unicode.Scalar, font: CTFont, slot: Int, cells: Int) {
        let width = cellWidth * cells, x = slot % slotsPerRow * cellWidth, y = slot / slotsPerRow * cellHeight
        for row in y..<y + cellHeight { memset(pixels + row * Self.side + x, 0, width) }
        guard
            let context = CGContext(
                data: pixels + y * Self.side + x, width: width, height: cellHeight, bitsPerComponent: 8,
                bytesPerRow: Self.side, space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue)
        else { return }
        context.setAllowsFontSmoothing(false)
        context.setFillColor(gray: 1, alpha: 1)
        let text = NSAttributedString(
            string: String(Character(scalar)),
            attributes: [
                NSAttributedString.Key(kCTFontAttributeName as String): font,
                NSAttributedString.Key(kCTForegroundColorFromContextAttributeName as String): true,
            ])
        context.textPosition = CGPoint(x: 0, y: baseline)
        CTLineDraw(CTLineCreateWithAttributedString(text), context)
        context.flush()
        upload(x: x, y: y, width: width, height: cellHeight)
    }

    private func upload(x: Int, y: Int, width: Int, height: Int) {
        texture.replace(
            region: MTLRegionMake2D(x, y, width, height), mipmapLevel: 0, withBytes: pixels + y * Self.side + x,
            bytesPerRow: Self.side)
    }

    /// East Asian wide and emoji blocks: what Kaj gives two cells.
    private static func isWide(_ s: UInt32) -> Bool {
        switch s {
        case 0x1100...0x115F, 0x2E80...0x303E, 0x3041...0xA4CF, 0xAC00...0xD7A3, 0xF900...0xFAFF, 0xFE30...0xFE6F,
            0xFF00...0xFF60, 0xFFE0...0xFFE6, 0x1F300...0x1F64F, 0x1F680...0x1F6FF, 0x1F900...0x1F9FF, 0x20000...0x3FFFD:
            true
        default: false
        }
    }
}
#endif
