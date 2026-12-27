import UIKit
import OcvCore

/// ARGB int (from the shared engine) -> UIColor.
func argbColor(_ v: Int32) -> UIColor {
    let u = UInt32(bitPattern: v)
    return UIColor(red: CGFloat((u >> 16) & 0xFF) / 255, green: CGFloat((u >> 8) & 0xFF) / 255,
                   blue: CGFloat(u & 0xFF) / 255, alpha: CGFloat((u >> 24) & 0xFF) / 255)
}

/// Swift copy of one batch, built once so drawing doesn't cross into Kotlin every frame.
final class BatchCache {
    struct Seg { let color: Int32; let path: CGPath }
    struct Fill { let color: Int32; let path: CGPath }
    struct Text {
        let color: Int32; let x: CGFloat; let y: CGFloat; let h: CGFloat; let rot: CGFloat; let wf: CGFloat
        let mirror: Bool; let lines: [String]; let hAlign: Int; let dy0: CGFloat; let step: CGFloat; let maxChars: Int
        let fitW: CGFloat
    }
    var segs: [Seg] = []
    var fills: [Fill] = []
    var texts: [Text] = []

    init(_ b: Batch) {
        for i in 0..<Int(b.segGroupCount()) {
            let arr = b.segFloats(i: Int32(i))
            let n = Int(arr.size)
            let path = CGMutablePath()
            var k = 0
            while k + 3 < n {
                path.move(to: CGPoint(x: CGFloat(arr.get(index: Int32(k))), y: CGFloat(arr.get(index: Int32(k + 1)))))
                path.addLine(to: CGPoint(x: CGFloat(arr.get(index: Int32(k + 2))), y: CGFloat(arr.get(index: Int32(k + 3)))))
                k += 4
            }
            segs.append(Seg(color: b.segColor(i: Int32(i)), path: path))
        }
        for i in 0..<Int(b.fillCount()) {
            let f = b.fillAt(i: Int32(i))
            let path = CGMutablePath()
            for poly in f.polys {
                let n = Int(poly.size)
                if n < 6 { continue }
                path.move(to: CGPoint(x: CGFloat(poly.get(index: 0)), y: CGFloat(poly.get(index: 1))))
                var k = 2
                while k + 1 < n {
                    path.addLine(to: CGPoint(x: CGFloat(poly.get(index: Int32(k))), y: CGFloat(poly.get(index: Int32(k + 1)))))
                    k += 2
                }
                path.closeSubpath()
            }
            fills.append(Fill(color: f.color, path: path))
        }
        for i in 0..<Int(b.textCount()) {
            let t = b.textAt(i: Int32(i))
            texts.append(Text(color: t.color, x: CGFloat(t.x), y: CGFloat(t.y), h: CGFloat(t.h), rot: CGFloat(t.rot),
                              wf: CGFloat(t.wf), mirror: t.mirror, lines: t.lines, hAlign: Int(t.hAlign),
                              dy0: CGFloat(t.dy0), step: CGFloat(t.step), maxChars: Int(t.maxChars),
                              fitW: CGFloat(t.fitW)))
        }
    }
}

/// Implements the shared engine's Painter with Core Graphics.
final class CGPainter: NSObject, Painter {
    let ctx: CGContext
    weak var canvas: CadCanvasView?
    let pixel: CGFloat

    /// Vector PDF: skip lines and fills outside the clip.
    var cull = false

    /// Segment pairs (move, line) of [path] that touch [r].
    private func culledSegs(_ path: CGPath, _ r: CGRect) -> CGPath {
        let out = CGMutablePath()
        var start = CGPoint.zero
        path.applyWithBlock { e in
            let el = e.pointee
            switch el.type {
            case .moveToPoint: start = el.points[0]
            case .addLineToPoint:
                let end = el.points[0]
                let seg = CGRect(x: min(start.x, end.x), y: min(start.y, end.y), width: abs(end.x - start.x), height: abs(end.y - start.y))
                if seg.insetBy(dx: -0.001, dy: -0.001).intersects(r) { out.move(to: start); out.addLine(to: end) }
                start = end
            default: break
            }
        }
        return out
    }

    /// Closed polygons of [path] whose bounds touch [r].
    private func culledFills(_ path: CGPath, _ r: CGRect) -> CGPath {
        let out = CGMutablePath()
        var poly: [CGPoint] = []
        func flush() {
            if poly.count >= 3 {
                var minX = CGFloat.greatestFiniteMagnitude, minY = minX, maxX = -minX, maxY = -minX
                for p in poly { minX = min(minX, p.x); maxX = max(maxX, p.x); minY = min(minY, p.y); maxY = max(maxY, p.y) }
                if CGRect(x: minX, y: minY, width: maxX - minX, height: maxY - minY).insetBy(dx: -0.001, dy: -0.001).intersects(r) {
                    out.addLines(between: poly); out.closeSubpath()
                }
            }
            poly.removeAll()
        }
        path.applyWithBlock { e in
            let el = e.pointee
            switch el.type {
            case .moveToPoint: flush(); poly.append(el.points[0])
            case .addLineToPoint: poly.append(el.points[0])
            case .closeSubpath: flush()
            default: break
            }
        }
        flush()
        return out
    }

