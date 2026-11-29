import XCTest
@testable import GroundZeroCore

final class V2Tests: XCTestCase {
    let origin = LatLon(40.7580, -73.9855)

    let osrm = """
    {"code":"Ok","routes":[{"distance":420.5,"duration":302.0,
      "geometry":{"type":"LineString","coordinates":[[-73.9855,40.7580],[-73.9855,40.7590],[-73.9840,40.7590]]},
      "legs":[{"steps":[
        {"distance":111.0,"name":"7th Avenue","maneuver":{"type":"depart","location":[-73.9855,40.7580],"bearing_after":0}},
        {"distance":126.0,"name":"West 47th Street","maneuver":{"type":"turn","modifier":"right","location":[-73.9855,40.7590]}},
        {"distance":0,"name":"","maneuver":{"type":"arrive","location":[-73.9840,40.7590]}}
      ]}]}]}
    """

    func testNominatim() {
        let json = """
        [{"lat":"40.7484","lon":"-73.9857","name":"Empire State Building","display_name":"Empire State Building, 350, 5th Avenue","type":"attraction"},
         {"lat":"40.7527","lon":"-73.9772","name":"","display_name":"Grand Central Terminal, 89 East 42nd Street","type":"station"}]
        """
        let places = Geocoder.parse(Data(json.utf8))
        XCTAssertEqual(places.map(\.name), ["Empire State Building", "Grand Central Terminal"])
        XCTAssertEqual(Geocoder.rankByDistance(places, from: LatLon(40.7530, -73.9770)).first?.name, "Grand Central Terminal")
        XCTAssertTrue(Geocoder.searchURL("coffee shop", near: origin).absoluteString.contains("viewbox="))
    }

