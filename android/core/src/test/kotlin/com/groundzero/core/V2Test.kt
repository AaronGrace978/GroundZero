package com.groundzero.core

import com.groundzero.core.ai.AiProvider
import com.groundzero.core.ai.AssistantAction
import com.groundzero.core.ai.AssistantProtocol
import com.groundzero.core.ai.ChatMessage
import com.groundzero.core.ai.ModelCatalog
import com.groundzero.core.ai.ModelInfo
import java.time.ZonedDateTime
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V2Test {
    private val origin = LatLon(40.7580, -73.9855)

    @Test fun parsesNominatim() {
        val json = """[
          {"lat":"40.7484","lon":"-73.9857","name":"Empire State Building","display_name":"Empire State Building, 350, 5th Avenue, New York","type":"attraction","category":"tourism"},
          {"lat":"40.7527","lon":"-73.9772","name":"","display_name":"Grand Central Terminal, 89 East 42nd Street","type":"station"}
        ]"""
        val places = Geocoder.parse(json)
        assertEquals(2, places.size)
        assertEquals("Empire State Building", places[0].name)
        assertEquals("Grand Central Terminal", places[1].name)
        val ranked = Geocoder.rankByDistance(places, LatLon(40.7530, -73.9770))
        assertEquals("Grand Central Terminal", ranked[0].name)
        assertTrue("viewbox=" in Geocoder.searchUrl("coffee shop", origin))
        assertTrue("q=coffee+shop" in Geocoder.searchUrl("coffee shop", origin))
    }

    private val osrm = """{"code":"Ok","routes":[{"distance":420.5,"duration":302.0,
      "geometry":{"type":"LineString","coordinates":[[-73.9855,40.7580],[-73.9855,40.7590],[-73.9840,40.7590]]},
      "legs":[{"steps":[
        {"distance":111.0,"name":"7th Avenue","maneuver":{"type":"depart","location":[-73.9855,40.7580],"bearing_after":0}},
        {"distance":126.0,"name":"West 47th Street","maneuver":{"type":"turn","modifier":"right","location":[-73.9855,40.7590]}},
        {"distance":0,"name":"","maneuver":{"type":"arrive","location":[-73.9840,40.7590]}}
      ]}]}]}"""

    @Test fun parsesOsrmAndBuildsInstructions() {
        val r = OsrmDirections.parse(osrm, "Times Square Diner")!!
        assertEquals(3, r.points.size)
        assertEquals(3, r.steps.size)
        assertEquals("Head north on 7th Avenue", r.steps[0].instruction)
        assertEquals("Turn right onto West 47th Street", r.steps[1].instruction)
        assertEquals("Arrive at Times Square Diner", r.steps[2].instruction)
        assertEquals("→", Instructions.arrow("right", "turn"))
        assertNull(OsrmDirections.parse("""{"code":"NoRoute"}""", "x"))
    }

    @Test fun navigatorAnnouncesAndArrives() {
        val r = OsrmDirections.parse(osrm, "Times Square Diner")!!
        val nav = Navigator(r)
        assertTrue((nav.start().first() as NavEvent.Announce).text.startsWith("Route to Times Square Diner"))
        val proj = LocalProjection(r.points[0])
        val turn = proj.toLocal(r.steps[1].location)
        // Walk north towards the turn.
        val texts = ArrayList<String>()
        var arrived = false
        val path = (0..20).map { Vec2(0.0, turn.y * it / 20.0) } +
            (0..20).map { Vec2(proj.toLocal(r.steps[2].location).x * it / 20.0, turn.y) }
        for (p in path) for (e in nav.update(proj.toLatLon(p))) when (e) {
            is NavEvent.Announce -> texts += e.text
            is NavEvent.Arrived -> arrived = true
            NavEvent.OffRoute -> error("should stay on route")
        }
        assertTrue(texts.any { it.contains("turn right onto West 47th Street") }, texts.toString())
        assertTrue(texts.any { it.endsWith("now.") }, texts.toString())
        assertTrue(arrived, texts.toString())
    }

    @Test fun navigatorDetectsOffRoute() {
        val nav = Navigator(OsrmDirections.parse(osrm, "X")!!)
        val far = LocalProjection(origin).toLatLon(Vec2(-300.0, 0.0))
        val events = (1..3).flatMap { nav.update(far) }
        assertTrue(events.contains(NavEvent.OffRoute))
    }

    @Test fun offlineTurnsFromLocalRoute() {
        val d = DemoCity.generate(origin, 400.0)
        val r = RoadGraph(d.roads).route(Vec2(-150.0, -150.0), Vec2(170.0, 120.0))
        val nav = TurnGenerator.fromLocal(r, d.projection, d.roads, "Target")
        assertEquals("depart", nav.steps.first().type)
        assertEquals("arrive", nav.steps.last().type)
        assertTrue(nav.steps.size >= 3)
        assertTrue(nav.steps.drop(1).dropLast(1).all { it.instruction.startsWith("Turn") || it.instruction.startsWith("Make") })
    }

    @Test fun sunPositionIsPlausible() {
        // New York, summer solstice local noon (~16:50 UTC): high in the south.
        val noon = ZonedDateTime.of(2026, 6, 21, 16, 50, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val p = Sun.position(origin, noon)
        assertTrue(p.elevationDeg in 70.0..74.0, "elevation ${p.elevationDeg}")
        assertTrue(p.azimuthDeg in 160.0..200.0, "azimuth ${p.azimuthDeg}")
        // Local midnight: below the horizon.
        val midnight = ZonedDateTime.of(2026, 6, 21, 4, 50, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertTrue(Sun.position(origin, midnight).elevationDeg < 0)
        assertEquals(0.0, Sun.position(origin, midnight).daylight, 0.0)
    }

    @Test fun treesOnlyInParks() {
        val d = DemoCity.generate(origin)
        val m = MeshBuilder.trees(d.areas)
        assertTrue(m.vertexCount > 0 && m.vertexCount % 3 == 0)
        for (v in 0 until m.vertexCount) assertEquals(-1f, m.attr0(v))
    }

    @Test fun modelCatalogPicksNewest() {
        val openai = """{"data":[
          {"id":"gpt-4o","created":1715367049},{"id":"gpt-5-mini","created":1754425928},
          {"id":"gpt-5","created":1754425777},{"id":"gpt-4o-realtime-preview","created":1760000000},
          {"id":"text-embedding-3-large","created":1705953180},{"id":"o3","created":1744225308}]}"""
        val models = ModelCatalog.parseOpenAi(openai)
        assertTrue(models.none { "realtime" in it.id || "embedding" in it.id })
        assertEquals("gpt-5", ModelCatalog.pickDefault(AiProvider.OPENAI, models))

        val ollama = """{"models":[{"name":"gpt-oss:120b","modified_at":"2025-08-05T10:00:00Z"},
          {"name":"qwen3-vl:235b","modified_at":"2025-10-20T10:00:00.123456789Z"}]}"""
        val om = ModelCatalog.parseOllama(ollama)
        assertEquals("qwen3-vl:235b", ModelCatalog.pickDefault(AiProvider.OLLAMA, om))
        assertEquals("qwen3-vl:235b", ModelCatalog.visionModel(AiProvider.OLLAMA, "gpt-oss:120b", om))

        val anth = listOf(ModelInfo("claude-haiku-5-5", "Haiku", 300), ModelInfo("claude-opus-5-5", "Opus", 200),
            ModelInfo("claude-opus-4-8", "Opus 4.8", 100))
        assertEquals("claude-opus-5-5", ModelCatalog.pickDefault(AiProvider.ANTHROPIC, anth))
        assertEquals("claude-opus-5-5", ModelCatalog.pickDefault(AiProvider.ANTHROPIC, emptyList()))
    }

    @Test fun assistantReplyParsing() {
        val r = AssistantProtocol.parseReply("""Sure. {"say":"Plotting a route to the station.","action":{"type":"navigate","query":"Grand Central"}}""")
        assertEquals("Plotting a route to the station.", r.say)
        assertEquals(AssistantAction.Navigate("Grand Central"), r.action)
        assertEquals(AssistantAction.Zoom(false), AssistantProtocol.parseReply("""{"say":"ok","action":{"type":"zoom","direction":"out"}}""").action)
        val plain = AssistantProtocol.parseReply("**Hello** there")
        assertEquals("Hello there", plain.say)
        assertNull(plain.action)
        val hist = AssistantProtocol.trimHistory(listOf(
            ChatMessage("assistant", "hi"), ChatMessage("user", "look", "AAAA"), ChatMessage("assistant", "a cat"),
            ChatMessage("user", "and now", "BBBB"),
        ))
        assertEquals("user", hist.first().role)
        assertNull(hist[0].imageJpegBase64)
        assertNotNull(hist.last().imageJpegBase64)
    }
}