    init(ctx: CGContext, canvas: CadCanvasView?, pixel: CGFloat) {
        self.ctx = ctx; self.canvas = canvas; self.pixel = pixel
    }

    func clear(color: Int32) {
        ctx.setFillColor(argbColor(color).cgColor)
        ctx.fill(ctx.boundingBoxOfClipPath)
    }

    func fillRect(x0: Float, y0: Float, x1: Float, y1: Float, color: Int32) {
        ctx.setFillColor(argbColor(color).cgColor)
        ctx.fill(CGRect(x: CGFloat(min(x0, x1)), y: CGFloat(min(y0, y1)), width: CGFloat(abs(x1 - x0)), height: CGFloat(abs(y1 - y0))))
    }

    func strokeRect(x0: Float, y0: Float, x1: Float, y1: Float, color: Int32, width: Float) {
        ctx.setStrokeColor(argbColor(color).cgColor)
        ctx.setLineWidth(CGFloat(width))
        ctx.stroke(CGRect(x: CGFloat(min(x0, x1)), y: CGFloat(min(y0, y1)), width: CGFloat(abs(x1 - x0)), height: CGFloat(abs(y1 - y0))))
    }

    func pushClip(x0: Float, y0: Float, x1: Float, y1: Float) {
        ctx.saveGState()
        ctx.clip(to: CGRect(x: CGFloat(min(x0, x1)), y: CGFloat(min(y0, y1)), width: CGFloat(abs(x1 - x0)), height: CGFloat(abs(y1 - y0))))
    }

    func popClip() { ctx.restoreGState() }

    func drawBatch(batch: Batch, s: Float, tx: Float, ty: Float, dark: Bool, w: Int32, h: Int32) {
        let c = canvas?.cache(for: batch) ?? BatchCache(batch)
        let sc = CGFloat(s)
        ctx.saveGState()
        ctx.concatenate(CGAffineTransform(a: sc, b: 0, c: 0, d: -sc, tx: CGFloat(tx), ty: CGFloat(ty)))
        // Vector PDF: write only what falls inside the clip (each viewport would otherwise repeat the whole model).
        let box: CGRect? = cull ? ctx.boundingBoxOfClipPath.insetBy(dx: -2 / max(sc, 1e-12), dy: -2 / max(sc, 1e-12)) : nil
        for f in c.fills {
            let path = box.map { culledFills(f.path, $0) } ?? f.path
            if path.isEmpty { continue }
            ctx.setFillColor(argbColor(CadCoreKt.displayColor(c: f.color, dark: dark)).cgColor)
            ctx.addPath(path)
            ctx.fillPath(using: .evenOdd)
        }
        ctx.setLineWidth(pixel / max(sc, 1e-12))
        ctx.setLineCap(.butt)
        for g in c.segs {
            let path = box.map { culledSegs(g.path, $0) } ?? g.path
            if path.isEmpty { continue }
            ctx.setStrokeColor(argbColor(CadCoreKt.displayColor(c: g.color, dark: dark)).cgColor)
            ctx.addPath(path)
            ctx.strokePath()
        }
        ctx.restoreGState()

        let W = CGFloat(w), H = CGFloat(h)
        UIGraphicsPushContext(ctx)
        for t in c.texts {
            let hs = t.h * sc
            if hs < 2 || hs > 4000 { continue }
            let x = t.x * sc + CGFloat(tx)
            let y = -t.y * sc + CGFloat(ty)
            let reach = CGFloat(t.maxChars) * hs * abs(t.wf) + hs * (2 + CGFloat(t.lines.count) * t.step)
            if x + reach < 0 || x - reach > W || y + reach < 0 || y - reach > H { continue }
            let font = UIFont.systemFont(ofSize: hs)
            let color = argbColor(CadCoreKt.displayColor(c: t.color, dark: dark))
            ctx.saveGState()
            ctx.translateBy(x: x, y: y)
            if t.rot != 0 { ctx.rotate(by: -t.rot) }
            // Text with a known AutoCAD width is stretched to it, so it lines up as in AutoCAD.
            var kx = t.wf
            if t.fitW > 0, t.lines.count == 1 {
                let mw = NSAttributedString(string: t.lines[0], attributes: [.font: font]).size().width
                if mw > 0 { kx = min(max(t.fitW * sc / mw, t.wf * 0.4), t.wf * 2.5) }
            }
            ctx.scaleBy(x: kx, y: t.mirror ? -1 : 1)
            for (k, line) in t.lines.enumerated() {
                let up = (t.dy0 - CGFloat(k) * t.step) * hs
                let s = NSAttributedString(string: line, attributes: [.font: font, .foregroundColor: color])
                let width = s.size().width
                let ax: CGFloat = t.hAlign == 1 ? -width / 2 : (t.hAlign == 2 ? -width : 0)
                s.draw(at: CGPoint(x: ax, y: -up - font.ascender))
            }
            ctx.restoreGState()
        }
        UIGraphicsPopContext()
    }

