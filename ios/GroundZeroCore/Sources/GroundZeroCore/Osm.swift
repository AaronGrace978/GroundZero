import Foundation

public enum OverpassQuery {
    /// Overpass servers tried in order. Replace with your own instance(s) for commercial builds.
    public static var endpoints = [
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    ]

    public static func build(center: LatLon, radius: Int) -> String {
        let a = String(format: "(around:%d,%.7f,%.7f)", radius, center.lat, center.lon)
        return """
        [out:json][timeout:40];
        (
          way["building"]\(a);
          relation["building"]["type"="multipolygon"]\(a);
          way["highway"]\(a);
          way["natural"="water"]\(a);
          way["leisure"~"^(park|garden|pitch)$"]\(a);
          way["landuse"~"^(grass|forest|recreation_ground)$"]\(a);
        );
        out body geom;
        """
    }
}

public enum OsmParser {
    public static let defaultLevelHeight = 3.2

    public enum ParseError: Error { case badJSON }

    public static func parse(_ data: Data, origin: LatLon, radius: Double, source: String = "OpenStreetMap") throws -> MapData {
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw ParseError.badJSON }
        let elements = root["elements"] as? [[String: Any]] ?? []
        let proj = LocalProjection(origin: origin)
        var buildings: [Building] = []
        var roads: [Road] = []
        var areas: [Area] = []

        func points(_ geom: Any?) -> [Vec2] {
            guard let g = geom as? [[String: Any]] else { return [] }
            return g.compactMap { p in
                guard let lat = num(p["lat"]), let lon = num(p["lon"]) else { return nil }
                return proj.toLocal(LatLon(lat, lon))
            }
        }

