import UIKit

extension UIColor {
    convenience init(hex: UInt32, alpha: CGFloat = 1) {
        self.init(red: CGFloat((hex >> 16) & 0xFF) / 255, green: CGFloat((hex >> 8) & 0xFF) / 255,
                  blue: CGFloat(hex & 0xFF) / 255, alpha: alpha)
    }
}

/// Diegetic HUD chrome: corner brackets, compass tape, zoom gauge, placement crosshair.
final class HudView: UIView {
    var primary = UIColor(hex: 0xFF8C1A) { didSet { setNeedsDisplay() } }
    var accent = UIColor(hex: 0x36E2FF) { didSet { setNeedsDisplay() } }
    var headingDeg: Double = 0 { didSet { setNeedsDisplay() } }
    var zoom01: Double = 0.5 { didSet { setNeedsDisplay() } }
    var scaleLabel = "" { didSet { setNeedsDisplay() } }
    var showCrosshair = true { didSet { setNeedsDisplay() } }
    var targetBearing = Double.nan { didSet { setNeedsDisplay() } }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isOpaque = false
        isUserInteractionEnabled = false
        contentMode = .redraw
    }

    required init?(coder: NSCoder) { fatalError() }

    private func font(_ size: CGFloat) -> UIFont { .monospacedSystemFont(ofSize: size, weight: .bold) }

    private func text(_ s: String, at p: CGPoint, size: CGFloat, color: UIColor, ctx: CGContext) {
        let attrs: [NSAttributedString.Key: Any] = [.font: font(size), .foregroundColor: color]
        let str = NSAttributedString(string: s, attributes: attrs)
        let sz = str.size()
        str.draw(at: CGPoint(x: p.x - sz.width / 2, y: p.y - sz.height))
    }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        let w = bounds.width, h = bounds.height
        ctx.setShadow(offset: .zero, blur: 6, color: primary.withAlphaComponent(0.6).cgColor)
        ctx.setStrokeColor(primary.cgColor)
        ctx.setLineWidth(1.6)

        let m: CGFloat = 14, l: CGFloat = 26
        let top = safeAreaInsets.top + 6, bottom = h - safeAreaInsets.bottom - 6
        for (x, y, sx, sy) in [(m, top, 1.0, 1.0), (w - m, top, -1.0, 1.0), (m, bottom, 1.0, -1.0), (w - m, bottom, -1.0, -1.0)] {
            ctx.move(to: CGPoint(x: x, y: y + CGFloat(sy) * l))
            ctx.addLine(to: CGPoint(x: x, y: y))
            ctx.addLine(to: CGPoint(x: x + CGFloat(sx) * l, y: y))
        }
        ctx.strokePath()

        compassTape(ctx, w: w, y: top + 26)
        zoomGauge(ctx, x: 22, top: h * 0.34, len: h * 0.30)

        if showCrosshair {
            let c = CGPoint(x: w / 2, y: h / 2), r: CGFloat = 18
            ctx.setLineWidth(1)
            ctx.strokeEllipse(in: CGRect(x: c.x - r, y: c.y - r, width: 2 * r, height: 2 * r))
            ctx.setLineWidth(1.6)
            for (dx, dy) in [(-1.0, 0.0), (1.0, 0.0), (0.0, -1.0), (0.0, 1.0)] {
                ctx.move(to: CGPoint(x: c.x + CGFloat(dx) * (r - 5), y: c.y + CGFloat(dy) * (r - 5)))
                ctx.addLine(to: CGPoint(x: c.x + CGFloat(dx) * (r + 8), y: c.y + CGFloat(dy) * (r + 8)))
            }
            ctx.strokePath()
        }
    }

    private func compassTape(_ ctx: CGContext, w: CGFloat, y: CGFloat) {
        let tapeW = w * 0.72, left = (w - tapeW) / 2, pxPerDeg = tapeW / 120
        ctx.setLineWidth(1)
        ctx.move(to: CGPoint(x: left, y: y + 12)); ctx.addLine(to: CGPoint(x: left + tapeW, y: y + 12)); ctx.strokePath()
        let start = Int(headingDeg - 60) - 1
        for d in start...(start + 122) {
            let x = left + tapeW / 2 + CGFloat(Double(d) - headingDeg) * pxPerDeg
            if x < left || x > left + tapeW { continue }
            let dd = ((d % 360) + 360) % 360
            if dd % 45 == 0 {
                ctx.setLineWidth(1.6)
                ctx.move(to: CGPoint(x: x, y: y + 4)); ctx.addLine(to: CGPoint(x: x, y: y + 12)); ctx.strokePath()
                let names = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"]
                text(names[dd / 45], at: CGPoint(x: x, y: y + 2), size: 10, color: primary, ctx: ctx)
            } else if dd % 15 == 0 {
                ctx.setLineWidth(1)
                ctx.move(to: CGPoint(x: x, y: y + 7)); ctx.addLine(to: CGPoint(x: x, y: y + 12)); ctx.strokePath()
                text("\(dd)", at: CGPoint(x: x, y: y + 3), size: 8, color: primary, ctx: ctx)
            } else if dd % 5 == 0 {
                ctx.setLineWidth(1)
                ctx.move(to: CGPoint(x: x, y: y + 9)); ctx.addLine(to: CGPoint(x: x, y: y + 12)); ctx.strokePath()
            }
        }
        if !targetBearing.isNaN {
            var rel = (targetBearing - headingDeg + 540).truncatingRemainder(dividingBy: 360) - 180
            rel = min(max(rel, -60), 60)
            let x = left + tapeW / 2 + CGFloat(rel) * pxPerDeg
            ctx.setFillColor(accent.cgColor)
            ctx.move(to: CGPoint(x: x, y: y + 14)); ctx.addLine(to: CGPoint(x: x - 5, y: y + 22)); ctx.addLine(to: CGPoint(x: x + 5, y: y + 22))
            ctx.fillPath()
        }
        let cx = w / 2
        ctx.setFillColor(primary.cgColor)
        ctx.move(to: CGPoint(x: cx, y: y + 13)); ctx.addLine(to: CGPoint(x: cx - 6, y: y + 21)); ctx.addLine(to: CGPoint(x: cx + 6, y: y + 21))
        ctx.fillPath()
        let hd = (Int(headingDeg.rounded()) % 360 + 360) % 360
        text(String(format: "%03d°", hd), at: CGPoint(x: cx, y: y + 38), size: 12, color: primary, ctx: ctx)
    }

    private func zoomGauge(_ ctx: CGContext, x: CGFloat, top: CGFloat, len: CGFloat) {
        ctx.setLineWidth(1)
        ctx.move(to: CGPoint(x: x, y: top)); ctx.addLine(to: CGPoint(x: x, y: top + len))
        for i in 0...10 {
            let yy = top + len * CGFloat(i) / 10
            ctx.move(to: CGPoint(x: x, y: yy)); ctx.addLine(to: CGPoint(x: x + (i % 5 == 0 ? 9 : 5), y: yy))
        }
        ctx.strokePath()
        let yy = top + len * CGFloat(zoom01)
        ctx.setFillColor(primary.cgColor)
        ctx.move(to: CGPoint(x: x + 2, y: yy)); ctx.addLine(to: CGPoint(x: x + 12, y: yy - 5)); ctx.addLine(to: CGPoint(x: x + 12, y: yy + 5))
        ctx.fillPath()
        ctx.saveGState()
        ctx.translateBy(x: x - 6, y: top + len / 2)
        ctx.rotate(by: -.pi / 2)
        text("RANGE \(scaleLabel)", at: .zero, size: 10, color: primary, ctx: ctx)
        ctx.restoreGState()
    }
}