    func line(x0: Float, y0: Float, x1: Float, y1: Float, color: Int32, width: Float) {
        ctx.setStrokeColor(argbColor(color).cgColor)
        ctx.setLineWidth(CGFloat(width))
        ctx.move(to: CGPoint(x: CGFloat(x0), y: CGFloat(y0)))
        ctx.addLine(to: CGPoint(x: CGFloat(x1), y: CGFloat(y1)))
        ctx.strokePath()
    }

    func circle(x: Float, y: Float, r: Float, color: Int32, fill: Bool, width: Float) {
        let rect = CGRect(x: CGFloat(x - r), y: CGFloat(y - r), width: CGFloat(2 * r), height: CGFloat(2 * r))
        if fill {
            ctx.setFillColor(argbColor(color).cgColor)
            ctx.fillEllipse(in: rect)
        } else {
            ctx.setStrokeColor(argbColor(color).cgColor)
            ctx.setLineWidth(CGFloat(width))
            ctx.strokeEllipse(in: rect)
        }
    }

    func polygon(xy: KotlinFloatArray, fill: Int32, stroke: Int32, width: Float) {
        let n = Int(xy.size)
        if n < 4 { return }
        let path = CGMutablePath()
        path.move(to: CGPoint(x: CGFloat(xy.get(index: 0)), y: CGFloat(xy.get(index: 1))))
        var k = 2
        while k + 1 < n {
            path.addLine(to: CGPoint(x: CGFloat(xy.get(index: Int32(k))), y: CGFloat(xy.get(index: Int32(k + 1)))))
            k += 2
        }
        path.closeSubpath()
        if fill != 0 {
            ctx.setFillColor(argbColor(fill).cgColor)
            ctx.addPath(path)
            ctx.fillPath()
        }
        if stroke != 0 {
            ctx.setStrokeColor(argbColor(stroke).cgColor)
            ctx.setLineWidth(CGFloat(width))
            ctx.addPath(path)
            ctx.strokePath()
        }
    }

    func label(x: Float, y: Float, text: String, color: Int32, bg: Int32, size: Float) {
        let font = UIFont.systemFont(ofSize: CGFloat(size), weight: .medium)
        let lines = text.components(separatedBy: "\n")
        let attrs: [NSAttributedString.Key: Any] = [.font: font, .foregroundColor: argbColor(color)]
        let sizes = lines.map { NSAttributedString(string: $0, attributes: attrs).size() }
        let w = sizes.map { $0.width }.max() ?? 0
        let lh = CGFloat(size) * 1.2
        let pad = CGFloat(size) * 0.4
        let hTot = lh * CGFloat(lines.count)
        let cx = CGFloat(x), cy = CGFloat(y)
        let box = CGRect(x: cx - w / 2 - pad, y: cy - hTot / 2 - pad / 2, width: w + 2 * pad, height: hTot + pad)
        ctx.setFillColor(argbColor(bg).cgColor)
        ctx.addPath(UIBezierPath(roundedRect: box, cornerRadius: CGFloat(size) * 0.35).cgPath)
        ctx.fillPath()
        UIGraphicsPushContext(ctx)
        for (i, l) in lines.enumerated() {
            let s = NSAttributedString(string: l, attributes: attrs)
            s.draw(at: CGPoint(x: cx - sizes[i].width / 2, y: cy - hTot / 2 + lh * CGFloat(i) + (lh - sizes[i].height) / 2))
        }
        UIGraphicsPopContext()
    }
}

/// Transparent view on top of the drawing: measurements, selection, cursor and magnifier, redrawn on every move.
final class OverlayView: UIView {
    weak var owner: CadCanvasView?
    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        owner?.drawOverlay(ctx)
    }
}

