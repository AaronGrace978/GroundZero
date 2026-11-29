import Foundation

public struct Route: Sendable {
    public let points: [Vec2]
    public let onStreets: Bool
    public var lengthMeters: Double {
        zip(points, points.dropFirst()).reduce(0) { $0 + $1.0.distance(to: $1.1) }
    }
    public var walkMinutes: Double { lengthMeters / 1.4 / 60 }
    public static func straight(_ a: Vec2, _ b: Vec2) -> Route { Route(points: [a, b], onStreets: false) }
}

/// Walkable street graph from OSM ways sharing node ids; A* routing.
public final class RoadGraph: @unchecked Sendable {
    private var nodePos: [Int64: Vec2] = [:]
    private var adj: [Int64: [(Int64, Double)]] = [:]

    public init(roads: [Road]) {
        for r in roads where r.roadClass.walkable {
            for i in r.points.indices {
                nodePos[r.nodeIds[i]] = r.points[i]
                if i > 0 {
                    let a = r.nodeIds[i - 1], b = r.nodeIds[i]
                    if a == b { continue }
                    let d = r.points[i - 1].distance(to: r.points[i])
                    adj[a, default: []].append((b, d))
                    adj[b, default: []].append((a, d))
                }
            }
        }
    }

    public var nodeCount: Int { nodePos.count }

    public func nearestNode(_ p: Vec2) -> Int64? {
        var best: Int64?
        var bestD = Double.greatestFiniteMagnitude
        for (id, v) in nodePos {
            let d = (v.x - p.x) * (v.x - p.x) + (v.y - p.y) * (v.y - p.y)
            if d < bestD { bestD = d; best = id }
        }
        return best
    }

    public func route(from: Vec2, to: Vec2) -> Route {
        guard let s = nearestNode(from), let g = nearestNode(to), let goal = nodePos[g] else { return .straight(from, to) }
        var gScore: [Int64: Double] = [s: 0]
        var came: [Int64: Int64] = [:]
        var closed = Set<Int64>()
        var heap = MinHeap()
        heap.push(s, nodePos[s]!.distance(to: goal))
        var found = false
        while let cur = heap.pop() {
            if cur == g { found = true; break }
            if closed.contains(cur) { continue }
            closed.insert(cur)
            let cg = gScore[cur]!
            for (nb, w) in adj[cur] ?? [] where !closed.contains(nb) {
                let t = cg + w
                if t < gScore[nb] ?? .greatestFiniteMagnitude {
                    gScore[nb] = t
                    came[nb] = cur
                    heap.push(nb, t + nodePos[nb]!.distance(to: goal))
                }
            }
        }
        guard found else { return .straight(from, to) }
        var chain: [Vec2] = []
        var c: Int64? = g
        while let cc = c { chain.append(nodePos[cc]!); c = came[cc] }
        return Route(points: [from] + chain.reversed() + [to], onStreets: true)
    }
}

/// Binary min-heap keyed by priority.
struct MinHeap {
    private var items: [(Int64, Double)] = []
    mutating func push(_ id: Int64, _ pr: Double) {
        items.append((id, pr))
        var i = items.count - 1
        while i > 0 {
            let p = (i - 1) / 2
            if items[p].1 <= items[i].1 { break }
            items.swapAt(p, i); i = p
        }
    }
    mutating func pop() -> Int64? {
        guard !items.isEmpty else { return nil }
        let top = items[0].0
        let last = items.removeLast()
        if !items.isEmpty {
            items[0] = last
            var i = 0
            while true {
                let l = 2 * i + 1, r = l + 1
                var m = i
                if l < items.count && items[l].1 < items[m].1 { m = l }
                if r < items.count && items[r].1 < items[m].1 { m = r }
                if m == i { break }
                items.swapAt(i, m); i = m
            }
        }
        return top
    }
}
