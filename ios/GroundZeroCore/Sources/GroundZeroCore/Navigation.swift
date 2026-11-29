import Foundation

public struct Place: Sendable, Equatable {
    public let name: String
    public let displayName: String
    public let location: LatLon
    public let kind: String
}

/// OpenStreetMap Nominatim geocoder.
public enum Geocoder {
    /// Nominatim-compatible search server. Override for commercial builds (paid or self-hosted).
    public static var baseURL = "https://nominatim.openstreetmap.org"

    public static func searchURL(_ query: String, near: LatLon?, limit: Int = 8) -> URL {
        let base = baseURL.hasSuffix("/") ? String(baseURL.dropLast()) : baseURL
        var c = URLComponents(string: base + "/search")!
        var items = [URLQueryItem(name: "format", value: "jsonv2"), URLQueryItem(name: "addressdetails", value: "0"),
                     URLQueryItem(name: "limit", value: "\(limit)"), URLQueryItem(name: "q", value: query.trimmingCharacters(in: .whitespaces))]
        if let n = near {
            let d = 0.25
            items.append(URLQueryItem(name: "viewbox", value: String(format: "%.5f,%.5f,%.5f,%.5f", n.lon - d, n.lat + d, n.lon + d, n.lat - d)))
        }
        c.queryItems = items
        return c.url!
    }

    public static func parse(_ data: Data) -> [Place] {
        guard let arr = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]] else { return [] }
        return arr.compactMap { o in
            guard let lat = (o["lat"] as? String).flatMap(Double.init), let lon = (o["lon"] as? String).flatMap(Double.init),
                  let display = o["display_name"] as? String else { return nil }
            let rawName = (o["name"] as? String) ?? ""
            let name = rawName.isEmpty ? String(display.split(separator: ",").first ?? Substring(display)) : rawName
            let kind = ((o["type"] as? String) ?? (o["category"] as? String) ?? "place").replacingOccurrences(of: "_", with: " ")
            return Place(name: name, displayName: display, location: LatLon(lat, lon), kind: kind)
        }
    }

    public static func rankByDistance(_ places: [Place], from: LatLon?) -> [Place] {
        guard let f = from else { return places }
        return places.sorted { LocalProjection.distance(f, $0.location) < LocalProjection.distance(f, $1.location) }
    }
}

public struct NavStep: Sendable {
    public let instruction: String
    public let type: String
    public let modifier: String?
    public let streetName: String?
    public let location: LatLon
    public var distance: Double
}

public struct NavRoute: Sendable {
    public let points: [LatLon]
    public let steps: [NavStep]
    public let distanceMeters: Double
    public let durationSeconds: Double
    public let source: String
    public var destinationName: String
}

public enum OsrmDirections {
    /// OSRM-compatible walking router (path up to /route/v1/<profile>). Override for commercial builds.
    public static var baseURL = "https://routing.openstreetmap.de/routed-foot/route/v1/driving"

    public static func url(from: LatLon, to: LatLon) -> URL {
        let base = baseURL.hasSuffix("/") ? String(baseURL.dropLast()) : baseURL
        return URL(string: base + String(format: "/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson&steps=true",
                                         from.lon, from.lat, to.lon, to.lat))!
    }

    public static func parse(_ data: Data, destinationName: String) -> NavRoute? {
        guard let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              root["code"] as? String == "Ok",
              let route = (root["routes"] as? [[String: Any]])?.first,
              let coords = (route["geometry"] as? [String: Any])?["coordinates"] as? [[Double]] else { return nil }
        let points = coords.compactMap { $0.count >= 2 ? LatLon($0[1], $0[0]) : nil }
        var steps: [NavStep] = []
        for leg in route["legs"] as? [[String: Any]] ?? [] {
            for s in leg["steps"] as? [[String: Any]] ?? [] {
                guard let m = s["maneuver"] as? [String: Any], let loc = m["location"] as? [Double], loc.count >= 2 else { continue }
                let type = m["type"] as? String ?? "turn"
                let modifier = m["modifier"] as? String
                let rawName = s["name"] as? String ?? ""
                let name: String? = rawName.isEmpty ? nil : rawName
                let text = Instructions.text(type: type, modifier: modifier, name: name, bearingAfter: OsmParser.num(m["bearing_after"]),
                                             exit: (m["exit"] as? NSNumber)?.intValue, destination: destinationName)
                steps.append(NavStep(instruction: text, type: type, modifier: modifier, streetName: name,
                                     location: LatLon(loc[1], loc[0]), distance: OsmParser.num(s["distance"]) ?? 0))
            }
        }
        return NavRoute(points: points, steps: steps, distanceMeters: OsmParser.num(route["distance"]) ?? 0,
                        durationSeconds: OsmParser.num(route["duration"]) ?? 0, source: "OSRM", destinationName: destinationName)
    }
}

