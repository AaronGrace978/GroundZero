import Foundation

/// Platform-independent hologram state shared by renderer, sensors and UI (thread-safe via lock).
public final class MapScene: @unchecked Sendable {
    public static let minViewRadius = 40.0
    public static let maxViewRadius = 1200.0

    private let lock = NSRecursiveLock()
    public func locked<T>(_ body: () throws -> T) rethrows -> T { lock.lock(); defer { lock.unlock() }; return try body() }

    public var floorRadius: Double = 1.5
    public private(set) var data: MapData?
    public private(set) var buildingMesh = HoloMesh.empty
    public private(set) var roadMesh = HoloMesh.empty
    public private(set) var areaMesh = HoloMesh.empty
    public private(set) var pathMesh = HoloMesh.empty
    public private(set) var treeMesh = HoloMesh.empty
    /// Turn-by-turn route from the directions service (survives data reloads).
    public private(set) var navRoute: NavRoute?
    public private(set) var geometryVersion = 0
    public private(set) var pathVersion = 0
    private var graph: RoadGraph?

    public var viewRadius: Double = 250 {
        didSet { viewRadius = min(max(viewRadius, MapScene.minViewRadius), MapScene.maxViewRadius) }
    }
    public var scale: Double { floorRadius / viewRadius }
    public var heightExaggeration = 1.0

    public private(set) var player = Vec2.zero
    private var playerTarget: Vec2?
    public var playerAccuracy = Double.nan
    public var playerHeading = 0.0
    public private(set) var center = Vec2.zero
    public var follow = true

    public private(set) var selectedBuilding: Building?
    public private(set) var waypoint: Vec2?
    public private(set) var waypointLabel: String?
    public private(set) var route: Route?
    private var pathScale = 0.0

    public init() {}

    public func setData(_ d: MapData) {
        let b = MeshBuilder.buildings(d.buildings)
        let r = MeshBuilder.roads(d.roads)
        let a = MeshBuilder.areas(d.areas)
        let g = RoadGraph(roads: d.roads)
        let t = MeshBuilder.trees(d.areas)
        locked {
            if let old = data?.projection {
                let np = d.projection
                player = np.toLocal(old.toLatLon(player))
                playerTarget = playerTarget.map { np.toLocal(old.toLatLon($0)) }
                center = np.toLocal(old.toLatLon(center))
                waypoint = waypoint.map { np.toLocal(old.toLatLon($0)) }
            }
            data = d
            buildingMesh = b; roadMesh = r; areaMesh = a; treeMesh = t; graph = g
            if let sel = selectedBuilding { selectedBuilding = d.buildings.first { $0.id == sel.id } }
            geometryVersion += 1
            if waypoint != nil { recomputeRoute() }
        }
    }

    @discardableResult
    public func updatePlayerLocation(_ loc: LatLon, accuracy: Double) -> Vec2? {
        locked {
            guard let d = data else { return nil }
            let local = d.projection.toLocal(loc)
            let first = playerTarget == nil
            playerTarget = local
            playerAccuracy = accuracy
            if first { player = local; if follow { center = local } }
            return local
        }
    }

    public func tick(_ dt: Double) {
        locked {
            guard let target = playerTarget else { return }
            let k = 1 - pow(0.02, dt)
            player = player + (target - player) * k
            if follow { center = center + (player - center) * k }
            if navRoute == nil, waypoint != nil, let r = route, player.distance(to: r.points[0]) > 8 { recomputeRoute() }
            if route != nil && pathScale > 0 && (scale / pathScale > 1.15 || pathScale / scale > 1.15) { rebuildPathMesh() }
        }
    }

    public func recenter() { locked { follow = true; center = player } }
    public func zoom(by factor: Double) { locked { viewRadius /= factor } }

    public var needsMoreData: Bool {
        locked {
            guard let d = data else { return true }
            return viewRadius + center.length > d.radiusMeters * 0.95
        }
    }

    public func fetchRadius() -> Int {
        locked {
            let sizes = [400, 700, 1100, 1600]
            return sizes.first { Double($0) >= viewRadius * 1.3 + center.distance(to: player) } ?? sizes.last!
        }
    }

    public func select(_ result: PickResult?) {
        locked {
            guard let result else { return }
            switch result {
            case .building(let b, let p, _):
                selectedBuilding = b
                setWaypoint(p, label: describe(b))
            case .road(let r, let p):
                selectedBuilding = nil
                setWaypoint(p, label: r.name ?? "Street")
            case .ground(let p):
                selectedBuilding = nil
                setWaypoint(p, label: "Marker")
            }
        }
    }

    public func setWaypoint(_ p: Vec2, label: String) {
        locked { navRoute = nil; waypoint = p; waypointLabel = label; recomputeRoute() }
    }

    public func setNavRoute(_ r: NavRoute) {
        locked {
            guard let d = data, let last = r.points.last else { return }
            navRoute = r
            waypoint = d.projection.toLocal(last)
            waypointLabel = r.destinationName
            selectedBuilding = nil
            recomputeRoute()
        }
    }

    public func localNavRoute() -> NavRoute? {
        locked {
            guard let d = data, let r = route else { return nil }
            return TurnGenerator.fromLocal(r, projection: d.projection, roads: d.roads, destinationName: waypointLabel ?? "your destination")
        }
    }

    public func clearWaypoint() {
        locked {
            navRoute = nil
            waypoint = nil; waypointLabel = nil; route = nil; selectedBuilding = nil
            pathMesh = .empty; pathVersion += 1
        }
    }

    public func recomputeRoute() {
        locked {
            guard let wp = waypoint else { return }
            if let nr = navRoute, let d = data {
                route = Route(points: nr.points.map(d.projection.toLocal), onStreets: true)
                rebuildPathMesh()
                return
            }
            route = graph?.route(from: player, to: wp) ?? .straight(player, wp)
            rebuildPathMesh()
        }
    }

    public func rebuildPathMesh() {
        locked {
            guard let r = route else { return }
            pathMesh = MeshBuilder.path(r.points, width: 0.02 / scale, elevation: 0.6)
            pathScale = scale
            pathVersion += 1
        }
    }

    public func selectedFeatureId() -> Float {
        locked {
            guard let sel = selectedBuilding, let idx = data?.buildings.firstIndex(where: { $0.id == sel.id }) else { return -1 }
            return Float(idx + 1)
        }
    }

    public func describe(_ b: Building) -> String {
        if let n = b.name { return n }
        if let a = b.address { return a }
        return b.kind == "yes" ? "Building" : b.kind.replacingOccurrences(of: "_", with: " ").capitalized
    }

    public var scaleLabel: String { "1:\(Int(1 / scale))" }
    public var zoomLevel01: Double {
        min(max(log(viewRadius / MapScene.minViewRadius) / log(MapScene.maxViewRadius / MapScene.minViewRadius), 0), 1)
    }
}