        for el in elements {
            guard let type = el["type"] as? String, let id = int64(el["id"]) else { continue }
            let tags = el["tags"] as? [String: String] ?? [:]
            if type == "way" {
                let pts = points(el["geometry"])
                let nodeIds = (el["nodes"] as? [Any])?.compactMap(int64) ?? []
                if tags["building"] != nil {
                    if let b = building(id, pts, tags) { buildings.append(b) }
                } else if let hw = tags["highway"] {
                    guard let rc = RoadClass.from(highway: hw), pts.count >= 2 else { continue }
                    let ids = nodeIds.count == pts.count ? nodeIds : pts.indices.map { -(id * 10_000 + Int64($0)) }
                    roads.append(Road(id: id, points: pts, nodeIds: ids, roadClass: rc, name: tags["name"]))
                } else if let kind = areaKind(tags) {
                    let ring = Polygons.normalizeRing(pts)
                    if ring.count >= 3 { areas.append(Area(id: id, outline: ring, kind: kind, name: tags["name"])) }
                }
            } else if type == "relation", tags["building"] != nil {
                let members = el["members"] as? [[String: Any]] ?? []
                let outers = members.filter { ($0["role"] as? String) == "outer" }.map { points($0["geometry"]) }
                for (i, ring) in RingAssembler.assemble(outers).enumerated() {
                    if let b = building(id * 100 + Int64(i), ring, tags) { buildings.append(b) }
                }
            }
        }
        return MapData(origin: origin, radiusMeters: radius, buildings: buildings, roads: roads, areas: areas, source: source)
    }

    static func areaKind(_ tags: [String: String]) -> AreaKind? {
        if tags["natural"] == "water" { return .water }
        if tags["leisure"] != nil || tags["landuse"] != nil { return .park }
        return nil
    }

    static func building(_ id: Int64, _ pts: [Vec2], _ tags: [String: String]) -> Building? {
        let ring = Polygons.normalizeRing(pts)
        guard ring.count >= 3, abs(Polygons.signedArea(ring)) >= 4 else { return nil }
        let levels = tags["building:levels"].flatMap(parseNumber)
        let minLevel = tags["building:min_level"].flatMap(parseNumber)
        let roofLevels = tags["roof:levels"].flatMap(parseNumber) ?? 0
        let kind = tags["building"] ?? "yes"
        let height = tags["height"].flatMap(parseLength)
            ?? levels.map { ($0 + roofLevels) * defaultLevelHeight }
            ?? defaultHeight(kind: kind, id: id)
        let minHeight = tags["min_height"].flatMap(parseLength) ?? minLevel.map { $0 * defaultLevelHeight } ?? 0
        guard height > minHeight else { return nil }
        var address: String?
        if let street = tags["addr:street"] {
            address = tags["addr:housenumber"].map { "\($0) \(street)" } ?? street
        }
        return Building(id: id, outline: ring, height: min(max(height, 2.5), 600), minHeight: minHeight,
                        name: tags["name"], kind: kind, address: address, levels: levels.map { Int($0) })
    }

    public static func defaultHeight(kind: String, id: Int64) -> Double {
        let jitter = Double((UInt64(bitPattern: id &* 2654435761) >> 16) & 0xFF) / 255.0
        switch kind {
        case "house", "detached", "semidetached_house", "bungalow", "terrace": return 6 + jitter * 3
        case "garage", "garages", "shed", "carport", "hut", "roof": return 3 + jitter
        case "apartments", "residential": return 12 + jitter * 9
        case "commercial", "office", "retail", "hotel": return 14 + jitter * 12
        case "industrial", "warehouse": return 8 + jitter * 4
        case "church", "cathedral": return 18 + jitter * 8
        default: return 8 + jitter * 6
        }
    }

    public static func parseLength(_ s: String) -> Double? {
        let t = s.trimmingCharacters(in: .whitespaces).lowercased()
        guard let n = parseNumber(t) else { return nil }
        return (t.hasSuffix("ft") || t.hasSuffix("'")) ? n * 0.3048 : n
    }

    public static func parseNumber(_ s: String) -> Double? {
        var buf = ""
        var started = false
        var seenSep = false
        for ch in s {
            if ch.isNumber { buf.append(ch); started = true }
            else if ch == "-" && !started { buf.append(ch) }
            else if (ch == "." || ch == ",") && started && !seenSep { buf.append("."); seenSep = true }
            else if started { break }
        }
        if buf.hasSuffix(".") { buf.removeLast() }
        return Double(buf)
    }

    static func num(_ v: Any?) -> Double? {
        if let d = v as? Double { return d }
        if let n = v as? NSNumber { return n.doubleValue }
        if let i = v as? Int { return Double(i) }
        return nil
    }

    static func int64(_ v: Any?) -> Int64? {
        if let i = v as? Int64 { return i }
        if let i = v as? Int { return Int64(i) }
        if let n = v as? NSNumber { return n.int64Value }
        if let d = v as? Double { return Int64(d) }
        return nil
    }
}

/// Joins open multipolygon member ways into closed rings.
public enum RingAssembler {
    public static func assemble(_ segments: [[Vec2]], tol: Double = 0.1) -> [[Vec2]] {
        var pending = segments.filter { $0.count >= 2 }
        var rings: [[Vec2]] = []
        while !pending.isEmpty {
            var ring = pending.removeFirst()
            var progress = true
            while ring.first!.distance(to: ring.last!) > tol && progress {
                progress = false
                for (i, s) in pending.enumerated() {
                    if ring.last!.distance(to: s.first!) <= tol { ring += s.dropFirst() }
                    else if ring.last!.distance(to: s.last!) <= tol { ring += s.reversed().dropFirst() }
                    else if ring.first!.distance(to: s.last!) <= tol { ring = Array(s.dropLast()) + ring }
                    else if ring.first!.distance(to: s.first!) <= tol { ring = Array(s.reversed().dropLast()) + ring }
                    else { continue }
                    pending.remove(at: i)
                    progress = true
                    break
                }
            }
            if ring.first!.distance(to: ring.last!) <= tol {
                let n = Polygons.normalizeRing(ring)
                if n.count >= 3 { rings.append(n) }
            }
        }
        return rings
    }
}
