import Foundation

/// WGS84 coordinate in decimal degrees.
public struct LatLon: Equatable, Sendable {
    public var lat: Double
    public var lon: Double
    public init(_ lat: Double, _ lon: Double) { self.lat = lat; self.lon = lon }
}

/// 2D vector in local map metres: x = east, y = north.
public struct Vec2: Equatable, Sendable {
    public var x: Double
    public var y: Double
    public init(_ x: Double, _ y: Double) { self.x = x; self.y = y }

    public static let zero = Vec2(0, 0)
    public static func + (a: Vec2, b: Vec2) -> Vec2 { Vec2(a.x + b.x, a.y + b.y) }
    public static func - (a: Vec2, b: Vec2) -> Vec2 { Vec2(a.x - b.x, a.y - b.y) }
    public static func * (a: Vec2, s: Double) -> Vec2 { Vec2(a.x * s, a.y * s) }
    public func dot(_ o: Vec2) -> Double { x * o.x + y * o.y }
    public func cross(_ o: Vec2) -> Double { x * o.y - y * o.x }
    public var length: Double { (x * x + y * y).squareRoot() }
    public var normalized: Vec2 { let l = length; return l < 1e-12 ? .zero : Vec2(x / l, y / l) }
    /// Rotate +90° (counter-clockwise).
    public var perpLeft: Vec2 { Vec2(-y, x) }
    public func distance(to o: Vec2) -> Double { (self - o).length }
}

/// Equirectangular local tangent-plane projection around an origin.
public struct LocalProjection: Sendable {
    public static let earthRadius = 6_378_137.0
    public let origin: LatLon
    private let mLat: Double
    private let mLon: Double

    public init(origin: LatLon) {
        self.origin = origin
        mLat = LocalProjection.earthRadius * .pi / 180
        mLon = mLat * cos(origin.lat * .pi / 180)
    }

    public func toLocal(_ p: LatLon) -> Vec2 { Vec2((p.lon - origin.lon) * mLon, (p.lat - origin.lat) * mLat) }
    public func toLatLon(_ v: Vec2) -> LatLon { LatLon(origin.lat + v.y / mLat, origin.lon + v.x / mLon) }

    /// Haversine distance in metres.
    public static func distance(_ a: LatLon, _ b: LatLon) -> Double {
        let dLat = (b.lat - a.lat) * .pi / 180
        let dLon = (b.lon - a.lon) * .pi / 180
        let s = pow(sin(dLat / 2), 2) + cos(a.lat * .pi / 180) * cos(b.lat * .pi / 180) * pow(sin(dLon / 2), 2)
        return 2 * earthRadius * atan2(s.squareRoot(), (1 - s).squareRoot())
    }
}

public enum Angles {
    public static func wrap(_ a: Double) -> Double {
        var r = a.truncatingRemainder(dividingBy: 2 * .pi)
        if r > .pi { r -= 2 * .pi }
        if r <= -.pi { r += 2 * .pi }
        return r
    }

    public static func lerpAngle(_ current: Double, _ target: Double, _ k: Double) -> Double {
        wrap(current + wrap(target - current) * k)
    }

    public static func compassName(_ deg: Double) -> String {
        let names = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"]
        let d = (deg.truncatingRemainder(dividingBy: 360) + 360).truncatingRemainder(dividingBy: 360)
        return names[Int((d + 22.5) / 45) % 8]
    }
}
