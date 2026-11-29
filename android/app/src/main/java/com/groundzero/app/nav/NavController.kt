package com.groundzero.app.nav

import com.groundzero.core.Geocoder
import com.groundzero.core.Http
import com.groundzero.core.LatLon
import com.groundzero.core.MapScene
import com.groundzero.core.NavEvent
import com.groundzero.core.NavRoute
import com.groundzero.core.Navigator
import com.groundzero.core.OsrmDirections
import com.groundzero.core.Place
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Destination search + turn-by-turn guidance. Online: Nominatim + OSRM foot routing.
 * Offline/failure: routes on the loaded street graph and synthesizes the turns locally.
 */
class NavController(
    private val scope: CoroutineScope,
    private val scene: MapScene,
    private val listener: Listener,
) {
    interface Listener {
        fun onRouteReady(route: NavRoute, rerouted: Boolean)
        fun onNavEvent(event: NavEvent)
        fun onNavError(message: String)
        fun onNavStopped()
    }

    var navigator: Navigator? = null; private set
    private var lastReroute = 0L

    val active get() = navigator != null

    suspend fun search(query: String, near: LatLon?): List<Place> = withContext(Dispatchers.IO) {
        Geocoder.throttle()
        val r = Http.get(Geocoder.searchUrl(query, near))
        if (r.code != 200) throw IllegalStateException("Search failed (${r.code})")
        Geocoder.rankByDistance(Geocoder.parse(r.body), near)
    }

    /** Search and immediately route to the best (nearest relevant) match. */
    fun searchAndGo(query: String, near: LatLon?) {
        scope.launch {
            val places = runCatching { search(query, near) }.getOrElse {
                listener.onNavError("I couldn't reach the search service."); return@launch
            }
            val best = places.firstOrNull() ?: run { listener.onNavError("I couldn't find $query nearby."); return@launch }
            navigateTo(best, near ?: return@launch)
        }
    }

    fun navigateTo(place: Place, from: LatLon, rerouted: Boolean = false) {
        scope.launch {
            val route = withContext(Dispatchers.IO) {
                runCatching {
                    val r = Http.get(OsrmDirections.url(from, place.location))
                    if (r.code == 200) OsrmDirections.parse(r.body, place.name) else null
                }.getOrNull()
            } ?: offlineRoute(place)
            if (route == null) {
                listener.onNavError("I couldn't find a walking route to ${place.name}.")
                return@launch
            }
            synchronized(scene) { scene.setNavRoute(route) }
            navigator = Navigator(route)
            destination = place
            listener.onRouteReady(route, rerouted)
            if (!rerouted) navigator?.start()?.forEach(listener::onNavEvent)
        }
    }

    private var destination: Place? = null

    private suspend fun offlineRoute(place: Place): NavRoute? = withContext(Dispatchers.Default) {
        synchronized(scene) {
            val d = scene.data ?: return@synchronized null
            scene.setWaypoint(d.projection.toLocal(place.location), place.name)
            scene.localNavRoute()?.copy(destinationName = place.name)
        }
    }

    fun onLocation(pos: LatLon) {
        val nav = navigator ?: return
        for (e in nav.update(pos)) {
            if (e is NavEvent.OffRoute) {
                val now = System.currentTimeMillis()
                val dest = destination
                if (dest != null && now - lastReroute > 15_000) {
                    lastReroute = now
                    listener.onNavEvent(NavEvent.Announce("Recalculating.", true))
                    navigateTo(dest, pos, rerouted = true)
                }
                continue
            }
            listener.onNavEvent(e)
            if (e is NavEvent.Arrived) navigator = null
        }
    }

    /** Drops guidance without clearing the map (e.g. the user tapped a new target). */
    fun navigatorStopSilently() {
        val wasActive = navigator != null
        navigator = null
        destination = null
        if (wasActive) listener.onNavStopped()
    }

    fun stop() {
        navigator = null
        destination = null
        synchronized(scene) { scene.clearWaypoint() }
        listener.onNavStopped()
    }
}
