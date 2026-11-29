package com.groundzero.core

import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Procedural stand-in city used for demo mode (no GPS / offline / emulator) and tests.
 * Produces the same [MapData] shape as the OSM parser.
 */
object DemoCity {
    fun generate(origin: LatLon, radius: Double = 600.0, seed: Int = 7): MapData {
        val rnd = Random(seed)
        val block = 96.0
        val angle = Math.toRadians(17.0)
        val ca = cos(angle); val sa = sin(angle)
        fun rot(x: Double, y: Double) = Vec2(x * ca - y * sa, x * sa + y * ca)

        val steps = (radius / block).toInt() + 1
        val roads = ArrayList<Road>()
        var nid = 1L
        val gridIds = HashMap<Pair<Int, Int>, Long>()
        fun idAt(i: Int, j: Int) = gridIds.getOrPut(i to j) { nid++ }
        var rid = 1L
        for (i in -steps..steps) {
            // Streets running north-south (constant i) and east-west (constant j).
            val ns = (-steps..steps).map { j -> rot(i * block, j * block) }
            val nsIds = (-steps..steps).map { j -> idAt(i, j) }
            val ew = (-steps..steps).map { j -> rot(j * block, i * block) }
            val ewIds = (-steps..steps).map { j -> idAt(j, i) }
            val nsClass = if (i % 4 == 0) RoadClass.PRIMARY else RoadClass.RESIDENTIAL
            val ewClass = if (i % 3 == 0) RoadClass.SECONDARY else RoadClass.RESIDENTIAL
            roads.add(Road(rid++, ns, nsIds, nsClass, "${ordinal(i + steps + 1)} Avenue"))
            roads.add(Road(rid++, ew, ewIds, ewClass, "${ordinal(i + steps + 1)} Street"))
        }

        val buildings = ArrayList<Building>()
        val areas = ArrayList<Area>()
        var bid = 1L
        val parkI = 1; val parkJ = -1
        for (i in -steps until steps) for (j in -steps until steps) {
            val x0 = i * block; val y0 = j * block
            val cx = x0 + block / 2; val cy = y0 + block / 2
            if (cx * cx + cy * cy > radius * radius * 1.2) continue
            val inset = 9.0
            if (i == parkI && j == parkJ) {
                areas.add(Area(bid++, listOf(
                    rot(x0 + inset, y0 + inset), rot(x0 + block - inset, y0 + inset),
                    rot(x0 + block - inset, y0 + block - inset), rot(x0 + inset, y0 + block - inset),
                ), AreaKind.PARK, "Liberty Park"))
                continue
            }
            if (i == -2 && j == 1) {
                // Plaza tower: an L-shaped landmark.
                val ring = listOf(
                    Vec2(x0 + 20, y0 + 20), Vec2(x0 + 76, y0 + 20), Vec2(x0 + 76, y0 + 44),
                    Vec2(x0 + 44, y0 + 44), Vec2(x0 + 44, y0 + 76), Vec2(x0 + 20, y0 + 76),
                ).map { rot(it.x, it.y) }
                buildings.add(Building(bid++, ring, 160.0, name = "Meridian Tower", kind = "office", levels = 48))
                continue
            }
            // Subdivide the block into lots.
            val lots = 2 + rnd.nextInt(2)
            val inner = block - inset * 2
            val lot = inner / lots
            for (a in 0 until lots) for (b in 0 until lots) {
                if (rnd.nextDouble() < 0.12) continue
                val lx = x0 + inset + a * lot + 2; val ly = y0 + inset + b * lot + 2
                val w = lot - 4 - rnd.nextDouble() * 6; val h = lot - 4 - rnd.nextDouble() * 6
                val dist = kotlin.math.sqrt(cx * cx + cy * cy)
                val downtown = (1.0 - dist / radius).coerceIn(0.0, 1.0)
                val levels = 2 + (rnd.nextDouble() * (4 + downtown * 26)).toInt()
                val ring = listOf(Vec2(lx, ly), Vec2(lx + w, ly), Vec2(lx + w, ly + h), Vec2(lx, ly + h))
                    .map { rot(it.x, it.y) }
                buildings.add(Building(bid++, ring, levels * 3.2, kind = if (levels > 8) "office" else "apartments",
                    levels = levels, address = "${100 + rnd.nextInt(900)} ${ordinal(i + steps + 1)} Avenue"))
            }
        }
        // A river crossing the east side.
        val river = ArrayList<Vec2>()
        val riverBack = ArrayList<Vec2>()
        var t = -radius
        while (t <= radius) {
            val x = radius * 0.72 + 30 * sin(t / 120)
            river.add(Vec2(x, t)); riverBack.add(Vec2(x + 55, t))
            t += 40
        }
        val water = Polygons.normalizeRing(river + riverBack.reversed())
        areas.add(Area(bid++, water, AreaKind.WATER, "East River"))
        val dry = buildings.filter { b -> !Polygons.containsPoint(water, b.centroid) && b.centroid.x < radius * 0.70 }
        return MapData(origin, radius, dry, roads, areas, "Demo city (procedural)")
    }

    private fun ordinal(n: Int): String {
        val suffix = if (n % 100 in 11..13) "th" else when (n % 10) { 1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th" }
        return "$n$suffix"
    }
}
