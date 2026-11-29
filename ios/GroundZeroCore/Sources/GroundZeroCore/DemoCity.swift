import Foundation

/// Procedural stand-in city for demo/offline/simulator use. Deterministic.
public enum DemoCity {
    public static func generate(origin: LatLon, radius: Double = 600, seed: UInt64 = 7) -> MapData {
        var rng = SplitMix(seed: seed)
        let block = 96.0
        let angle = 17.0 * Double.pi / 180
        let ca = cos(angle), sa = sin(angle)
        func rot(_ x: Double, _ y: Double) -> Vec2 { Vec2(x * ca - y * sa, x * sa + y * ca) }
        let steps = Int(radius / block) + 1

        var roads: [Road] = []
        var gridIds: [Int: Int64] = [:]
        var nid: Int64 = 1
        func idAt(_ i: Int, _ j: Int) -> Int64 {
            let k = (i + 1000) * 10_000 + (j + 1000)
            if let v = gridIds[k] { return v }
            gridIds[k] = nid; nid += 1; return nid - 1
        }
        var rid: Int64 = 1
        let span = Array(-steps...steps)
        for i in span {
            let ns = span.map { rot(Double(i) * block, Double($0) * block) }
            let nsIds = span.map { idAt(i, $0) }
            let ew = span.map { rot(Double($0) * block, Double(i) * block) }
            let ewIds = span.map { idAt($0, i) }
            roads.append(Road(id: rid, points: ns, nodeIds: nsIds, roadClass: i % 4 == 0 ? .primary : .residential,
                              name: "\(ordinal(i + steps + 1)) Avenue")); rid += 1
            roads.append(Road(id: rid, points: ew, nodeIds: ewIds, roadClass: i % 3 == 0 ? .secondary : .residential,
                              name: "\(ordinal(i + steps + 1)) Street")); rid += 1
        }

        var buildings: [Building] = []
        var areas: [Area] = []
        var bid: Int64 = 1
        for i in -steps..<steps {
            for j in -steps..<steps {
                let x0 = Double(i) * block, y0 = Double(j) * block
                let cx = x0 + block / 2, cy = y0 + block / 2
                if cx * cx + cy * cy > radius * radius * 1.2 { continue }
                let inset = 9.0
                if i == 1 && j == -1 {
                    areas.append(Area(id: bid, outline: [rot(x0 + inset, y0 + inset), rot(x0 + block - inset, y0 + inset),
                                                         rot(x0 + block - inset, y0 + block - inset), rot(x0 + inset, y0 + block - inset)],
                                      kind: .park, name: "Liberty Park")); bid += 1
                    continue
                }
                if i == -2 && j == 1 {
                    let ring = [Vec2(x0 + 20, y0 + 20), Vec2(x0 + 76, y0 + 20), Vec2(x0 + 76, y0 + 44),
                                Vec2(x0 + 44, y0 + 44), Vec2(x0 + 44, y0 + 76), Vec2(x0 + 20, y0 + 76)].map { rot($0.x, $0.y) }
                    buildings.append(Building(id: bid, outline: ring, height: 160, name: "Meridian Tower", kind: "office", levels: 48)); bid += 1
                    continue
                }
                let lots = 2 + Int(rng.next() % 2)
                let lot = (block - inset * 2) / Double(lots)
                for a in 0..<lots {
                    for b in 0..<lots {
                        if rng.unit() < 0.12 { continue }
                        let lx = x0 + inset + Double(a) * lot + 2, ly = y0 + inset + Double(b) * lot + 2
                        let w = lot - 4 - rng.unit() * 6, h = lot - 4 - rng.unit() * 6
                        let downtown = min(max(1 - (cx * cx + cy * cy).squareRoot() / radius, 0), 1)
                        let levels = 2 + Int(rng.unit() * (4 + downtown * 26))
                        let ring = [Vec2(lx, ly), Vec2(lx + w, ly), Vec2(lx + w, ly + h), Vec2(lx, ly + h)].map { rot($0.x, $0.y) }
                        buildings.append(Building(id: bid, outline: ring, height: Double(levels) * 3.2,
                                                  kind: levels > 8 ? "office" : "apartments",
                                                  address: "\(100 + Int(rng.next() % 900)) \(ordinal(i + steps + 1)) Avenue",
                                                  levels: levels)); bid += 1
                    }
                }
            }
        }
        var river: [Vec2] = [], back: [Vec2] = []
        var t = -radius
        while t <= radius {
            let x = radius * 0.72 + 30 * sin(t / 120)
            river.append(Vec2(x, t)); back.append(Vec2(x + 55, t))
            t += 40
        }
        let water = Polygons.normalizeRing(river + back.reversed())
        areas.append(Area(id: bid, outline: water, kind: .water, name: "East River"))
        let dry = buildings.filter { !Polygons.contains(water, $0.centroid) && $0.centroid.x < radius * 0.70 }
        return MapData(origin: origin, radiusMeters: radius, buildings: dry, roads: roads, areas: areas, source: "Demo city (procedural)")
    }

    static func ordinal(_ n: Int) -> String {
        let suffix: String
        if (11...13).contains(n % 100) { suffix = "th" } else {
            switch n % 10 { case 1: suffix = "st"; case 2: suffix = "nd"; case 3: suffix = "rd"; default: suffix = "th" }
        }
        return "\(n)\(suffix)"
    }
}

/// Small deterministic PRNG (SplitMix64).
struct SplitMix {
    var state: UInt64
    init(seed: UInt64) { state = seed }
    mutating func next() -> UInt64 {
        state &+= 0x9E3779B97F4A7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58476D1CE4E5B9
        z = (z ^ (z >> 27)) &* 0x94D049BB133111EB
        return z ^ (z >> 31)
    }
    mutating func unit() -> Double { Double(next() >> 11) / Double(1 << 53) }
}