/// The drawing area: renders through the shared engine and turns touches into its actions.
/// The drawing itself is a picture in its own layer, moved by the GPU while panning and zooming;
/// only the light overlay is redrawn on each finger move, so gestures stay smooth on big drawings.
final class CadCanvasView: UIView, UIGestureRecognizerDelegate {
    private let drawingLayer = CALayer()
    private let overlay = OverlayView()
    let core: CadCore

    private var caches: [(Batch, BatchCache)] = []
    private var cacheVersion: Int32 = -1

    // A rendered picture of the drawing, reused while panning/zooming so gestures stay smooth.
    private struct SnapState: Equatable {
        let scale: Float; let tx: Float; let ty: Float; let version: Int32; let dark: Bool; let w: CGFloat; let h: CGFloat
        var cache: Int32 = 0; var parts: Int32 = 0; var margin: CGFloat = 0
    }
    /// Sharp pictures are painted on this queue, one at a time, so the screen never waits for the drawing.
    private let renderQueue = DispatchQueue(label: "cad-render", qos: .userInitiated)
    private var rendering = false
    /// Held while painting the drawing anywhere (screen picture, PDF, image), so two paints never mix settings.
    let paintLock = NSLock()
    private let cacheLock = NSLock()
    private weak var snapLayout: Layout?
    private var snapshot: UIImage?
    private var snapState: SnapState?
    private var interacting = false

    private var loupePoint: CGPoint?
    private let haptic = UIImpactFeedbackGenerator(style: .medium)

