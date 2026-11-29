package com.groundzero.core

import kotlin.math.ln
import kotlin.math.pow

/**
 * Platform-independent hologram state: which data is loaded, its meshes, the zoom level,
 * where the player is, what is selected and the active route. Renderers read it; UI and
 * sensors write it. All lengths in map metres unless noted.
 */
class MapScene(
    /** Radius of the projected disc on the real floor, metres. */
    var floorRadius: Double = 1.5,
) {
    @Volatile var data: MapData? = null; private set
    @Volatile var buildingMesh: HoloMesh = HoloMesh.EMPTY; private set
    @Volatile var roadMesh: HoloMesh = HoloMesh.EMPTY; private set
    @Volatile var areaMesh: HoloMesh = HoloMesh.EMPTY; private set
    @Volatile var pathMesh: HoloMesh = HoloMesh.EMPTY; private set
    @Volatile var treeMesh: HoloMesh = HoloMesh.EMPTY; private set
    /** Bumped whenever a mesh changes so renderers know to re-upload. */
    @Volatile var geometryVersion = 0; private set
    @Volatile var pathVersion = 0; private set

    private var graph: RoadGraph? = null

    /** Map metres shown from the disc centre to its edge. */
    var viewRadius: Double = 250.0
        set(v) { field = v.coerceIn(MIN_VIEW_RADIUS, MAX_VIEW_RADIUS) }

    /** Floor metres per map metre. */
    val scale get() = floorRadius / viewRadius

    /** Exaggerates building heights so they read at tabletop scale. */
    var heightExaggeration = 1.0

    /** Player position in map metres (from GPS), smoothed. */
    var player: Vec2 = Vec2(0.0, 0.0); private set
    private var playerTarget: Vec2? = null
    var playerAccuracy = Double.NaN
    /** Player compass heading, radians clockwise from true north. */
    var playerHeading = 0.0

    /** Disc centre in map metres; follows the player when [follow] is on. */
    var center: Vec2 = Vec2(0.0, 0.0); private set
    var follow = true

    var selectedBuilding: Building? = null; private set
    var waypoint: Vec2? = null; private set
    var waypointLabel: String? = null; private set
    var route: Route? = null; private set

    /** Turn-by-turn route from the directions service, in lat/lon (survives data reloads). */
    var navRoute: NavRoute? = null; private set

    fun setData(d: MapData) {
        val b = MeshBuilder.buildings(d.buildings)
        val r = MeshBuilder.roads(d.roads)
        val a = MeshBuilder.areas(d.areas)
        val g = RoadGraph(d.roads)
        val t = MeshBuilder.trees(d.areas)
        synchronized(this) {
            // Re-express the player, waypoint and centre in the new data's origin.
            val oldProj = data?.projection
            if (oldProj != null) {
                player = d.projection.toLocal(oldProj.toLatLon(player))
                playerTarget = playerTarget?.let { d.projection.toLocal(oldProj.toLatLon(it)) }
                center = d.projection.toLocal(oldProj.toLatLon(center))
                waypoint = waypoint?.let { d.projection.toLocal(oldProj.toLatLon(it)) }
            }
            data = d
            buildingMesh = b; roadMesh = r; areaMesh = a; treeMesh = t; graph = g
            selectedBuilding = selectedBuilding?.let { sel -> d.buildings.firstOrNull { it.id == sel.id } }
            geometryVersion++
        }
        waypoint?.let { recomputeRoute() }
    }

    /** Feed a GPS fix. Returns the fix in map metres, or null if no data is loaded. */
    fun updatePlayerLocation(loc: LatLon, accuracy: Double): Vec2? {
        val d = data ?: return null
        val local = d.projection.toLocal(loc)
        val first = playerTarget == null
        playerTarget = local
        playerAccuracy = accuracy
        if (first) { player = local; if (follow) center = local }
        return local
    }

    /** Advance smoothing; call once per frame with frame time in seconds. */
    fun tick(dt: Double) {
        val target = playerTarget ?: return
        val k = 1.0 - 0.02.pow(dt) // ~98% of the way in one second
        val prev = player
        player = player + (target - player) * k
        if (follow) center = center + (player - center) * k
        // Re-route when the player has walked a meaningful distance.
        if (navRoute == null && waypoint != null && route != null && player.distanceTo(prev) > 0 &&
            player.distanceTo(route!!.points.first()) > 8.0
        ) recomputeRoute()
    }

    fun setCenterManually(c: Vec2) { follow = false; center = c }
    fun recenter() { follow = true; center = player }

    /** Zoom by a pinch factor (>1 = zoom in). */
    fun zoomBy(factor: Double) { viewRadius /= factor }

    /** True if the current view needs data from further out than we have loaded. */
    fun needsMoreData(): Boolean {
        val d = data ?: return true
        val distFromOrigin = center.length()
        return viewRadius + distFromOrigin > d.radiusMeters * 0.95
    }

    fun fetchRadiusFor(view: Double = viewRadius): Int {
        // Quantise to a few sizes so the cache gets hits.
        val sizes = intArrayOf(400, 700, 1100, 1600)
        return sizes.firstOrNull { it >= view * 1.3 + center.distanceTo(player) } ?: sizes.last()
    }

    fun select(result: PickResult?) {
        when (result) {
            null -> {}
            is PickResult.BuildingHit -> {
                selectedBuilding = result.building
                setWaypoint(result.point, describe(result.building))
            }
            is PickResult.RoadHit -> {
                selectedBuilding = null
                setWaypoint(result.point, result.road.name ?: "Street")
            }
            is PickResult.GroundHit -> {
                selectedBuilding = null
                setWaypoint(result.point, "Marker")
            }
        }
    }

    fun setWaypoint(p: Vec2, label: String) {
        navRoute = null
        waypoint = p
        waypointLabel = label
        recomputeRoute()
    }

    /** Shows a directions-service route (or an offline one) and puts the pin at its end. */
    fun setNavRoute(r: NavRoute) {
        val d = data ?: return
        navRoute = r
        waypoint = d.projection.toLocal(r.points.last())
        waypointLabel = r.destinationName
        selectedBuilding = null
        recomputeRoute()
    }

    /** Offline turn-by-turn for the current local route (used when the directions service is unreachable). */
    fun localNavRoute(): NavRoute? {
        val d = data ?: return null
        val r = route ?: return null
        return TurnGenerator.fromLocal(r, d.projection, d.roads, waypointLabel ?: "your destination")
    }

    fun clearWaypoint() {
        navRoute = null
        waypoint = null; waypointLabel = null; route = null; selectedBuilding = null
        pathMesh = HoloMesh.EMPTY
        pathVersion++
    }

    /** Path width stays ~2 cm on the floor regardless of zoom. */
    fun recomputeRoute() {
        val wp = waypoint ?: return
        val nr = navRoute
        val d = data
        if (nr != null && d != null) {
            route = Route(nr.points.map(d.projection::toLocal), onStreets = true)
            rebuildPathMesh()
            return
        }
        val g = graph
        val r = g?.route(player, wp) ?: Route.straight(player, wp)
        route = r
        rebuildPathMesh()
    }

    fun rebuildPathMesh() {
        val r = route ?: return
        pathMesh = MeshBuilder.path(r.points, width = 0.02 / scale, elevation = 0.6)
        pathVersion++
    }

    fun describe(b: Building): String = b.name ?: b.address ?: when (b.kind) {
        "yes" -> "Building"
        else -> b.kind.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    /** "1:166" style map scale for the HUD. */
    fun scaleLabel(): String = "1:${(1.0 / scale).toInt()}"

    /** Log-scale zoom position 0..1 for HUD gauges. */
    fun zoomLevel01(): Double =
        (ln(viewRadius / MIN_VIEW_RADIUS) / ln(MAX_VIEW_RADIUS / MIN_VIEW_RADIUS)).coerceIn(0.0, 1.0)

    companion object {
        const val MIN_VIEW_RADIUS = 40.0
        const val MAX_VIEW_RADIUS = 1200.0
    }
}
