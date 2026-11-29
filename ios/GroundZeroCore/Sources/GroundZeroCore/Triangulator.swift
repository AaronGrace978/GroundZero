import Foundation

/// Ear-clipping triangulation for simple CCW polygons; fans the remainder if it stalls.
public enum Triangulator {
    public static func triangulate(_ poly: [Vec2]) -> [Int] {
        let n = poly.count
        if n < 3 { return [] }
        if n == 3 { return [0, 1, 2] }
        var idx = Array(0..<n)
        var out: [Int] = []
        out.reserveCapacity((n - 2) * 3)
        var guardCount = 0
        var i = 0
        while idx.count > 3 && guardCount < n * n {
            guardCount += 1
            let m = idx.count
            let ia = idx[(i + m - 1) % m], ib = idx[i % m], ic = idx[(i + 1) % m]
            if isEar(poly, idx, ia, ib, ic) {
                out += [ia, ib, ic]
                idx.remove(at: i % m)
                i = idx.isEmpty ? 0 : i % idx.count
            } else {
                i = (i + 1) % m
            }
        }
        if idx.count == 3 {
            out += idx
        } else if idx.count > 3 {
            for k in 1..<(idx.count - 1) { out += [idx[0], idx[k], idx[k + 1]] }
        }
        return out
    }

    private static func isEar(_ p: [Vec2], _ idx: [Int], _ ia: Int, _ ib: Int, _ ic: Int) -> Bool {
        let a = p[ia], b = p[ib], c = p[ic]
        if (b - a).cross(c - b) <= 1e-10 { return false }
        for k in idx where k != ia && k != ib && k != ic {
            if inTriangle(p[k], a, b, c) { return false }
        }
        return true
    }

    private static func inTriangle(_ pt: Vec2, _ a: Vec2, _ b: Vec2, _ c: Vec2) -> Bool {
        (b - a).cross(pt - a) >= -1e-10 && (c - b).cross(pt - b) >= -1e-10 && (a - c).cross(pt - c) >= -1e-10
    }
}