    private lazy var singleTap = UITapGestureRecognizer(target: self, action: #selector(onSingleTap(_:)))
    private lazy var doubleTap: UITapGestureRecognizer = {
        let g = UITapGestureRecognizer(target: self, action: #selector(onDoubleTap(_:)))
        g.numberOfTapsRequired = 2
        return g
    }()
    private lazy var pinch = UIPinchGestureRecognizer(target: self, action: #selector(onPinch(_:)))
    private lazy var pan: UIPanGestureRecognizer = {
        let g = UIPanGestureRecognizer(target: self, action: #selector(onPan(_:)))
        g.maximumNumberOfTouches = 1
        return g
    }()
    private lazy var longPress: UILongPressGestureRecognizer = {
        let g = UILongPressGestureRecognizer(target: self, action: #selector(onLongPress(_:)))
        g.minimumPressDuration = 0.35
        return g
    }()

    init(core: CadCore) {
        self.core = core
        super.init(frame: .zero)
        backgroundColor = UIColor(red: 0.07, green: 0.07, blue: 0.07, alpha: 1)
        isMultipleTouchEnabled = true
        for g in [singleTap, doubleTap, pinch, pan, longPress] as [UIGestureRecognizer] {
            g.delegate = self
            addGestureRecognizer(g)
        }
        drawingLayer.contentsGravity = .resize
        layer.addSublayer(drawingLayer)
        overlay.owner = self
        overlay.isOpaque = false
        overlay.backgroundColor = .clear
        overlay.isUserInteractionEnabled = false
        overlay.contentMode = .redraw
        addSubview(overlay)
        core.onRedraw = { [weak self] in self?.refresh() }
    }

    /// Everything that used to redraw the view now refreshes the drawing layer and the overlay.
    override func setNeedsDisplay() { refresh() }

    required init?(coder: NSCoder) { fatalError("not used") }

    override func layoutSubviews() {
        super.layoutSubviews()
        overlay.frame = bounds
        core.setSize(w: Int32(bounds.width), h: Int32(bounds.height))
        refresh()
    }

    func toolChanged() {
        longPress.isEnabled = core.tool != 5 // no magnifier while drawing with the pen
        setNeedsDisplay()
    }

    private var cacheIndex: [ObjectIdentifier: Int] = [:]

    func cache(for b: Batch) -> BatchCache {
        cacheLock.lock(); defer { cacheLock.unlock() }
        if cacheVersion != core.cacheVersion { caches.removeAll(); cacheIndex.removeAll(); cacheVersion = core.cacheVersion }
        if let i = cacheIndex[ObjectIdentifier(b)], i < caches.count, caches[i].0 === b { return caches[i].1 }
        let c = BatchCache(b)
        cacheIndex[ObjectIdentifier(b)] = caches.count
        caches.append((b, c))
        return c
    }

    // MARK: drawing

    private var pixel: CGFloat { 1 / max(UIScreen.main.scale, 1) }

    func refresh() {
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0 else { return }
        backgroundColor = core.dark ? UIColor(white: 0.07, alpha: 1) : .white
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if core.doc == nil {
            snapshot = nil; snapState = nil
            drawingLayer.contents = nil
            drawingLayer.frame = bounds
        } else if let st = snapState, snapshot != nil, st.dark == core.dark, st.w == w, st.h == h, snapLayout === core.layout {
            var st = st
            // Something was just drawn and nothing else changed: paint only the new objects onto the picture, now.
            if !interacting && !rendering && st.version != core.version && st.scale == core.scale && st.tx == core.tx && st.ty == core.ty &&
                st.cache == core.cacheVersion && st.parts > 0 && st.parts < core.partCount, let prev = snapshot {
                let m = st.margin
                let size = CGSize(width: w + 2 * m, height: h + 2 * m)
                let format = UIGraphicsImageRendererFormat.default()
                format.opaque = true
                format.scale = prev.scale
                paintLock.lock()
                let img = UIGraphicsImageRenderer(size: size, format: format).image { r in
                    prev.draw(in: CGRect(origin: .zero, size: size))
                    let p = CGPainter(ctx: r.cgContext, canvas: self, pixel: pixel)
                    core.renderAppended(p: p, fromPart: st.parts, s: core.scale, tx: core.tx + Float(m), ty: core.ty + Float(m),
                                        dark: core.dark, w: Int32(size.width), h: Int32(size.height))
                }
                paintLock.unlock()
                st = SnapState(scale: st.scale, tx: st.tx, ty: st.ty, version: core.version, dark: st.dark, w: w, h: h,
                               cache: st.cache, parts: core.partCount, margin: m)
                snapshot = img; snapState = st
                drawingLayer.contents = img.cgImage
                drawingLayer.contentsScale = img.scale
            }
            // Show the picture moved and scaled to the current view (instant, on the GPU).
            let k = CGFloat(core.scale / st.scale)
            let ox = CGFloat(core.tx) - (CGFloat(st.tx) + st.margin) * k
            let oy = CGFloat(core.ty) - (CGFloat(st.ty) + st.margin) * k
            drawingLayer.frame = CGRect(x: ox, y: oy, width: (w + 2 * st.margin) * k, height: (h + 2 * st.margin) * k)
            if st.scale != core.scale || st.tx != core.tx || st.ty != core.ty || st.version != core.version { requestRender() }
        } else {
            requestRender()
        }
        CATransaction.commit()
        overlay.setNeedsDisplay()
    }

    /// Paints a sharp picture of the current view on the background queue (the newest view wins).
    private func requestRender() {
        if rendering { return }
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0, core.doc != nil else { return }
        rendering = true
        core.prepareView()
        let m = (min(w, h) * 0.25).rounded()
        let st = SnapState(scale: core.scale, tx: core.tx, ty: core.ty, version: core.version, dark: core.dark, w: w, h: h,
                           cache: core.cacheVersion, parts: core.partCount, margin: m)
        let lay = core.layout
        let screenScale = window?.screen.scale ?? UIScreen.main.scale
        let px = pixel
        renderQueue.async { [weak self] in
            guard let self = self else { return }
            let size = CGSize(width: w + 2 * m, height: h + 2 * m)
            let format = UIGraphicsImageRendererFormat.default()
            format.opaque = true
            format.scale = screenScale
            self.paintLock.lock()
            let img = UIGraphicsImageRenderer(size: size, format: format).image { r in
                let p = CGPainter(ctx: r.cgContext, canvas: self, pixel: px)
                self.core.renderView(p: p, s: st.scale, tx: st.tx + Float(m), ty: st.ty + Float(m), dark: st.dark,
                                     w: Int32(size.width), h: Int32(size.height))
            }
            self.paintLock.unlock()
            DispatchQueue.main.async {
                self.rendering = false
                if self.core.doc != nil {
                    self.snapshot = img
                    self.snapState = st
                    self.snapLayout = lay
                    CATransaction.begin()
                    CATransaction.setDisableActions(true)
                    self.drawingLayer.contents = img.cgImage
                    self.drawingLayer.contentsScale = img.scale
                    CATransaction.commit()
                }
                self.refresh()
            }
        }
    }

    func drawOverlay(_ ctx: CGContext) {
        let p = CGPainter(ctx: ctx, canvas: self, pixel: pixel)
        core.renderOverlays(p: p)
        // The drag cursor sits above the finger, so it needs no magnifier (as in DWG FastView).
        if core.loupeActive && !core.cursorActive, let lp = loupePoint { drawLoupe(ctx, at: lp) }
    }

    /// Magnifier: a zoomed circle above the finger with a crosshair at the exact spot.
    private func drawLoupe(_ ctx: CGContext, at f: CGPoint) {
        let r: CGFloat = 62
        var c = CGPoint(x: f.x, y: f.y - 120)
        if c.y - r < 4 { c.y = f.y + 120 }
        c.x = min(max(c.x, r + 4), bounds.width - r - 4)
        ctx.saveGState()
        ctx.addEllipse(in: CGRect(x: c.x - r, y: c.y - r, width: 2 * r, height: 2 * r))
        ctx.clip()
        // Magnify the picture already on screen (instant) instead of drawing the whole drawing again.
        ctx.setFillColor(core.dark ? UIColor(white: 0.07, alpha: 1).cgColor : UIColor.white.cgColor)
        ctx.fill(CGRect(x: c.x - r, y: c.y - r, width: 2 * r, height: 2 * r))
        if let snap = snapshot {
            ctx.saveGState()
            ctx.translateBy(x: c.x - f.x * 3, y: c.y - f.y * 3)
            ctx.scaleBy(x: 3, y: 3)
            snap.draw(in: drawingLayer.frame)
            ctx.restoreGState()
        }
        ctx.setStrokeColor(UIColor(red: 0, green: 0.9, blue: 0.46, alpha: 1).cgColor)
        ctx.setLineWidth(1.5)
        ctx.move(to: CGPoint(x: c.x - 18, y: c.y)); ctx.addLine(to: CGPoint(x: c.x + 18, y: c.y))
        ctx.move(to: CGPoint(x: c.x, y: c.y - 18)); ctx.addLine(to: CGPoint(x: c.x, y: c.y + 18))
        ctx.strokePath()
        ctx.restoreGState()
        ctx.setStrokeColor(UIColor(white: 0.85, alpha: 1).cgColor)
        ctx.setLineWidth(2)
        ctx.strokeEllipse(in: CGRect(x: c.x - r, y: c.y - r, width: 2 * r, height: 2 * r))
    }

    /// The drawing as it is now on screen (no overlays), at 2x size.
    func exportImage() -> UIImage {
        paintLock.lock(); defer { paintLock.unlock() }
        let w = bounds.width, h = bounds.height
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 2
        return UIGraphicsImageRenderer(size: CGSize(width: max(w, 1), height: max(h, 1)), format: format).image { r in
            let p = CGPainter(ctx: r.cgContext, canvas: self, pixel: 0.5)
            core.renderView(p: p, s: core.scale, tx: core.tx, ty: core.ty, dark: core.dark, w: Int32(w), h: Int32(h))
        }
    }

    /// A one-page PDF on white paper. [paper] in points (A4 = 595 x 842); [landscape] nil = match the screen;
    /// [mono] prints everything black; [whole] fits the whole drawing or layout sheet instead of the current view.
    /// [quality] 0 (default): lossless picture at up to 300 dpi, text stays sharp (a few MB);
    /// 1: small JPEG picture at 200 dpi; 2: vector lines, only those on the page.
    func exportPDF(to url: URL, paper: CGSize = CGSize(width: 595, height: 842), landscape: Bool? = nil,
                   mono: Bool = false, whole: Bool = false, quality: Int = 0) throws {
        // the screen's background painter waits meanwhile (black-and-white and area settings are shared)
        paintLock.lock(); defer { paintLock.unlock() }
        let w = max(bounds.width, 1), h = max(bounds.height, 1)
        let land = landscape ?? core.pdfAreaLandscape()?.boolValue ?? (w >= h)
        let long = max(paper.width, paper.height), short = min(paper.width, paper.height)
        let page = land ? CGRect(x: 0, y: 0, width: long, height: short) : CGRect(x: 0, y: 0, width: short, height: long)
        let margin: CGFloat = 18
        let pw = page.width - 2 * margin, ph = page.height - 2 * margin
        let v = core.pdfView(pw: Float(pw), ph: Float(ph), vw: Int32(w), vh: Int32(h), whole: whole)
        PrintMode.shared.mono = mono
        defer { PrintMode.shared.mono = false }
        if quality == 0 || quality == 1 {
            // lossless: up to 300 dpi (~25 million pixels at most); small: 200 dpi (~16 million)
            let dpi = quality == 0 ? 300.0 : 200.0
            let maxPx = quality == 0 ? 20_000_000.0 : 16_000_000.0
            let k = min(dpi / 72.0, (maxPx / Double(page.width * page.height)).squareRoot())
            let iw = Int(Double(page.width) * k), ih = Int(Double(page.height) * k)
            let format = UIGraphicsImageRendererFormat.default()
            format.scale = 1
            format.opaque = true
            let img = UIGraphicsImageRenderer(size: CGSize(width: iw, height: ih), format: format).image { r in
                let c = r.cgContext
                c.setFillColor(UIColor.white.cgColor)
                c.fill(CGRect(x: 0, y: 0, width: iw, height: ih))
                let kf = CGFloat(k)
                c.translateBy(x: margin * kf, y: margin * kf)
                c.clip(to: CGRect(x: 0, y: 0, width: pw * kf, height: ph * kf))
                let p = CGPainter(ctx: c, canvas: nil, pixel: 1)
                let kk = Float(k)
                core.renderView(p: p, s: v.get(index: 0) * kk, tx: v.get(index: 1) * kk, ty: v.get(index: 2) * kk,
                                dark: false, w: Int32(pw * kf), h: Int32(ph * kf))
            }
            if quality == 1 {
                guard let jpeg = img.jpegData(compressionQuality: 0.8) else { throw CocoaError(.fileWriteUnknown) }
                try JpegPdf.page(jpeg: jpeg, filter: "DCTDecode", imgW: iw, imgH: ih, pageW: page.width, pageH: page.height).write(to: url)
                return
            }
            guard let z = JpegPdf.zlibRGB(img, iw, ih) else { throw CocoaError(.fileWriteUnknown) }
            try JpegPdf.page(jpeg: z, filter: "FlateDecode", imgW: iw, imgH: ih, pageW: page.width, pageH: page.height).write(to: url)
            return
        }
        try UIGraphicsPDFRenderer(bounds: page).writePDF(to: url) { r in
            r.beginPage()
            let c = r.cgContext
            c.setFillColor(UIColor.white.cgColor)
            c.fill(page)
            c.saveGState()
            c.translateBy(x: margin, y: margin)
            c.clip(to: CGRect(x: 0, y: 0, width: pw, height: ph))
            let p = CGPainter(ctx: c, canvas: nil, pixel: 0.3)
            p.cull = true
            core.renderView(p: p, s: v.get(index: 0), tx: v.get(index: 1), ty: v.get(index: 2),
                            dark: false, w: Int32(pw), h: Int32(ph))
            c.restoreGState()
        }
    }

    // MARK: gestures

    func gestureRecognizer(_ g: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool {
        (g === pinch && other === pan) || (g === pan && other === pinch)
    }

    func gestureRecognizer(_ g: UIGestureRecognizer, shouldRequireFailureOf other: UIGestureRecognizer) -> Bool {
        // Pan/Select wait to see if a tap is a double tap (zoom); measuring tools respond at once.
        g === singleTap && other === doubleTap && core.isPanTool()
    }

    @objc private func onSingleTap(_ g: UITapGestureRecognizer) {
        let p = g.location(in: self)
        core.tap(x: Float(p.x), y: Float(p.y))
    }

    @objc private func onDoubleTap(_ g: UITapGestureRecognizer) {
        let p = g.location(in: self)
        core.doubleTap(x: Float(p.x), y: Float(p.y))
    }

    private var lastPinchCentre: CGPoint?

    @objc private func onPinch(_ g: UIPinchGestureRecognizer) {
        let c = g.location(in: self)
        switch g.state {
        case .began:
            interacting = true
            lastPinchCentre = c
            core.penCancel()
            core.cursorCancel()
            loupePoint = nil
        case .changed:
            core.zoomAt(fx: Float(c.x), fy: Float(c.y), f: Float(g.scale))
            g.scale = 1
            if let l = lastPinchCentre { core.panBy(dx: Float(c.x - l.x), dy: Float(c.y - l.y)) }
            lastPinchCentre = c
        default:
            lastPinchCentre = nil
            endInteraction()
        }
    }

    @objc private func onPan(_ g: UIPanGestureRecognizer) {
        let p = g.location(in: self)
        if core.tool == 5 && core.canDrawHere() {
            switch g.state {
            case .began: core.penBegin(x: Float(p.x), y: Float(p.y))
            case .changed: core.penMove(x: Float(p.x), y: Float(p.y))
            case .ended: core.penEnd()
            default: core.penCancel()
            }
            return
        }
        // Dragging the end of a measurement stretches it (with the magnifier) instead of moving the drawing.
        if g.state == .began {
            let t = g.translation(in: self)
            let start = CGPoint(x: p.x - t.x, y: p.y - t.y)
            grabbingPoint = core.grabStart(x: Float(start.x), y: Float(start.y))
        }
        if grabbingPoint {
            switch g.state {
            case .began, .changed:
                loupePoint = p
                core.grabMove(x: Float(p.x), y: Float(p.y))
                if g.state == .began { haptic.impactOccurred() }
            default:
                loupePoint = nil
                grabbingPoint = false
                core.grabEnd()
            }
            return
        }
        // Measure and draw tools: one finger drags a cursor above the finger (like DWG FastView);
        // lifting the finger places the point. Two fingers move and zoom the drawing.
        if core.usesCursor() {
            switch g.state {
            case .began, .changed:
                core.cursorMove(x: Float(p.x), y: Float(p.y))
            case .ended:
                loupePoint = nil
                core.cursorEnd()
            default:
                loupePoint = nil
                core.cursorCancel()
            }
            return
        }
        switch g.state {
        case .began:
            interacting = true
        case .changed:
            let t = g.translation(in: self)
            core.panBy(dx: Float(t.x), dy: Float(t.y))
            g.setTranslation(.zero, in: self)
        default:
            endInteraction()
        }
    }

    private var grabbingPoint = false

    private func endInteraction() {
        interacting = false
        setNeedsDisplay()
    }

    @objc private func onLongPress(_ g: UILongPressGestureRecognizer) {
        let p = g.location(in: self)
        if core.usesCursor() { return } // the drag cursor replaces press-and-hold there
        switch g.state {
        case .began:
            if core.loupeStart(x: Float(p.x), y: Float(p.y)) {
                loupePoint = p
                haptic.impactOccurred()
            }
        case .changed:
            loupePoint = p
            core.loupeMove(x: Float(p.x), y: Float(p.y))
        case .ended:
            loupePoint = nil
            core.loupeEnd(x: Float(p.x), y: Float(p.y))
        default:
            loupePoint = nil
            core.loupeCancel()
        }
    }
}

/// A one-page PDF holding one JPEG picture (the same file layout as the Android app's PdfWriter).
enum JpegPdf {
    /// The picture's pixels as 8-bit RGB rows, zlib-compressed (lossless) for a FlateDecode PDF image.
    static func zlibRGB(_ img: UIImage, _ w: Int, _ h: Int) -> Data? {
        guard let cg = img.cgImage else { return nil }
        var rgba = [UInt8](repeating: 255, count: w * h * 4)
        let ok: Bool = rgba.withUnsafeMutableBytes { buf in
            guard let ctx = CGContext(data: buf.baseAddress, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                                      space: CGColorSpaceCreateDeviceRGB(),
                                      bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return false }
            ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
            return true
        }
        guard ok else { return nil }
        var rgb = [UInt8](repeating: 0, count: w * h * 3)
        var a: UInt32 = 1, b: UInt32 = 0
        rgb.withUnsafeMutableBufferPointer { out in
            rgba.withUnsafeBufferPointer { src in
                var j = 0
                for i in stride(from: 0, to: w * h * 4, by: 4) {
                    out[j] = src[i]; out[j + 1] = src[i + 1]; out[j + 2] = src[i + 2]
                    j += 3
                }
            }
            // Adler-32 of the uncompressed bytes (zlib trailer), in blocks to avoid overflow
            var i = 0
            let n = out.count
            while i < n {
                let end = min(i + 5552, n)
                while i < end { a += UInt32(out[i]); b += a; i += 1 }
                a %= 65521; b %= 65521
            }
        }
        guard let raw = try? (Data(rgb) as NSData).compressed(using: .zlib) as Data else { return nil }
        // Apple's .zlib is raw deflate: add the zlib header and checksum PDF readers expect.
        var z = Data([0x78, 0x9C])
        z.append(raw)
        let adler = (b << 16) | a
        z.append(contentsOf: [UInt8((adler >> 24) & 0xFF), UInt8((adler >> 16) & 0xFF), UInt8((adler >> 8) & 0xFF), UInt8(adler & 0xFF)])
        return z
    }

    static func page(jpeg: Data, filter: String, imgW: Int, imgH: Int, pageW: CGFloat, pageH: CGFloat) -> Data {
        var out = Data()
        var offsets = [Int](repeating: 0, count: 6)
        func add(_ s: String) { out.append(s.data(using: .isoLatin1)!) }
        let pw = String(format: "%.3f", Double(pageW)), ph = String(format: "%.3f", Double(pageH))
        add("%PDF-1.4\n")
        offsets[1] = out.count
        add("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        offsets[2] = out.count
        add("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
        offsets[3] = out.count
        add("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 \(pw) \(ph)] /Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>\nendobj\n")
        offsets[4] = out.count
        add("4 0 obj\n<< /Type /XObject /Subtype /Image /Width \(imgW) /Height \(imgH) /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /\(filter) /Length \(jpeg.count) >>\nstream\n")
        out.append(jpeg)
        add("\nendstream\nendobj\n")
        let content = "q \(pw) 0 0 \(ph) 0 0 cm /Im0 Do Q\n"
        offsets[5] = out.count
        add("5 0 obj\n<< /Length \(content.utf8.count) >>\nstream\n\(content)\nendstream\nendobj\n")
        let xref = out.count
        add("xref\n0 6\n0000000000 65535 f \n")
        for i in 1...5 { add(String(format: "%010ld 00000 n \n", offsets[i])) }
        add("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n\(xref)\n%%EOF\n")
        return out
    }
}
