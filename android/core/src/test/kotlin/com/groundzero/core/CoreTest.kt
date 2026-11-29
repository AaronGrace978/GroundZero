package com.groundzero.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CoreTest {
    private val origin = LatLon(40.7580, -73.9855)

    @Test fun projectionRoundTrip() {
        val proj = LocalProjection(origin)
        val p = LatLon(40.7612, -73.9790)
        val local = proj.toLocal(p)
        val back = proj.toLatLon(local)
        assertTrue(abs(back.lat - p.lat) < 1e-9 && abs(back.lon - p.lon) < 1e-9)
        // Local distance agrees with haversine within 0.1%.
        val hav = LocalProjection.distance(origin, p)
        assertTrue(abs(local.length() - hav) / hav < 1e-3, "local=${local.length()} hav=$hav")
    }

    @Test fun triangulatesConcavePolygon() {
        val l = listOf(Vec2(0.0, 0.0), Vec2(4.0, 0.0), Vec2(4.0, 1.0), Vec2(1.0, 1.0), Vec2(1.0, 4.0), Vec2(0.0, 4.0))
        val tris = Triangulator.triangulate(l)
        assertEquals((l.size - 2) * 3, tris.size)
        var area = 0.0
        for (i in tris.indices step 3) {
            val a = l[tris[i]]; val b = l[tris[i + 1]]; val c = l[tris[i + 2]]
            val ar = (b - a).cross(c - a) / 2
            assertTrue(ar > 0, "triangle must be CCW")
            area += ar
        }
        assertEquals(Polygons.signedArea(l), area, 1e-9)
    }

    @Test fun parsesOverpassJson() {
        val json = """
        {"elements":[
          {"type":"way","id":1,"nodes":[1,2,3,4,1],
           "geometry":[{"lat":40.7580,"lon":-73.9855},{"lat":40.7580,"lon":-73.9850},
                       {"lat":40.7584,"lon":-73.9850},{"lat":40.7584,"lon":-73.9855},{"lat":40.7580,"lon":-73.9855}],
           "tags":{"building":"office","building:levels":"10","name":"Test Tower"}},
          {"type":"way","id":2,"nodes":[10,11,12],
           "geometry":[{"lat":40.7570,"lon":-73.9860},{"lat":40.7575,"lon":-73.9860},{"lat":40.7580,"lon":-73.9860}],
           "tags":{"highway":"primary","name":"7th Ave"}},
          {"type":"way","id":3,"nodes":[20,21],
           "geometry":[{"lat":40.7570,"lon":-73.9860},{"lat":40.7575,"lon":-73.9861}],
           "tags":{"highway":"construction"}},
          {"type":"way","id":4,"nodes":[30,31,32,30],
           "geometry":[{"lat":40.7590,"lon":-73.9855},{"lat":40.7590,"lon":-73.9850},{"lat":40.7594,"lon":-73.9852},{"lat":40.7590,"lon":-73.9855}],
           "tags":{"building":"yes","height":"40 ft"}}
        ]}""".trimIndent()
        val d = OsmParser.parse(json, origin, 500.0)
        assertEquals(2, d.buildings.size)
        val tower = d.buildings.first { it.name == "Test Tower" }
        assertEquals(32.0, tower.height, 1e-9)
        assertTrue(Polygons.signedArea(tower.outline) > 0, "outline normalised to CCW")
        assertEquals(4, tower.outline.size)
        assertEquals(12.192, d.buildings.first { it.id == 4L }.height, 1e-6)
        assertEquals(1, d.roads.size)
        assertEquals(RoadClass.PRIMARY, d.roads[0].roadClass)
    }

    @Test fun parsesLengths() {
        assertEquals(12.5, OsmParser.parseLength("12.5 m")!!, 1e-9)
        assertEquals(12.5, OsmParser.parseLength("12,5")!!, 1e-9)
        assertEquals(3.048, OsmParser.parseLength("10'")!!, 1e-9)
    }

    @Test fun assemblesMultipolygonRings() {
        val a = listOf(Vec2(0.0, 0.0), Vec2(10.0, 0.0), Vec2(10.0, 10.0))
        val b = listOf(Vec2(0.0, 0.0), Vec2(0.0, 10.0), Vec2(10.0, 10.0)) // reversed direction
        val rings = RingAssembler.assemble(listOf(a, b))
        assertEquals(1, rings.size)
        assertEquals(4, rings[0].size)
    }

    @Test fun buildingMeshHasWallsRoofAndEdgeMask() {
        val b = Building(1, listOf(Vec2(0.0, 0.0), Vec2(10.0, 0.0), Vec2(10.0, 10.0), Vec2(0.0, 10.0)), 20.0)
        val m = MeshBuilder.buildings(listOf(b))
        // 4 walls * 2 tris + 2 roof tris
        assertEquals(10, m.triangleCount)
        // All feature ids are 1
        for (v in 0 until m.vertexCount) assertEquals(1f, m.attr0(v))
        // Roof triangles: every barycentric component >= 1 on at least one... all edges hidden.
        val roofStart = 8 * 3
        for (v in roofStart until m.vertexCount) {
            val o = v * HoloMesh.STRIDE
            val bary = floatArrayOf(m.data[o + 6], m.data[o + 7], m.data[o + 8])
            assertTrue(bary.all { it == 1f }, "roof edges hidden")
        }
        // Wall normals point outward: first wall runs along y=0 (south side) -> normal +Z (south).
        assertEquals(1f, m.data[5], 1e-6f)
    }

    @Test fun routesAlongStreets() {
        val d = DemoCity.generate(origin, 400.0)
        val g = RoadGraph(d.roads)
        assertTrue(g.nodeCount > 20)
        val r = g.route(Vec2(-150.0, -150.0), Vec2(170.0, 120.0))
        assertTrue(r.onStreets)
        val straight = Vec2(-150.0, -150.0).distanceTo(Vec2(170.0, 120.0))
        assertTrue(r.lengthMeters >= straight * 0.99, "route can't be shorter than straight line")
        assertTrue(r.lengthMeters < straight * 1.8, "route should be reasonably direct: ${r.lengthMeters} vs $straight")
    }

    @Test fun picksBuildingFromAbove() {
        val b = Building(1, listOf(Vec2(0.0, 0.0), Vec2(10.0, 0.0), Vec2(10.0, 10.0), Vec2(0.0, 10.0)), 20.0, name = "Hit Me")
        val data = MapData(origin, 100.0, listOf(b), emptyList(), emptyList(), "test")
        val mesh = MeshBuilder.buildings(data.buildings)
        // Looking straight down at (5, 5) north -> map z = -5.
        val hit = Picker.pick(Ray(5.0, 100.0, -5.0, 0.0, -1.0, 0.0), data, mesh, Vec2(0.0, 0.0), 100.0)
        assertNotNull(hit)
        assertTrue(hit is PickResult.BuildingHit)
        assertEquals(20.0, hit.hitHeight, 1e-6)
        // Miss -> ground.
        val miss = Picker.pick(Ray(50.0, 100.0, -50.0, 0.0, -1.0, 0.0), data, mesh, Vec2(0.0, 0.0), 100.0)
        assertTrue(miss is PickResult.GroundHit)
        // Outside visible radius -> nothing.
        val out = Picker.pick(Ray(500.0, 100.0, -500.0, 0.0, -1.0, 0.0), data, mesh, Vec2(0.0, 0.0), 100.0)
        assertEquals(null, out)
    }

    @Test fun sceneWaypointProducesPathMesh() {
        val s = MapScene()
        s.setData(DemoCity.generate(origin, 500.0))
        s.updatePlayerLocation(origin, 5.0)
        s.setWaypoint(Vec2(120.0, 200.0), "Target")
        assertNotNull(s.route)
        assertTrue(s.pathMesh.vertexCount > 0)
        s.zoomBy(2.0)
        assertEquals(125.0, s.viewRadius, 1e-9)
        assertTrue(s.buildingMesh.vertexCount > 1000)
    }

    @Test fun demoCityMeshesAreFinite() {
        val d = DemoCity.generate(origin)
        for (m in listOf(MeshBuilder.buildings(d.buildings), MeshBuilder.roads(d.roads), MeshBuilder.areas(d.areas),
            MeshBuilder.pin(), MeshBuilder.userMarker())) {
            assertTrue(m.vertexCount % 3 == 0)
            assertTrue(m.data.all { it.isFinite() })
        }
    }

    @Test fun overpassQueryContainsLayers() {
        val q = OverpassQuery.build(origin, 700)
        assertTrue("way[\"building\"](around:700,40.7580000,-73.9855000)" in q)
        assertTrue("out body geom" in q)
    }
}
