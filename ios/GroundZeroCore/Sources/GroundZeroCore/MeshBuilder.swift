import Foundation

/// Interleaved non-indexed triangle mesh, identical layout to the Android HoloMesh:
/// position(3) normal(3) barycentric-edge-mask(3) attr0 attr1 => 11 floats per vertex.
/// Map frame: X east, Y up, Z south (-north), metres.
public struct HoloMesh: Sendable {
    public static let stride = 11
    public static let empty = HoloMesh(data: [], vertexCount: 0)
    public let data: [Float]
    public let vertexCount: Int
    public var triangleCount: Int { vertexCount / 3 }
    public func attr0(_ v: Int) -> Float { data[v * HoloMesh.stride + 9] }
}

public struct MeshWriter {
    public private(set) var buf: [Float] = []
    public init(reserveVertices: Int = 1024) { buf.reserveCapacity(reserveVertices * HoloMesh.stride) }
    public var vertexCount: Int { buf.count / HoloMesh.stride }

    private mutating func vertex(_ p: SIMD3<Double>, _ n: SIMD3<Double>, _ b: SIMD3<Float>, _ a0: Float, _ a1: Float) {
        buf += [Float(p.x), Float(p.y), Float(p.z), Float(n.x), Float(n.y), Float(n.z), b.x, b.y, b.z, a0, a1]
    }

    /// Triangle with per-edge glow flags (01, 12, 20) and per-vertex attributes.
    public mutating func tri(_ p0: SIMD3<Double>, _ p1: SIMD3<Double>, _ p2: SIMD3<Double>, _ n: SIMD3<Double>,
                             _ s01: Bool, _ s12: Bool, _ s20: Bool, a0: [Float], a1: [Float]) {
        let hx: Float = s12 ? 0 : 1, hy: Float = s20 ? 0 : 1, hz: Float = s01 ? 0 : 1
        vertex(p0, n, SIMD3(1, hy, hz), a0[0], a1[0])
        vertex(p1, n, SIMD3(hx, 1, hz), a0[1], a1[1])
        vertex(p2, n, SIMD3(hx, hy, 1), a0[2], a1[2])
    }

    public mutating func tri(_ p0: SIMD3<Double>, _ p1: SIMD3<Double>, _ p2: SIMD3<Double>, _ n: SIMD3<Double>,
                             _ s01: Bool, _ s12: Bool, _ s20: Bool, _ a0: Float, _ a1: Float) {
        tri(p0, p1, p2, n, s01, s12, s20, a0: [a0, a0, a0], a1: [a1, a1, a1])
    }

    public func build() -> HoloMesh { HoloMesh(data: buf, vertexCount: vertexCount) }
}

public enum MeshBuilder {
    static let up = SIMD3<Double>(0, 1, 0)
    static let cornerCos = 0.94

    public static func p(_ v: Vec2, _ h: Double) -> SIMD3<Double> { SIMD3(v.x, h, -v.y) }

    public static func buildings(_ buildings: [Building]) -> HoloMesh {
        var w = MeshWriter(reserveVertices: buildings.count * 40)
        for (i, b) in buildings.enumerated() { building(&w, b, Float(i + 1)) }
        return w.build()
    }

    public static func building(_ w: inout MeshWriter, _ b: Building, _ fid: Float) {
        let ring = b.outline, n = ring.count
        guard n >= 3 else { return }
        let top = b.height, bottom = b.minHeight
        let corner: [Bool] = (0..<n).map { i in
            let d1 = (ring[i] - ring[(i + n - 1) % n]).normalized
            let d2 = (ring[(i + 1) % n] - ring[i]).normalized
            return d1.dot(d2) < cornerCos
        }
        let rb = Float(bottom / top)
        let f3: [Float] = [fid, fid, fid]
        for i in 0..<n {
            let a = ring[i], bb = ring[(i + 1) % n]
            let d = (bb - a).normalized
            let nrm = SIMD3<Double>(d.y, 0, d.x)
            let a0 = p(a, bottom), b0 = p(bb, bottom), b1 = p(bb, top), a1 = p(a, top)
            w.tri(a0, b0, b1, nrm, true, corner[(i + 1) % n], false, a0: f3, a1: [rb, rb, 1])
            w.tri(a0, b1, a1, nrm, false, true, false, a0: f3, a1: [rb, 1, 1])
        }
        let tris = Triangulator.triangulate(ring)
        var t = 0
        while t + 2 < tris.count {
            w.tri(p(ring[tris[t]], top), p(ring[tris[t + 1]], top), p(ring[tris[t + 2]], top), up,
                  false, false, false, fid, 1)
            t += 3
        }
    }

