import XCTest
@testable import GroundZeroCore

final class CoreTests: XCTestCase {
    let origin = LatLon(40.7580, -73.9855)

    func testProjectionRoundTrip() {
        let proj = LocalProjection(origin: origin)
        let p = LatLon(40.7612, -73.9790)
        let local = proj.toLocal(p)
        let back = proj.toLatLon(local)
        XCTAssertEqual(back.lat, p.lat, accuracy: 1e-9)
        XCTAssertEqual(back.lon, p.lon, accuracy: 1e-9)
        let hav = LocalProjection.distance(origin, p)
        XCTAssertLessThan(abs(local.length - hav) / hav, 1e-3)
    }

    func testTriangulatesConcavePolygon() {
        let l = [Vec2(0, 0), Vec2(4, 0), Vec2(4, 1), Vec2(1, 1), Vec2(1, 4), Vec2(0, 4)]
        let tris = Triangulator.triangulate(l)
        XCTAssertEqual(tris.count, (l.count - 2) * 3)
        var area = 0.0
        for i in stride(from: 0, to: tris.count, by: 3) {
            let a = l[tris[i]], b = l[tris[i + 1]], c = l[tris[i + 2]]
            let ar = (b - a).cross(c - a) / 2
            XCTAssertGreaterThan(ar, 0)
            area += ar
        }
        XCTAssertEqual(area, Polygons.signedArea(l), accuracy: 1e-9)
    }

    func testParsesOverpassJSON() throws {
        let json = """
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
        ]}
        """
        let d = try OsmParser.parse(Data(json.utf8), origin: origin, radius: 500)
        XCTAssertEqual(d.buildings.count, 2)
        let tower = d.buildings.first { $0.name == "Test Tower" }!
        XCTAssertEqual(tower.height, 32, accuracy: 1e-9)
        XCTAssertGreaterThan(Polygons.signedArea(tower.outline), 0)
        XCTAssertEqual(tower.outline.count, 4)
        XCTAssertEqual(d.buildings.first { $0.id == 4 }!.height, 12.192, accuracy: 1e-6)
        XCTAssertEqual(d.roads.count, 1)
        XCTAssertEqual(d.roads[0].roadClass, .primary)
    }

    func testParsesLengths() {
        XCTAssertEqual(OsmParser.parseLength("12.5 m")!, 12.5, accuracy: 1e-9)
        XCTAssertEqual(OsmParser.parseLength("12,5")!, 12.5, accuracy: 1e-9)
        XCTAssertEqual(OsmParser.parseLength("10'")!, 3.048, accuracy: 1e-9)
    }

    func testAssemblesRings() {
        let a = [Vec2(0, 0), Vec2(10, 0), Vec2(10, 10)]
        let b = [Vec2(0, 0), Vec2(0, 10), Vec2(10, 10)]
        let rings = RingAssembler.assemble([a, b])
        XCTAssertEqual(rings.count, 1)
        XCTAssertEqual(rings[0].count, 4)
    }

    func testBuildingMesh() {
        let b = Building(id: 1, outline: [Vec2(0, 0), Vec2(10, 0), Vec2(10, 10), Vec2(0, 10)], height: 20)
        let m = MeshBuilder.buildings([b])
        XCTAssertEqual(m.triangleCount, 10)
        for v in 0..<m.vertexCount { XCTAssertEqual(m.attr0(v), 1) }
        for v in (8 * 3)..<m.vertexCount {
            let o = v * HoloMesh.stride
            XCTAssertEqual(m.data[o + 6], 1); XCTAssertEqual(m.data[o + 7], 1); XCTAssertEqual(m.data[o + 8], 1)
        }
        XCTAssertEqual(m.data[5], 1, accuracy: 1e-6)
    }

    func testRoutesAlongStreets() {
        let d = DemoCity.generate(origin: origin, radius: 400)
        let g = RoadGraph(roads: d.roads)
        XCTAssertGreaterThan(g.nodeCount, 20)
        let r = g.route(from: Vec2(-150, -150), to: Vec2(170, 120))
        XCTAssertTrue(r.onStreets)
        let straight = Vec2(-150, -150).distance(to: Vec2(170, 120))
        XCTAssertGreaterThanOrEqual(r.lengthMeters, straight * 0.99)
        XCTAssertLessThan(r.lengthMeters, straight * 1.8)
    }

    func testPicking() {
        let b = Building(id: 1, outline: [Vec2(0, 0), Vec2(10, 0), Vec2(10, 10), Vec2(0, 10)], height: 20, name: "Hit Me")
        let data = MapData(origin: origin, radiusMeters: 100, buildings: [b], roads: [], areas: [], source: "test")
        let mesh = MeshBuilder.buildings(data.buildings)
        let down = SIMD3<Double>(0, -1, 0)
        if case .building(let hit, _, let h)? = Picker.pick(ray: Ray(origin: SIMD3(5, 100, -5), dir: down), data: data,
                                                            buildingMesh: mesh, center: .zero, maxRadius: 100) {
            XCTAssertEqual(hit.name, "Hit Me")
            XCTAssertEqual(h, 20, accuracy: 1e-6)
        } else { XCTFail("expected building hit") }
        if case .ground? = Picker.pick(ray: Ray(origin: SIMD3(50, 100, -50), dir: down), data: data,
                                       buildingMesh: mesh, center: .zero, maxRadius: 100) {} else { XCTFail("expected ground") }
        XCTAssertNil(Picker.pick(ray: Ray(origin: SIMD3(500, 100, -500), dir: down), data: data,
                                 buildingMesh: mesh, center: .zero, maxRadius: 100))
    }

    func testSceneWaypoint() {
        let s = MapScene()
        s.setData(DemoCity.generate(origin: origin, radius: 500))
        s.updatePlayerLocation(origin, accuracy: 5)
        s.setWaypoint(Vec2(120, 200), label: "Target")
        XCTAssertNotNil(s.route)
        XCTAssertGreaterThan(s.pathMesh.vertexCount, 0)
        s.zoom(by: 2)
        XCTAssertEqual(s.viewRadius, 125, accuracy: 1e-9)
        XCTAssertGreaterThan(s.buildingMesh.vertexCount, 1000)
    }

    func testMeshesFinite() {
        let d = DemoCity.generate(origin: origin)
        for m in [MeshBuilder.buildings(d.buildings), MeshBuilder.roads(d.roads), MeshBuilder.areas(d.areas),
                  MeshBuilder.pin(), MeshBuilder.userMarker()] {
            XCTAssertEqual(m.vertexCount % 3, 0)
            XCTAssertTrue(m.data.allSatisfy { $0.isFinite })
        }
    }

    func testQuery() {
        let q = OverpassQuery.build(center: origin, radius: 700)
        XCTAssertTrue(q.contains("way[\"building\"](around:700,40.7580000,-73.9855000)"))
        XCTAssertTrue(q.contains("out body geom"))
    }
}