    func testOsrmAndNavigator() throws {
        let r = try XCTUnwrap(OsrmDirections.parse(Data(osrm.utf8), destinationName: "Times Square Diner"))
        XCTAssertEqual(r.steps.map(\.instruction), ["Head north on 7th Avenue", "Turn right onto West 47th Street", "Arrive at Times Square Diner"])
        let nav = Navigator(route: r)
        guard case .announce(let first, _)? = nav.start().first else { return XCTFail() }
        XCTAssertTrue(first.hasPrefix("Route to Times Square Diner"))
        let proj = LocalProjection(origin: r.points[0])
        let turn = proj.toLocal(r.steps[1].location)
        let end = proj.toLocal(r.steps[2].location)
        var texts: [String] = []
        var arrived = false
        let path = (0...20).map { Vec2(0, turn.y * Double($0) / 20) } + (0...20).map { Vec2(end.x * Double($0) / 20, turn.y) }
        for p in path {
            for e in nav.update(proj.toLatLon(p)) {
                switch e {
                case .announce(let t, _): texts.append(t)
                case .arrived: arrived = true
                case .offRoute: XCTFail("off route")
                }
            }
        }
        XCTAssertTrue(texts.contains { $0.contains("turn right onto West 47th Street") }, "\(texts)")
        XCTAssertTrue(texts.contains { $0.hasSuffix("now.") })
        XCTAssertTrue(arrived)
        XCTAssertNil(OsrmDirections.parse(Data(#"{"code":"NoRoute"}"#.utf8), destinationName: "x"))
    }

    func testOffRoute() throws {
        let nav = Navigator(route: try XCTUnwrap(OsrmDirections.parse(Data(osrm.utf8), destinationName: "X")))
        let far = LocalProjection(origin: origin).toLatLon(Vec2(-300, 0))
        let events = (1...3).flatMap { _ in nav.update(far) }
        XCTAssertTrue(events.contains(.offRoute))
    }

    func testOfflineTurns() {
        let d = DemoCity.generate(origin: origin, radius: 400)
        let r = RoadGraph(roads: d.roads).route(from: Vec2(-150, -150), to: Vec2(170, 120))
        let nav = TurnGenerator.fromLocal(r, projection: d.projection, roads: d.roads, destinationName: "Target")
        XCTAssertEqual(nav.steps.first?.type, "depart")
        XCTAssertEqual(nav.steps.last?.type, "arrive")
        XCTAssertGreaterThanOrEqual(nav.steps.count, 3)
    }

    func testSun() {
        var c = DateComponents(); c.year = 2026; c.month = 6; c.day = 21; c.hour = 16; c.minute = 50
        var cal = Calendar(identifier: .gregorian); cal.timeZone = TimeZone(identifier: "UTC")!
        let p = Sun.position(at: origin, date: cal.date(from: c)!)
        XCTAssertTrue((70...74).contains(p.elevationDeg), "\(p.elevationDeg)")
        XCTAssertTrue((160...200).contains(p.azimuthDeg), "\(p.azimuthDeg)")
        c.hour = 4
        XCTAssertLessThan(Sun.position(at: origin, date: cal.date(from: c)!).elevationDeg, 0)
    }

    func testTrees() {
        let m = MeshBuilder.trees(DemoCity.generate(origin: origin).areas)
        XCTAssertGreaterThan(m.vertexCount, 0)
        XCTAssertEqual(m.vertexCount % 3, 0)
        for v in 0..<m.vertexCount { XCTAssertEqual(m.attr0(v), -1) }
    }

    func testModelCatalog() {
        let openai = """
        {"data":[{"id":"gpt-4o","created":1715367049},{"id":"gpt-5-mini","created":1754425928},{"id":"gpt-5","created":1754425777},
        {"id":"gpt-4o-realtime-preview","created":1760000000},{"id":"text-embedding-3-large","created":1705953180}]}
        """
        let om = ModelCatalog.parseOpenAI(Data(openai.utf8))
        XCTAssertFalse(om.contains { $0.id.contains("realtime") || $0.id.contains("embedding") })
        XCTAssertEqual(ModelCatalog.pickDefault(.openai, om), "gpt-5")
        let ollama = #"{"models":[{"name":"gpt-oss:120b","modified_at":"2025-08-05T10:00:00Z"},{"name":"qwen3-vl:235b","modified_at":"2025-10-20T10:00:00.123456789Z"}]}"#
        let ol = ModelCatalog.parseOllama(Data(ollama.utf8))
        XCTAssertEqual(ModelCatalog.pickDefault(.ollama, ol), "qwen3-vl:235b")
        XCTAssertEqual(ModelCatalog.visionModel(.ollama, selected: "gpt-oss:120b", models: ol), "qwen3-vl:235b")
        let anth = #"{"data":[{"id":"claude-haiku-5-5","display_name":"Haiku","created_at":"2026-10-15T00:00:00Z"},{"id":"claude-opus-5-5","display_name":"Opus","created_at":"2026-10-01T00:00:00Z"}]}"#
        let am = ModelCatalog.parseAnthropic(Data(anth.utf8))
        XCTAssertEqual(am.first?.id, "claude-haiku-5-5")
        XCTAssertEqual(ModelCatalog.pickDefault(.anthropic, am), "claude-opus-5-5")
        XCTAssertEqual(ModelCatalog.pickDefault(.anthropic, []), "claude-opus-5-5")
    }

    func testAssistantProtocol() {
        let r = AssistantProtocol.parseReply(#"Sure. {"say":"Plotting a route.","action":{"type":"navigate","query":"Grand Central"}}"#)
        XCTAssertEqual(r.say, "Plotting a route.")
        XCTAssertEqual(r.action, .navigate("Grand Central"))
        XCTAssertEqual(AssistantProtocol.parseReply(#"{"say":"ok","action":{"type":"zoom","direction":"out"}}"#).action, .zoom(zoomIn: false))
        XCTAssertEqual(AssistantProtocol.parseReply("**Hello** there").say, "Hello there")
        XCTAssertTrue(AssistantProtocol.systemPrompt.contains("You are ECHO"))
        let h = AssistantProtocol.trimHistory([ChatMessage(role: "assistant", text: "hi"), ChatMessage(role: "user", text: "a", imageJpegBase64: "AA"),
                                              ChatMessage(role: "assistant", text: "b"), ChatMessage(role: "user", text: "c", imageJpegBase64: "BB")])
        XCTAssertEqual(h.first?.role, "user")
        XCTAssertNil(h.first?.imageJpegBase64)
        XCTAssertEqual(h.last?.imageJpegBase64, "BB")
    }

    func testAnthropicRequestAndResponse() throws {
        let b = AnthropicBackend(apiKey: "k")
        let body = b.requestBody(model: "claude-opus-5-5", system: "S", messages: [ChatMessage(role: "user", text: "hi", imageJpegBase64: "QUJD")])
        XCTAssertEqual(body["fallbacks"] as? String, "default")
        XCTAssertEqual((body["output_config"] as? [String: String])?["effort"], "low")
        let msgs = try XCTUnwrap(body["messages"] as? [[String: Any]])
        let content = try XCTUnwrap(msgs[0]["content"] as? [[String: Any]])
        XCTAssertEqual(content[0]["type"] as? String, "image")
        XCTAssertNil(b.requestBody(model: "claude-haiku-5-5", system: "S", messages: [])["fallbacks"])
        XCTAssertTrue(JSONSerialization.isValidJSONObject(body))
        let resp = #"{"content":[{"type":"thinking","thinking":""},{"type":"text","text":"{\"say\":\"Hi\"}"}],"stop_reason":"end_turn"}"#
        XCTAssertEqual(AnthropicBackend.parseResponse(Data(resp.utf8)), #"{"say":"Hi"}"#)
        XCTAssertTrue(AnthropicBackend.parseResponse(Data(#"{"content":[],"stop_reason":"refusal"}"#.utf8)).contains("can't help"))
    }

    func testSceneNavRoute() throws {
        let s = MapScene()
        s.setData(DemoCity.generate(origin: origin, radius: 500))
        s.updatePlayerLocation(origin, accuracy: 5)
        let r = try XCTUnwrap(OsrmDirections.parse(Data(osrm.utf8), destinationName: "Diner"))
        s.setNavRoute(r)
        XCTAssertEqual(s.waypointLabel, "Diner")
        XCTAssertEqual(s.route?.points.count, 3)
        XCTAssertGreaterThan(s.treeMesh.vertexCount, 0)
        s.setWaypoint(Vec2(50, 50), label: "X")
        XCTAssertNil(s.navRoute)
    }
}
