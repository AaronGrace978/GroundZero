import Foundation

/// Ray in map-frame metres (X east, Y up, Z south).
public struct Ray: Sendable {
    public var origin: SIMD3<Double>
    public var dir: SIMD3<Double>
    public init(origin: SIMD3<Double>, dir: SIMD3<Double>) { self.origin = origin; self.dir = dir }
}

public enum PickResult {
    case building(Building, point: Vec2, hitHeight: Double)
    case road(Road, point: Vec2)
    case ground(point: Vec2)

    public var point: Vec2 {
        switch self {
        case .building(_, let p, _), .road(_, let p), .ground(let p): return p
        }
    }
}

public enum Picker {
    public static func pick(ray: Ray, data: MapData, buildingMesh: HoloMesh, center: Vec2, maxRadius: Double) -> PickResult? {
        var bestT = Double.greatestFiniteMagnitude
        var bestFeature = -1
        let d = buildingMesh.data, s = HoloMesh.stride
        var v = 0
        while v + 2 < buildingMesh.vertexCount {
            let i0 = v * s, i1 = (v + 1) * s, i2 = (v + 2) * s
            let a = SIMD3(Double(d[i0]), Double(d[i0 + 1]), Double(d[i0 + 2]))
            let b = SIMD3(Double(d[i1]), Double(d[i1 + 1]), Double(d[i1 + 2]))
            let c = SIMD3(Double(d[i2]), Double(d[i2 + 1]), Double(d[i2 + 2]))
            if let t = intersect(ray, a, b, c), t < bestT {
                let h = ray.origin + ray.dir * t
                if Vec2(h.x, -h.z).distance(to: center) <= maxRadius {
                    bestT = t
                    bestFeature = Int(d[i0 + 9])
                }
            }
            v += 3
        }
        if bestFeature > 0 && bestFeature - 1 < data.buildings.count {
            let b = data.buildings[bestFeature - 1]
            return .building(b, point: b.centroid, hitHeight: ray.origin.y + ray.dir.y * bestT)
        }
        guard abs(ray.dir.y) > 1e-9 else { return nil }
        let t = -ray.origin.y / ray.dir.y
        guard t > 0 else { return nil }
        let g = Vec2(ray.origin.x + ray.dir.x * t, -(ray.origin.z + ray.dir.z * t))
        guard g.distance(to: center) <= maxRadius else { return nil }
        if let (r, proj, dist) = nearestRoad(data.roads, g), dist <= r.roadClass.widthMeters * 1.5 + 3 {
            return .road(r, point: proj)
        }
        return .ground(point: g)
    }

    public static func nearestRoad(_ roads: [Road], _ p: Vec2) -> (Road, Vec2, Double)? {
        var best: (Road, Vec2, Double)?
        for r in roads {
            for i in 1..<max(r.points.count, 1) {
                let q = closestOnSegment(p, r.points[i - 1], r.points[i])
                let dd = q.distance(to: p)
                if best == nil || dd < best!.2 { best = (r, q, dd) }
            }
        }
        return best
    }

    public static func closestOnSegment(_ p: Vec2, _ a: Vec2, _ b: Vec2) -> Vec2 {
        let ab = b - a
        let l2 = ab.dot(ab)
        if l2 < 1e-12 { return a }
        return a + ab * min(max((p - a).dot(ab) / l2, 0), 1)
    }

    /// Möller–Trumbore, double-sided.
    public static func intersect(_ r: Ray, _ a: SIMD3<Double>, _ b: SIMD3<Double>, _ c: SIMD3<Double>) -> Double? {
        let e1 = b - a, e2 = c - a
        let p = cross(r.dir, e2)
        let det = dot(e1, p)
        if abs(det) < 1e-12 { return nil }
        let inv = 1 / det
        let tv = r.origin - a
        let u = dot(tv, p) * inv
        if u < 0 || u > 1 { return nil }
        let q = cross(tv, e1)
        let v = dot(r.dir, q) * inv
        if v < 0 || u + v > 1 { return nil }
        let t = dot(e2, q) * inv
        return t > 1e-9 ? t : nil
    }

    static func dot(_ a: SIMD3<Double>, _ b: SIMD3<Double>) -> Double { (a * b).sum() }
    static func cross(_ a: SIMD3<Double>, _ b: SIMD3<Double>) -> SIMD3<Double> {
        SIMD3(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)
    }
}