public enum Instructions {
    public static func text(type: String, modifier: String?, name: String?, bearingAfter: Double?, exit: Int?, destination: String) -> String {
        let onto = name.map { " onto \($0)" } ?? ""
        let dir = modifier?.replacingOccurrences(of: "uturn", with: "U-turn") ?? "straight"
        switch type {
        case "depart": return "Head \(bearingAfter.map(cardinal) ?? "out")\(name.map { " on \($0)" } ?? "")"
        case "arrive": return "Arrive at \(destination)"
        case "roundabout", "rotary": return "Enter the roundabout and take the \(ordinal(exit ?? 1)) exit\(onto)"
        case "fork": return "Keep \(dir) at the fork\(onto)"
        case "end of road": return "At the end of the road, turn \(dir)\(onto)"
        case "new name", "continue":
            return (modifier == nil || modifier == "straight") ? "Continue straight\(onto)" : "Bear \(dir)\(onto)"
        case "merge": return "Merge \(dir)\(onto)"
        default:
            switch modifier {
            case nil, "straight": return "Continue straight\(onto)"
            case "uturn": return "Make a U-turn\(onto)"
            default: return "Turn \(dir)\(onto)"
            }
        }
    }

    public static func cardinal(_ bearing: Double) -> String {
        let names = ["north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest"]
        let d = (bearing.truncatingRemainder(dividingBy: 360) + 360).truncatingRemainder(dividingBy: 360)
        return names[Int((d + 22.5) / 45) % 8]
    }

    public static func ordinal(_ n: Int) -> String {
        ["first", "second", "third", "fourth", "fifth"].indices.contains(n - 1) ? ["first", "second", "third", "fourth", "fifth"][n - 1] : "\(n)th"
    }

    public static func distancePhrase(_ m: Double) -> String {
        if m >= 950 { return String(format: "In %.1f kilometers", m / 1000) }
        if m >= 100 { return "In \(Int((m / 50).rounded()) * 50) meters" }
        return "In \(max(10, Int((m / 10).rounded()) * 10)) meters"
    }

    public static func arrow(_ modifier: String?, type: String) -> String {
        if type == "arrive" { return "◎" }
        if type == "roundabout" || type == "rotary" { return "↻" }
        guard let m = modifier, m != "straight" else { return "↑" }
        if m == "uturn" { return "↶" }
        if m.contains("sharp") { return m.contains("left") ? "↰" : "↱" }
        if m.contains("slight") { return m.contains("left") ? "↖" : "↗" }
        if m.contains("left") { return "←" }
        if m.contains("right") { return "→" }
        return "↑"
    }
}

public enum TurnGenerator {
    public static func fromLocal(_ route: Route, projection: LocalProjection, roads: [Road], destinationName: String) -> NavRoute {
        let pts = route.points
        var steps: [NavStep] = []
        func nameAt(_ a: Vec2, _ b: Vec2) -> String? {
            guard let hit = Picker.nearestRoad(roads, (a + b) * 0.5), hit.2 < 15 else { return nil }
            return hit.0.name
        }
        func bearing(_ a: Vec2, _ b: Vec2) -> Double { (atan2(b.x - a.x, b.y - a.y) * 180 / .pi + 360).truncatingRemainder(dividingBy: 360) }
        func pathLength(_ from: Int, _ to: Int) -> Double {
            guard to > from else { return 0 }
            return (from + 1...to).reduce(0) { $0 + pts[$1].distance(to: pts[$1 - 1]) }
        }
        if pts.count >= 2 {
            var legStart = 0
            let n0 = nameAt(pts[0], pts[1])
            var pending = NavStep(instruction: Instructions.text(type: "depart", modifier: nil, name: n0, bearingAfter: bearing(pts[0], pts[1]), exit: nil, destination: destinationName),
                                  type: "depart", modifier: nil, streetName: n0, location: projection.toLatLon(pts[0]), distance: 0)
            if pts.count > 2 {
                for i in 1..<(pts.count - 1) {
                    let turn = Angles.wrap((bearing(pts[i], pts[i + 1]) - bearing(pts[i - 1], pts[i])) * .pi / 180) * 180 / .pi
                    if abs(turn) < 35 || pts[i].distance(to: pts[i + 1]) < 4 { continue }
                    pending.distance = pathLength(legStart, i)
                    steps.append(pending)
                    legStart = i
                    let modifier: String
                    switch turn {
                    case let t where abs(t) > 150: modifier = "uturn"
                    case let t where t > 100: modifier = "sharp right"
                    case let t where t > 55: modifier = "right"
                    case let t where t > 0: modifier = "slight right"
                    case let t where t < -100: modifier = "sharp left"
                    case let t where t < -55: modifier = "left"
                    default: modifier = "slight left"
                    }
                    let name = nameAt(pts[i], pts[i + 1])
                    pending = NavStep(instruction: Instructions.text(type: "turn", modifier: modifier, name: name, bearingAfter: nil, exit: nil, destination: destinationName),
                                      type: "turn", modifier: modifier, streetName: name, location: projection.toLatLon(pts[i]), distance: 0)
                }
            }
            pending.distance = pathLength(legStart, pts.count - 1)
            steps.append(pending)
            steps.append(NavStep(instruction: "Arrive at \(destinationName)", type: "arrive", modifier: nil, streetName: nil,
                                 location: projection.toLatLon(pts[pts.count - 1]), distance: 0))
        }
        let dist = route.lengthMeters
        return NavRoute(points: pts.map(projection.toLatLon), steps: steps, distanceMeters: dist, durationSeconds: dist / 1.4,
                        source: "Offline", destinationName: destinationName)
    }
}

