import Foundation

public enum RoadClass: Int, Sendable {
    case motorway, primary, secondary, tertiary, residential, service, footway, other

    public var widthMeters: Double {
        switch self {
        case .motorway: return 14
        case .primary: return 11
        case .secondary: return 9
        case .tertiary: return 8
        case .residential: return 6.5
        case .service: return 4
        case .footway: return 2.5
        case .other: return 5
        }
    }

    public var walkable: Bool { self != .motorway }
    public var major: Bool { self == .motorway || self == .primary || self == .secondary }

    public static func from(highway tag: String) -> RoadClass? {
        switch tag {
        case "motorway", "motorway_link", "trunk", "trunk_link": return .motorway
        case "primary", "primary_link": return .primary
        case "secondary", "secondary_link": return .secondary
        case "tertiary", "tertiary_link": return .tertiary
        case "residential", "unclassified", "living_street", "road": return .residential
        case "service": return .service
        case "footway", "path", "pedestrian", "steps", "cycleway", "track", "bridleway": return .footway
        case "proposed", "construction", "abandoned", "platform", "raceway", "bus_stop", "elevator": return nil
        default: return .other
        }
    }
}

public enum AreaKind: Sendable { case water, park }

public struct Building: Sendable {
    public let id: Int64
    /// CCW, not closed.
    public let outline: [Vec2]
    public let height: Double
    public let minHeight: Double
    public let name: String?
    public let kind: String
    public let address: String?
    public let levels: Int?
    public let centroid: Vec2

    public init(id: Int64, outline: [Vec2], height: Double, minHeight: Double = 0, name: String? = nil,
                kind: String = "yes", address: String? = nil, levels: Int? = nil) {
        self.id = id; self.outline = outline; self.height = height; self.minHeight = minHeight
        self.name = name; self.kind = kind; self.address = address; self.levels = levels
        self.centroid = Polygons.centroid(outline)
    }
}

public struct Road: Sendable {
    public let id: Int64
    public let points: [Vec2]
    public let nodeIds: [Int64]
    public let roadClass: RoadClass
    public let name: String?
    public init(id: Int64, points: [Vec2], nodeIds: [Int64], roadClass: RoadClass, name: String? = nil) {
        self.id = id; self.points = points; self.nodeIds = nodeIds; self.roadClass = roadClass; self.name = name
    }
}

public struct Area: Sendable {
    public let id: Int64
    public let outline: [Vec2]
    public let kind: AreaKind
    public let name: String?
    public init(id: Int64, outline: [Vec2], kind: AreaKind, name: String? = nil) {
        self.id = id; self.outline = outline; self.kind = kind; self.name = name
    }
}

public struct MapData: Sendable {
    public let origin: LatLon
    public let radiusMeters: Double
    public let buildings: [Building]
    public let roads: [Road]
    public let areas: [Area]
    public let source: String
    public var projection: LocalProjection { LocalProjection(origin: origin) }

    public init(origin: LatLon, radiusMeters: Double, buildings: [Building], roads: [Road], areas: [Area], source: String) {
        self.origin = origin; self.radiusMeters = radiusMeters; self.buildings = buildings
        self.roads = roads; self.areas = areas; self.source = source
    }
}

public enum Polygons {
    public static func signedArea(_ p: [Vec2]) -> Double {
        guard p.count >= 3 else { return 0 }
        var a = 0.0
        for i in 0..<p.count {
            let j = (i + 1) % p.count
            a += p[i].x * p[j].y - p[j].x * p[i].y
        }
        return a / 2
    }

    public static func centroid(_ p: [Vec2]) -> Vec2 {
        guard !p.isEmpty else { return .zero }
        let a = signedArea(p)
        if abs(a) < 1e-9 {
            let sx = p.reduce(0) { $0 + $1.x }, sy = p.reduce(0) { $0 + $1.y }
            return Vec2(sx / Double(p.count), sy / Double(p.count))
        }
        var cx = 0.0, cy = 0.0
        for i in 0..<p.count {
            let j = (i + 1) % p.count
            let f = p[i].x * p[j].y - p[j].x * p[i].y
            cx += (p[i].x + p[j].x) * f
            cy += (p[i].y + p[j].y) * f
        }
        return Vec2(cx / (6 * a), cy / (6 * a))
    }

    /// Drop duplicates/closing vertex, make CCW. Returns [] if degenerate.
    public static func normalizeRing(_ raw: [Vec2]) -> [Vec2] {
        var out: [Vec2] = []
        out.reserveCapacity(raw.count)
        for v in raw where out.last.map({ $0.distance(to: v) > 0.05 }) ?? true { out.append(v) }
        if out.count > 1, let f = out.first, let l = out.last, f.distance(to: l) <= 0.05 { out.removeLast() }
        if out.count < 3 { return [] }
        return signedArea(out) < 0 ? out.reversed() : out
    }

    public static func contains(_ poly: [Vec2], _ pt: Vec2) -> Bool {
        var inside = false
        var j = poly.count - 1
        for i in 0..<poly.count {
            let a = poly[i], b = poly[j]
            if (a.y > pt.y) != (b.y > pt.y) && pt.x < (b.x - a.x) * (pt.y - a.y) / (b.y - a.y) + a.x { inside.toggle() }
            j = i
        }
        return inside
    }
}