    public static func roads(_ roads: [Road], elevation: Double = 0.2) -> HoloMesh {
        var w = MeshWriter(reserveVertices: roads.count * 24)
        for (i, r) in roads.enumerated() {
            let weight: Float = r.roadClass.major ? 1 : (r.roadClass == .footway ? 0.35 : 0.65)
            let fid = Float(i + 1)
            ribbon(&w, r.points, width: r.roadClass.widthMeters, y: elevation + (r.roadClass.major ? 0.05 : 0),
                   attr0: { _ in fid }, attr1: { _ in weight }, caps: false)
        }
        return w.build()
    }

    public static func ribbon(_ w: inout MeshWriter, _ pts: [Vec2], width: Double, y: Double,
                              attr0: (Double) -> Float, attr1: (Double) -> Float, caps: Bool = true) {
        var clean: [Vec2] = []
        for v in pts where clean.last.map({ $0.distance(to: v) > 1e-3 }) ?? true { clean.append(v) }
        let n = clean.count
        guard n >= 2 else { return }
        let half = width / 2
        var left: [Vec2] = [], right: [Vec2] = [], along = [Double](repeating: 0, count: n)
        for i in 0..<n {
            if i > 0 { along[i] = along[i - 1] + clean[i].distance(to: clean[i - 1]) }
            let dIn: Vec2? = i > 0 ? (clean[i] - clean[i - 1]).normalized : nil
            let dOut: Vec2? = i < n - 1 ? (clean[i + 1] - clean[i]).normalized : nil
            let off: Vec2
            if let di = dIn, let dout = dOut {
                var tangent = (di + dout).normalized
                if tangent.length < 1e-6 { tangent = dout }
                let miter = tangent.perpLeft
                let cosHalf = max(miter.dot(di.perpLeft), 0.5)
                off = miter * (half / cosHalf)
            } else {
                off = (dIn ?? dOut!).perpLeft * half
            }
            left.append(clean[i] + off)
            right.append(clean[i] - off)
        }
        for i in 0..<(n - 1) {
            let l0 = p(left[i], y), r0 = p(right[i], y), l1 = p(left[i + 1], y), r1 = p(right[i + 1], y)
            let s0 = along[i], s1 = along[i + 1]
            w.tri(l0, r0, r1, up, caps && i == 0, true, false,
                  a0: [attr0(s0), attr0(s0), attr0(s1)], a1: [attr1(-1), attr1(1), attr1(1)])
            w.tri(l0, r1, l1, up, false, caps && i == n - 2, true,
                  a0: [attr0(s0), attr0(s1), attr0(s1)], a1: [attr1(-1), attr1(1), attr1(-1)])
        }
    }

    public static func areas(_ areas: [Area], elevation: Double = 0.1) -> HoloMesh {
        var w = MeshWriter(reserveVertices: areas.count * 30)
        for (ai, a) in areas.enumerated() {
            let ring = a.outline, n = ring.count
            let tris = Triangulator.triangulate(ring)
            let kind: Float = a.kind == .water ? 0 : 1
            func boundary(_ x: Int, _ y: Int) -> Bool { (x + 1) % n == y || (y + 1) % n == x }
            var t = 0
            while t + 2 < tris.count {
                let i0 = tris[t], i1 = tris[t + 1], i2 = tris[t + 2]
                w.tri(p(ring[i0], elevation), p(ring[i1], elevation), p(ring[i2], elevation), up,
                      boundary(i0, i1), boundary(i1, i2), boundary(i2, i0), Float(ai + 1), kind)
                t += 3
            }
        }
        return w.build()
    }