public enum NavEvent: Equatable {
    case announce(String, urgent: Bool)
    case arrived(String)
    case offRoute
}

/// Progress tracking + announcement scheduling for a route (mirrors the Android Navigator).
public final class Navigator {
    public let route: NavRoute
    private let proj: LocalProjection
    private let line: [Vec2]
    public private(set) var nextStep: Int
    private var announced = Set<Int>()
    private var offCount = 0
    public private(set) var distanceToNext = Double.nan
    public private(set) var remaining: Double
    public private(set) var arrived = false

    public init(route: NavRoute) {
        self.route = route
        proj = LocalProjection(origin: route.points.first ?? LatLon(0, 0))
        line = route.points.map(proj.toLocal)
        nextStep = route.steps.count > 1 ? 1 : 0
        remaining = route.distanceMeters
    }

    public var currentStep: NavStep? { route.steps.indices.contains(nextStep) ? route.steps[nextStep] : nil }

    public func start() -> [NavEvent] {
        guard let first = route.steps.first else { return [] }
        let minutes = max(1, Int((route.durationSeconds / 60).rounded()))
        var text = "Route to \(route.destinationName): \(Navigator.formatDistance(route.distanceMeters)), about \(minutes) minutes on foot. \(first.instruction)."
        if let then = currentStep, nextStep != 0 { text += " Then \(then.instruction.lowercasedFirst)." }
        return [.announce(text, urgent: false)]
    }

    public func update(_ pos: LatLon) -> [NavEvent] {
        if arrived || route.steps.isEmpty { return [] }
        let p = proj.toLocal(pos)
        var events: [NavEvent] = []
        offCount = distanceToLine(p) > 40 ? offCount + 1 : 0
        if offCount == 3 { events.append(.offRoute) }
        guard let step = currentStep else { return events }
        let d = LocalProjection.distance(pos, step.location)
        distanceToNext = d
        remaining = d + route.steps[nextStep...].reduce(0) { $0 + $1.distance }
        if step.type == "arrive" {
            if d < 18 {
                arrived = true
                events.append(.arrived("You have arrived at \(route.destinationName)."))
            } else if d < 80, announced.insert(nextStep * 10 + 1).inserted {
                events.append(.announce("\(route.destinationName) is \(Navigator.formatDistance(d)) ahead.", urgent: false))
            }
            return events
        }
        if d < 22 {
            if announced.insert(nextStep * 10 + 2).inserted { events.append(.announce("\(step.instruction) now.", urgent: true)) }
            nextStep += 1
        } else if d < 70 {
            if announced.insert(nextStep * 10 + 1).inserted {
                events.append(.announce("\(Instructions.distancePhrase(d)), \(step.instruction.lowercasedFirst).", urgent: true))
            }
        } else if d < 220 {
            if announced.insert(nextStep * 10).inserted {
                events.append(.announce("\(Instructions.distancePhrase(d)), \(step.instruction.lowercasedFirst).", urgent: false))
            }
        }
        return events
    }

    private func distanceToLine(_ p: Vec2) -> Double {
        guard line.count >= 2 else { return 0 }
        var best = Double.greatestFiniteMagnitude
        for i in 1..<line.count { best = min(best, Picker.closestOnSegment(p, line[i - 1], line[i]).distance(to: p)) }
        return best
    }

    public static func formatDistance(_ m: Double) -> String {
        m >= 1000 ? String(format: "%.1f kilometers", m / 1000) : "\(Int((m / 10).rounded()) * 10) meters"
    }
}

