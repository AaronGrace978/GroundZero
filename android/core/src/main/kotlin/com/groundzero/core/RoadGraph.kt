package com.groundzero.core

import java.util.PriorityQueue

/**
 * Walkable street graph built from OSM ways that share node ids. A* routes from the player
 * to a waypoint; if the graph is disconnected the caller falls back to a straight line.
 */
class RoadGraph(roads: List<Road>) {
    private val nodePos = HashMap<Long, Vec2>()
    private val adj = HashMap<Long, MutableList<Pair<Long, Double>>>()

    init {
        for (r in roads) {
            if (!r.roadClass.walkable) continue
            for (i in r.points.indices) {
                nodePos[r.nodeIds[i]] = r.points[i]
                if (i > 0) {
                    val a = r.nodeIds[i - 1]; val b = r.nodeIds[i]
                    if (a == b) continue
                    val d = r.points[i - 1].distanceTo(r.points[i])
                    adj.getOrPut(a) { ArrayList(4) }.add(b to d)
                    adj.getOrPut(b) { ArrayList(4) }.add(a to d)
                }
            }
        }
    }

    val nodeCount get() = nodePos.size

    fun nearestNode(p: Vec2): Long? {
        var best: Long? = null
        var bestD = Double.MAX_VALUE
        for ((id, v) in nodePos) {
            val d = (v.x - p.x) * (v.x - p.x) + (v.y - p.y) * (v.y - p.y)
            if (d < bestD) { bestD = d; best = id }
        }
        return best
    }

    /** Shortest path as polyline from [from] to [to], including the off-graph end legs. */
    fun route(from: Vec2, to: Vec2): Route {
        val s = nearestNode(from)
        val g = nearestNode(to)
        if (s == null || g == null) return Route.straight(from, to)
        val goalPos = nodePos.getValue(g)
        val gScore = HashMap<Long, Double>().apply { put(s, 0.0) }
        val came = HashMap<Long, Long>()
        val open = PriorityQueue<Pair<Long, Double>>(compareBy { it.second })
        open.add(s to nodePos.getValue(s).distanceTo(goalPos))
        val closed = HashSet<Long>()
        var found = false
        while (open.isNotEmpty()) {
            val (cur, _) = open.poll()
            if (cur == g) { found = true; break }
            if (!closed.add(cur)) continue
            val cg = gScore.getValue(cur)
            for ((nb, w) in adj[cur] ?: continue) {
                if (nb in closed) continue
                val tentative = cg + w
                if (tentative < (gScore[nb] ?: Double.MAX_VALUE)) {
                    gScore[nb] = tentative
                    came[nb] = cur
                    open.add(nb to tentative + nodePos.getValue(nb).distanceTo(goalPos))
                }
            }
        }
        if (!found) return Route.straight(from, to)
        val chain = ArrayList<Vec2>()
        var c: Long? = g
        while (c != null) {
            chain.add(nodePos.getValue(c))
            c = came[c]
        }
        chain.reverse()
        val pts = ArrayList<Vec2>(chain.size + 2)
        pts.add(from)
        pts.addAll(chain)
        pts.add(to)
        return Route(pts, onStreets = true)
    }
}

data class Route(val points: List<Vec2>, val onStreets: Boolean) {
    val lengthMeters: Double by lazy {
        var d = 0.0
        for (i in 1 until points.size) d += points[i].distanceTo(points[i - 1])
        d
    }

    /** Walking time at 1.4 m/s, in minutes. */
    val walkMinutes get() = lengthMeters / 1.4 / 60.0

    companion object {
        fun straight(a: Vec2, b: Vec2) = Route(listOf(a, b), onStreets = false)
    }
}
