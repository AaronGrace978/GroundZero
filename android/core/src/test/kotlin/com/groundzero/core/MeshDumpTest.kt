package com.groundzero.core

import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test

/**
 * Writes demo-city meshes as little-endian float32 files when GZ_DUMP_DIR is set.
 * Used by tools/preview to render the real shaders in WebGL for visual checks.
 */
class MeshDumpTest {
    @Test fun dumpMeshes() {
        val dir = System.getenv("GZ_DUMP_DIR") ?: return
        val out = File(dir).apply { mkdirs() }
        val scene = MapScene()
        scene.setData(DemoCity.generate(LatLon(40.758, -73.9855)))
        scene.updatePlayerLocation(LatLon(40.758, -73.9855), 5.0)
        scene.viewRadius = 260.0
        val target = scene.data!!.buildings.first { it.name == "Meridian Tower" }
        scene.select(PickResult.BuildingHit(target, target.centroid, target.height))
        val meshes = mapOf(
            "buildings" to scene.buildingMesh, "roads" to scene.roadMesh, "areas" to scene.areaMesh,
            "path" to scene.pathMesh, "pin" to MeshBuilder.pin(), "marker" to MeshBuilder.userMarker(),
            "trees" to scene.treeMesh,
        )
        for ((name, m) in meshes) {
            val bb = ByteBuffer.allocate(m.data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.asFloatBuffer().put(m.data)
            File(out, "$name.bin").writeBytes(bb.array())
        }
        val sel = scene.data!!.buildings.indexOf(target) + 1
        File(out, "meta.json").writeText(
            """{"scale":${scene.scale},"selected":$sel,"routeLength":${scene.route!!.lengthMeters},""" +
                """"waypoint":[${scene.waypoint!!.x},${scene.waypoint!!.y}],"floorRadius":${scene.floorRadius}}"""
        )
        DataOutputStream(File(out, "ok").outputStream()).use { it.writeInt(1) }
    }
}