/// Sun position (low-precision almanac) for real-time lighting.
public enum Sun {
    public struct Position: Sendable {
        public let azimuthDeg: Double
        public let elevationDeg: Double
        /// Unit vector towards the sun in the map frame (X east, Y up, Z south).
        public var direction: SIMD3<Float> {
            let az = azimuthDeg * .pi / 180, el = elevationDeg * .pi / 180
            return SIMD3(Float(sin(az) * cos(el)), Float(sin(el)), Float(-cos(az) * cos(el)))
        }
        public var daylight: Double { min(max((elevationDeg + 6) / 12, 0), 1) }
    }

    public static func position(at p: LatLon, date: Date) -> Position {
        let d = date.timeIntervalSince1970 / 86_400 - 10957.5
        let rad = Double.pi / 180
        let g = (357.529 + 0.98560028 * d) * rad
        let q = 280.459 + 0.98564736 * d
        let l = (q + 1.915 * sin(g) + 0.020 * sin(2 * g)) * rad
        let e = (23.439 - 0.00000036 * d) * rad
        let ra = atan2(cos(e) * sin(l), cos(l))
        let dec = asin(sin(e) * sin(l))
        let gmst = (18.697374558 + 24.06570982441908 * d).truncatingRemainder(dividingBy: 24)
        let ha = (gmst * 15 + p.lon) * rad - ra
        let lat = p.lat * rad
        let alt = asin(sin(lat) * sin(dec) + cos(lat) * cos(dec) * cos(ha))
        let az = atan2(-sin(ha), tan(dec) * cos(lat) - sin(lat) * cos(ha))
        return Position(azimuthDeg: (az * 180 / .pi + 360).truncatingRemainder(dividingBy: 360), elevationDeg: alt * 180 / .pi)
    }
}

extension String {
    var lowercasedFirst: String { isEmpty ? self : prefix(1).lowercased() + dropFirst() }
}

extension MeshBuilder {
    /// Low-poly trees scattered in parks (CITY mode). attr0 = -1, attr1 = 0 trunk / 1 foliage.
    public static func trees(_ areas: [Area], spacing: Double = 11, maxTrees: Int = 2500) -> HoloMesh {
        var w = MeshWriter(reserveVertices: 2048)
        var count = 0
        func hash(_ x: Double, _ y: Double) -> Double { let v = sin(x * 12.9898 + y * 78.233) * 43758.5453; return v - floor(v) }
        for a in areas where a.kind == .park {
            let xs = a.outline.map(\.x), ys = a.outline.map(\.y)
            guard let minX = xs.min(), let maxX = xs.max(), let minY = ys.min(), let maxY = ys.max() else { continue }
            var gy = minY + spacing / 2
            var row = 0
            while gy < maxY && count < maxTrees {
                var gx = minX + spacing / 2 + (row % 2 == 0 ? 0 : spacing / 2)
                while gx < maxX && count < maxTrees {
                    let h = hash(gx, gy)
                    let p = Vec2(gx + (h - 0.5) * spacing * 0.6, gy + (hash(gy, gx) - 0.5) * spacing * 0.6)
                    if Polygons.contains(a.outline, p) && h > 0.15 {
                        tree(&w, p, height: 6 + h * 6, radius: 2.2 + h * 1.6)
                        count += 1
                    }
                    gx += spacing
                }
                gy += spacing * 0.866
                row += 1
            }
        }
        return w.build()
    }

    static func tree(_ w: inout MeshWriter, _ at: Vec2, height: Double, radius: Double) {
        let sides = 6, trunkH = height * 0.3, tr = radius * 0.18
        for k in 0..<sides {
            let a0 = Double(k) * 2 * .pi / Double(sides), a1 = Double(k + 1) * 2 * .pi / Double(sides), am = (a0 + a1) / 2
            let t0 = SIMD3(at.x + tr * cos(a0), 0, -(at.y + tr * sin(a0))), t1 = SIMD3(at.x + tr * cos(a1), 0, -(at.y + tr * sin(a1)))
            let t2 = SIMD3(t1.x, trunkH, t1.z), t3 = SIMD3(t0.x, trunkH, t0.z)
            let nt = SIMD3<Double>(cos(am), 0, -sin(am))
            w.tri(t0, t1, t2, nt, false, false, false, -1, 0)
            w.tri(t0, t2, t3, nt, false, false, false, -1, 0)
            let b0 = SIMD3(at.x + radius * cos(a0), trunkH, -(at.y + radius * sin(a0)))
            let b1 = SIMD3(at.x + radius * cos(a1), trunkH, -(at.y + radius * sin(a1)))
            let top = SIMD3(at.x, height, -at.y)
            let nf = simdNormalize(SIMD3(cos(am), radius / (height - trunkH), -sin(am)))
            w.tri(b0, b1, top, nf, false, false, false, -1, 1)
            w.tri(b1, b0, SIMD3(at.x, trunkH, -at.y), SIMD3(0, -1, 0), false, false, false, -1, 1)
        }
    }
}