    public static func path(_ points: [Vec2], width: Double, elevation: Double) -> HoloMesh {
        var w = MeshWriter(reserveVertices: points.count * 6)
        ribbon(&w, points, width: width, y: elevation, attr0: { Float($0) }, attr1: { Float($0) }, caps: true)
        return w.build()
    }

    /// Unit waypoint pin. attr0 = part (0 diamond, 1 beam, 2 ring), attr1 = vertical ratio.
    public static func pin() -> HoloMesh {
        var w = MeshWriter(reserveVertices: 128)
        let cy = 0.82, r = 0.11, hh = 0.16
        let top = SIMD3<Double>(0, cy + hh, 0), bot = SIMD3<Double>(0, cy - hh, 0)
        for k in 0..<4 {
            let a0 = Double(k) * .pi / 2, a1 = Double(k + 1) * .pi / 2, mid = (a0 + a1) / 2
            let e0 = SIMD3(r * cos(a0), cy, r * sin(a0)), e1 = SIMD3(r * cos(a1), cy, r * sin(a1))
            let nUp = simdNormalize(SIMD3(cos(mid) * hh, r, sin(mid) * hh))
            let nDn = simdNormalize(SIMD3(cos(mid) * hh, -r, sin(mid) * hh))
            w.tri(top, e0, e1, nUp, true, true, true, 0, 1)
            w.tri(bot, e1, e0, nDn, true, true, true, 0, 0.8)
        }
        let bw = 0.012
        for k in 0..<2 {
            let ang = Double(k) * .pi / 2
            let dx = cos(ang) * bw, dz = sin(ang) * bw
            let nrm = SIMD3<Double>(-sin(ang), 0, cos(ang))
            let q0 = SIMD3(-dx, 0, -dz), q1 = SIMD3(dx, 0, dz), q2 = SIMD3(dx, cy, dz), q3 = SIMD3(-dx, cy, -dz)
            w.tri(q0, q1, q2, nrm, false, false, false, a0: [1, 1, 1], a1: [0, 0, 1])
            w.tri(q0, q2, q3, nrm, false, false, false, a0: [1, 1, 1], a1: [0, 1, 1])
        }
        ring(&w, outer: 0.16, inner: 0.12, seg: 48, y: 0.002, part: 2)
        return w.build()
    }

    /// Player chevron pointing to -Z, unit size.
    public static func userMarker() -> HoloMesh {
        var w = MeshWriter(reserveVertices: 64)
        let y = 0.01
        let tip = SIMD3<Double>(0, y, -0.5), l = SIMD3<Double>(-0.32, y, 0.35)
        let notch = SIMD3<Double>(0, y, 0.12), r = SIMD3<Double>(0.32, y, 0.35)
        w.tri(tip, l, notch, up, true, true, false, 0, 1)
        w.tri(tip, notch, r, up, false, true, true, 0, 1)
        ring(&w, outer: 0.62, inner: 0.56, seg: 40, y: 0, part: 2)
        return w.build()
    }

    static func ring(_ w: inout MeshWriter, outer: Double, inner: Double, seg: Int, y: Double, part: Float) {
        for k in 0..<seg {
            let a0 = Double(k) * 2 * .pi / Double(seg), a1 = Double(k + 1) * 2 * .pi / Double(seg)
            let o0 = SIMD3(outer * cos(a0), y, outer * sin(a0)), o1 = SIMD3(outer * cos(a1), y, outer * sin(a1))
            let i0 = SIMD3(inner * cos(a0), y, inner * sin(a0)), i1 = SIMD3(inner * cos(a1), y, inner * sin(a1))
            w.tri(i0, o0, o1, up, false, true, false, part, 0)
            w.tri(i0, o1, i1, up, false, false, true, part, 0)
        }
    }

    static func simdNormalize(_ v: SIMD3<Double>) -> SIMD3<Double> {
        let l = (v * v).sum().squareRoot()
        return v / l
    }
}
