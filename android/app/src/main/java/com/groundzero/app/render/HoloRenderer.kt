package com.groundzero.app.render

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.ar.core.Anchor
import com.google.ar.core.Earth
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.SessionPausedException
import com.groundzero.core.Angles
import com.groundzero.core.LatLon
import com.groundzero.core.MapScene
import com.groundzero.core.MeshBuilder
import com.groundzero.core.Picker
import com.groundzero.core.PickResult
import com.groundzero.core.Ray
import com.groundzero.core.Vec2
import java.util.concurrent.ConcurrentLinkedQueue
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Compass sample: azimuths (radians clockwise from true north) of the camera axis and the device top. */
data class CompassReading(val forwardAz: Double, val topAz: Double, val reliable: Boolean)

/** Snapshot pushed to the UI thread a few times per second. */
data class HudState(
    val arMode: Boolean,
    val tracking: Boolean,
    val trackingHint: String?,
    val anchored: Boolean,
    val reticleVisible: Boolean,
    val headingDeg: Double,
    val geospatial: String?,
    val fps: Int,
)

interface RendererListener {
    fun onHud(state: HudState)
    fun onPick(result: PickResult?)
    fun onGeospatialFix(loc: LatLon, accuracy: Double)
    fun onRenderError(message: String)
}

class HoloRenderer(
    private val scene: MapScene,
    private val compass: () -> CompassReading?,
    private val listener: RendererListener,
) : GLSurfaceView.Renderer {

    @Volatile var session: Session? = null
    @Volatile var arMode = true
    @Volatile var theme = HoloTheme.EMBER
    /** CITY = opaque sun-lit diorama; false = classic hologram. */
    @Volatile var cityMode = false
    /** Sun direction in the map frame (X east, Y up, Z south) and daylight 0..1, set from [Sun]. */
    @Volatile var sunDirMap = floatArrayOf(0.3f, 0.8f, 0.5f)
    @Volatile var daylight = 1f
    private var currentYaw = 0.0
    private var cityProgram = 0
    private val trees = GpuMesh()
    @Volatile private var snapshotCallback: ((android.graphics.Bitmap) -> Unit)? = null

    /** Grabs the next rendered frame (camera + hologram) as a bitmap, delivered on the main thread. */
    fun requestSnapshot(cb: (android.graphics.Bitmap) -> Unit) { snapshotCallback = cb }
    @Volatile var displayRotation = 0

    private val main = Handler(Looper.getMainLooper())
    private val bg = BackgroundRenderer()
    private var holoProgram = 0
    private var pathProgram = 0
    private var discProgram = 0
    private val buildings = GpuMesh()
    private val roads = GpuMesh()
    private val areas = GpuMesh()
    private val path = GpuMesh()
    private val pin = GpuMesh()
    private val marker = GpuMesh()
    private var discVao = 0

    private var width = 1
    private var height = 1
    private var sessionGeometryDirty = true
    private var textureBoundTo: Session? = null

    // Matrices
    private val view = FloatArray(16)
    private val proj = FloatArray(16)
    private val viewProj = FloatArray(16)
    private val baseModel = FloatArray(16)   // anchor * yaw
    private val mapModel = FloatArray(16)    // baseModel * scale * centre
    private val tmp = FloatArray(16)
    private val tmp2 = FloatArray(16)
    private val normalMat = FloatArray(9)
    private val camPos = FloatArray(3)
    private val anchorPos = FloatArray(3)

    // AR state
    private var anchor: Anchor? = null
    private var reticlePose: Pose? = null
    private var anchoredAt = 0L
    private var autoYaw = Double.NaN // map yaw from compass alignment
    @Volatile var manualTwist = 0.0
    private var trackingHint: String? = null
    private var geoStatus: String? = null
    private var lastGeoFix = 0L

    // Preview orbit
    @Volatile var orbitYaw = Math.toRadians(-25.0)
    @Volatile var orbitPitch = Math.toRadians(52.0)
    @Volatile var orbitDistance = 3.6

    private val taps = ConcurrentLinkedQueue<FloatArray>()
    @Volatile private var resetAnchorRequested = false

    private var lastFrameNs = 0L
    private var lastHud = 0L
    private var frames = 0
    private var fps = 0
    private var fpsWindowStart = 0L
    private val startMs = SystemClock.elapsedRealtime()
    private var pathScaleAtBuild = 0.0

    fun queueTap(x: Float, y: Float) { taps.add(floatArrayOf(x, y)) }
    fun requestReanchor() { resetAnchorRequested = true }
    val isAnchored get() = anchor != null

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.02f, 0.03f, 0.05f, 1f)
        try {
            bg.create()
            holoProgram = Gl.program(Shaders.HOLO_VS, Shaders.HOLO_FS)
            pathProgram = Gl.program(Shaders.HOLO_VS, Shaders.PATH_FS)
            discProgram = Gl.program(Shaders.DISC_VS, Shaders.DISC_FS)
            cityProgram = Gl.program(Shaders.HOLO_VS, Shaders.CITY_FS)
        } catch (t: Throwable) {
            Log.e("GroundZero", "GL init failed", t)
            main.post { listener.onRenderError(t.message ?: "GL init failed") }
        }
        pin.sync(MeshBuilder.pin(), 1)
        marker.sync(MeshBuilder.userMarker(), 1)
        discVao = createDiscVao()
        textureBoundTo = null
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w; height = h
        GLES30.glViewport(0, 0, w, h)
        sessionGeometryDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (holoProgram == 0) return
        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0.016 else ((now - lastFrameNs) / 1e9).coerceIn(0.0, 0.25)
        lastFrameNs = now
        countFps()

        val s = session
        var playerHeading = Double.NaN
        val readyToDrawMap: Boolean
        if (arMode && s != null) {
            readyToDrawMap = arFrame(s)?.let { playerHeading = it; true } ?: false
        } else {
            previewFrame()
            readyToDrawMap = true
            compass()?.let { playerHeading = it.forwardAz }
        }
        synchronized(scene) {
            if (!playerHeading.isNaN()) scene.playerHeading = playerHeading
            scene.tick(dt)
            if (scene.route != null && pathScaleAtBuild > 0 &&
                (scene.scale / pathScaleAtBuild > 1.15 || pathScaleAtBuild / scene.scale > 1.15)
            ) scene.rebuildPathMesh()
        }
        if (readyToDrawMap) {
            processTaps()
            drawMap()
        } else {
            taps.clear()
        }
        snapshotCallback?.let { cb ->
            snapshotCallback = null
            val bmp = readFrame()
            main.post { cb(bmp) }
        }
        pushHud()
    }

    private fun readFrame(): android.graphics.Bitmap {
        val buf = java.nio.ByteBuffer.allocateDirect(width * height * 4).order(java.nio.ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        val bmp = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        val flip = android.graphics.Matrix().apply { preScale(1f, -1f) }
        return android.graphics.Bitmap.createBitmap(bmp, 0, 0, width, height, flip, false)
    }

    /** Returns player heading (map frame) when the map can be drawn, else null. */
    private fun arFrame(s: Session): Double? {
        if (textureBoundTo !== s) {
            s.setCameraTextureName(bg.cameraTextureId)
            textureBoundTo = s
            sessionGeometryDirty = true
        }
        if (sessionGeometryDirty) {
            s.setDisplayGeometry(displayRotation, width, height)
            sessionGeometryDirty = false
        }
        val frame: Frame = try {
            s.update()
        } catch (e: SessionPausedException) {
            return null
        } catch (t: Throwable) {
            Log.w("GroundZero", "session.update failed", t)
            return null
        }
        bg.drawCamera(frame)
        val camera = frame.camera
        if (resetAnchorRequested) {
            anchor?.detach(); anchor = null; autoYaw = Double.NaN; resetAnchorRequested = false
        }
        if (camera.trackingState != TrackingState.TRACKING) {
            trackingHint = when (camera.trackingFailureReason) {
                TrackingFailureReason.INSUFFICIENT_LIGHT -> "TOO DARK"
                TrackingFailureReason.EXCESSIVE_MOTION -> "MOVE SLOWER"
                TrackingFailureReason.INSUFFICIENT_FEATURES -> "AIM AT TEXTURED GROUND"
                TrackingFailureReason.CAMERA_UNAVAILABLE -> "CAMERA UNAVAILABLE"
                else -> "INITIALIZING TRACKING"
            }
            return null
        }
        trackingHint = null
        camera.getProjectionMatrix(proj, 0, 0.03f, 100f)
        camera.getViewMatrix(view, 0)
        Matrix.multiplyMM(viewProj, 0, proj, 0, view, 0)
        val camPose = camera.displayOrientedPose
        camPos[0] = camPose.tx(); camPos[1] = camPose.ty(); camPos[2] = camPose.tz()

        // Camera heading in the AR world frame (clockwise from -Z when seen from above).
        val z = camPose.zAxis
        val yAxis = camPose.yAxis
        val fwdX = -z[0]; val fwdZ = -z[2]
        val useForward = hypot(fwdX.toDouble(), fwdZ.toDouble()) > 0.4
        val hAr = if (useForward) atan2(fwdX.toDouble(), -fwdZ.toDouble())
        else atan2(yAxis[0].toDouble(), -yAxis[2].toDouble())

        // Placement.
        var a = anchor
        if (a != null && a.trackingState == TrackingState.STOPPED) { a.detach(); anchor = null; a = null }
        if (a == null) {
            reticlePose = null
            for (hit in frame.hitTest(width / 2f, height / 2f)) {
                val t = hit.trackable
                if (t is Plane && t.type == Plane.Type.HORIZONTAL_UPWARD_FACING && t.isPoseInPolygon(hit.hitPose)) {
                    reticlePose = hit.hitPose
                    val tap = taps.poll()
                    if (tap != null) {
                        taps.clear()
                        anchor = hit.createAnchor()
                        anchoredAt = SystemClock.elapsedRealtime()
                    }
                    break
                } else if (t is Point && t.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL) {
                    // Keep looking for a plane; points are too unstable for the map.
                    continue
                }
            }
            if (anchor == null) {
                taps.clear()
                drawReticle()
                return null
            }
        }
        val pose = anchor!!.pose
        anchorPos[0] = pose.tx(); anchorPos[1] = pose.ty(); anchorPos[2] = pose.tz()

        // Heading alignment: geospatial (VPS) if available, else magnetometer.
        var alpha: Double? = null
        var alphaWeight = 0.0
        geoStatus = null
        val earth = runCatching { s.earth }.getOrNull()
        if (earth != null && earth.earthState == Earth.EarthState.ENABLED && earth.trackingState == TrackingState.TRACKING) {
            val gp = earth.cameraGeospatialPose
            val yawAcc = gp.orientationYawAccuracy
            geoStatus = "VPS ±%.0f° ±%.0fm".format(yawAcc, gp.horizontalAccuracy)
            if (yawAcc < 15) {
                val q = gp.eastUpSouthQuaternion
                val v = if (useForward) rotate(q, 0f, 0f, -1f) else rotate(q, 0f, 1f, 0f)
                alpha = atan2(v[0].toDouble(), -v[2].toDouble())
                alphaWeight = if (yawAcc < 5) 0.15 else 0.05
            }
            val nowMs = SystemClock.elapsedRealtime()
            if (gp.horizontalAccuracy < 20 && nowMs - lastGeoFix > 1000) {
                lastGeoFix = nowMs
                val fix = LatLon(gp.latitude, gp.longitude)
                val acc = gp.horizontalAccuracy
                main.post { listener.onGeospatialFix(fix, acc) }
            }
        }
        if (alpha == null) {
            val c = compass()
            if (c != null) {
                alpha = if (useForward) c.forwardAz else c.topAz
                val sinceAnchor = SystemClock.elapsedRealtime() - anchoredAt
                alphaWeight = (if (sinceAnchor < 3000) 0.08 else 0.006) * (if (c.reliable) 1.0 else 0.3)
            }
        }
        if (alpha != null) {
            val measured = Angles.wrap(alpha - hAr)
            autoYaw = if (autoYaw.isNaN()) measured else Angles.lerpAngle(autoYaw, measured, alphaWeight)
        }
        if (autoYaw.isNaN()) autoYaw = 0.0
        val yaw = autoYaw + manualTwist
        Matrix.setIdentityM(baseModel, 0)
        Matrix.translateM(baseModel, 0, anchorPos[0], anchorPos[1], anchorPos[2])
        Matrix.rotateM(baseModel, 0, Math.toDegrees(yaw).toFloat(), 0f, 1f, 0f)
        setYawNormal(yaw)
        return Angles.wrap(hAr + yaw)
    }

    private fun previewFrame() {
        bg.drawVoid()
        val aspect = width.toFloat() / height
        Matrix.perspectiveM(proj, 0, 55f, aspect, 0.05f, 60f)
        val d = orbitDistance * scene.floorRadius / 1.5
        val ex = (sin(orbitYaw) * cos(orbitPitch) * d).toFloat()
        val ey = (sin(orbitPitch) * d).toFloat()
        val ez = (cos(orbitYaw) * cos(orbitPitch) * d).toFloat()
        Matrix.setLookAtM(view, 0, ex, ey, ez, 0f, -0.15f, 0f, 0f, 1f, 0f)
        Matrix.multiplyMM(viewProj, 0, proj, 0, view, 0)
        camPos[0] = ex; camPos[1] = ey; camPos[2] = ez
        anchorPos[0] = 0f; anchorPos[1] = 0f; anchorPos[2] = 0f
        val yaw = manualTwist
        Matrix.setIdentityM(baseModel, 0)
        Matrix.rotateM(baseModel, 0, Math.toDegrees(yaw).toFloat(), 0f, 1f, 0f)
        setYawNormal(yaw)
        trackingHint = null
    }

    private fun setYawNormal(yaw: Double) {
        currentYaw = yaw
        // Rotation about Y (column-major mat3) — matches Matrix.rotateM.
        val c = cos(yaw).toFloat(); val s = sin(yaw).toFloat()
        normalMat[0] = c; normalMat[1] = 0f; normalMat[2] = -s
        normalMat[3] = 0f; normalMat[4] = 1f; normalMat[5] = 0f
        normalMat[6] = s; normalMat[7] = 0f; normalMat[8] = c
    }

    private fun drawMap() {
        val sc: Double; val ex: Double; val cen: Vec2; val player: Vec2; val heading: Double
        val wp: Vec2?; val selectedId: Float; val totalRoute: Double
        synchronized(scene) {
            buildings.sync(scene.buildingMesh, scene.geometryVersion)
            roads.sync(scene.roadMesh, scene.geometryVersion)
            areas.sync(scene.areaMesh, scene.geometryVersion)
            path.sync(scene.pathMesh, scene.pathVersion)
            trees.sync(scene.treeMesh, scene.geometryVersion)
            sc = scene.scale; ex = scene.heightExaggeration
            cen = scene.center; player = scene.player; heading = scene.playerHeading
            wp = scene.waypoint
            totalRoute = scene.route?.lengthMeters ?: 0.0
            if (scene.route != null && scene.pathMesh.vertexCount > 0 && pathScaleAtBuild == 0.0) pathScaleAtBuild = sc
            if (scene.route == null) pathScaleAtBuild = 0.0
            val sel = scene.selectedBuilding
            selectedId = if (sel != null) (scene.data?.buildings?.indexOfFirst { it.id == sel.id } ?: -1).let { if (it >= 0) it + 1f else -1f } else -1f
        }
        // mapModel = base * S(sc, sc*ex, sc) * T(-cx, 0, +cy)
        System.arraycopy(baseModel, 0, mapModel, 0, 16)
        Matrix.scaleM(mapModel, 0, sc.toFloat(), (sc * ex).toFloat(), sc.toFloat())
        Matrix.translateM(mapModel, 0, -cen.x.toFloat(), 0f, cen.y.toFloat())

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        val time = (SystemClock.elapsedRealtime() - startMs) / 1000f
        val radius = scene.floorRadius.toFloat()

        // 1. Ground disc.
        val city = cityMode && cityProgram != 0
        GLES30.glUseProgram(discProgram)
        common(discProgram, time, radius, if (city) daylight else 0.85f)
        uMat4(discProgram, "u_model", baseModel)
        GLES30.glUniform1f(loc(discProgram, "u_discRadius"), radius)
        GLES30.glUniform1f(loc(discProgram, "u_scale"), sc.toFloat())
        GLES30.glUniform2f(loc(discProgram, "u_center"), cen.x.toFloat(), cen.y.toFloat())
        GLES30.glUniform1f(loc(discProgram, "u_grid"), gridSpacing(sc))
        GLES30.glUniform1i(loc(discProgram, "u_mode"), if (city) 2 else 0)
        if (city) GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        drawDisc()

        if (city) {
            // 2a. CITY diorama: flat layers in painter's order, then depth-tested solids.
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glUseProgram(cityProgram)
            common(cityProgram, time, radius, 1f)
            uMat4(cityProgram, "u_model", mapModel)
            GLES30.glUniformMatrix3fv(loc(cityProgram, "u_normalMat"), 1, false, normalMat, 0)
            GLES30.glUniform1f(loc(cityProgram, "u_selected"), selectedId)
            val sd = sunDirMap
            val c = cos(currentYaw).toFloat(); val sn = sin(currentYaw).toFloat()
            GLES30.glUniform3f(loc(cityProgram, "u_sunDir"), c * sd[0] + sn * sd[2], sd[1], -sn * sd[0] + c * sd[2])
            GLES30.glUniform1f(loc(cityProgram, "u_daylight"), daylight)
            GLES30.glUniform1i(loc(cityProgram, "u_layer"), 2)
            areas.draw()
            GLES30.glUniform1i(loc(cityProgram, "u_layer"), 1)
            roads.draw()
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthFunc(GLES30.GL_LEQUAL)
            GLES30.glDepthMask(true)
            GLES30.glUniform1i(loc(cityProgram, "u_layer"), 0)
            buildings.draw()
            GLES30.glUniform1i(loc(cityProgram, "u_layer"), 4)
            trees.draw()
            // Route/pins blend on top but stay hidden behind buildings.
            GLES30.glDepthMask(false)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        } else {
            // 2b. Hologram layers.
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
            GLES30.glUseProgram(holoProgram)
            common(holoProgram, time, radius, 1f)
            uMat4(holoProgram, "u_model", mapModel)
            GLES30.glUniformMatrix3fv(loc(holoProgram, "u_normalMat"), 1, false, normalMat, 0)
            GLES30.glUniform1f(loc(holoProgram, "u_clip"), 1f)
            GLES30.glUniform1f(loc(holoProgram, "u_selected"), selectedId)

            GLES30.glUniform1i(loc(holoProgram, "u_layer"), 2)
            GLES30.glUniform1f(loc(holoProgram, "u_fill"), 0.10f)
            areas.draw()
            GLES30.glUniform1i(loc(holoProgram, "u_layer"), 1)
            GLES30.glUniform1f(loc(holoProgram, "u_fill"), 0.10f)
            roads.draw()
            GLES30.glUniform1i(loc(holoProgram, "u_layer"), 0)
            GLES30.glUniform1f(loc(holoProgram, "u_fill"), 0.08f)
            buildings.draw()
        }

        // 3. Route.
        if (path.vertexCount > 0) {
            GLES30.glUseProgram(pathProgram)
            common(pathProgram, time, radius, 1f)
            uMat4(pathProgram, "u_model", mapModel)
            GLES30.glUniformMatrix3fv(loc(pathProgram, "u_normalMat"), 1, false, normalMat, 0)
            GLES30.glUniform1f(loc(pathProgram, "u_scale"), sc.toFloat())
            GLES30.glUniform1f(loc(pathProgram, "u_total"), totalRoute.toFloat())
            path.draw()
        }

        // 4. Pin + player marker (constant floor size, not clipped, always visible).
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(holoProgram)
        common(holoProgram, time, radius, 1f)
        GLES30.glUniformMatrix3fv(loc(holoProgram, "u_normalMat"), 1, false, normalMat, 0)
        GLES30.glUniform1i(loc(holoProgram, "u_layer"), 3)
        GLES30.glUniform1f(loc(holoProgram, "u_clip"), 0f)
        GLES30.glUniform1f(loc(holoProgram, "u_selected"), -1f)
        val sizeK = radius / 1.5f
        if (wp != null) {
            val off = floorOffset(wp, cen, sc, radius * 0.93f)
            val bob = 0.012f * sin(time * 2.2f) * sizeK
            System.arraycopy(baseModel, 0, tmp, 0, 16)
            Matrix.translateM(tmp, 0, off[0], bob, -off[1])
            Matrix.rotateM(tmp, 0, time * 50f, 0f, 1f, 0f)
            Matrix.scaleM(tmp, 0, 0.34f * sizeK, 0.34f * sizeK, 0.34f * sizeK)
            uMat4(holoProgram, "u_model", tmp)
            pin.draw()
        }
        run {
            val off = floorOffset(player, cen, sc, radius * 0.97f)
            System.arraycopy(baseModel, 0, tmp, 0, 16)
            Matrix.translateM(tmp, 0, off[0], 0.004f, -off[1])
            Matrix.rotateM(tmp, 0, -Math.toDegrees(heading).toFloat(), 0f, 1f, 0f)
            Matrix.scaleM(tmp, 0, 0.09f * sizeK, 0.09f * sizeK, 0.09f * sizeK)
            uMat4(holoProgram, "u_model", tmp)
            // Marker uses the primary colour so it reads as "you".
            GLES30.glUniform3fv(loc(holoProgram, "u_accent"), 1, floatArrayOf(1f, 0.95f, 0.9f), 0)
            marker.draw()
        }

        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(true)
        Gl.checkError("drawMap")
    }

    private fun drawReticle() {
        val pose = reticlePose ?: return
        val time = (SystemClock.elapsedRealtime() - startMs) / 1000f
        Matrix.setIdentityM(tmp, 0)
        Matrix.translateM(tmp, 0, pose.tx(), pose.ty(), pose.tz())
        anchorPos[0] = pose.tx(); anchorPos[1] = pose.ty(); anchorPos[2] = pose.tz()
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(discProgram)
        common(discProgram, time, 0.18f, 1f)
        uMat4(discProgram, "u_model", tmp)
        GLES30.glUniform1f(loc(discProgram, "u_discRadius"), 0.18f)
        GLES30.glUniform1i(loc(discProgram, "u_mode"), 1)
        drawDisc()
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun processTaps() {
        while (true) {
            val t = taps.poll() ?: break
            val ray = screenRay(t[0], t[1]) ?: continue
            val result = synchronized(scene) {
                val d = scene.data ?: return@synchronized null
                Picker.pick(ray, d, scene.buildingMesh, scene.center, scene.viewRadius)
            }
            if (result != null) synchronized(scene) { scene.select(result) }
            main.post { listener.onPick(result) }
        }
    }

    /** Unprojects a screen point into a ray in map-mesh coordinates. */
    private fun screenRay(x: Float, y: Float): Ray? {
        val nx = 2f * x / width - 1f
        val ny = 1f - 2f * y / height
        val inv = FloatArray(16)
        Matrix.multiplyMM(tmp2, 0, viewProj, 0, mapModel, 0)
        if (!Matrix.invertM(inv, 0, tmp2, 0)) return null
        val near = FloatArray(4); val far = FloatArray(4)
        Matrix.multiplyMV(near, 0, inv, 0, floatArrayOf(nx, ny, -1f, 1f), 0)
        Matrix.multiplyMV(far, 0, inv, 0, floatArrayOf(nx, ny, 1f, 1f), 0)
        if (near[3] == 0f || far[3] == 0f) return null
        val ox = near[0] / near[3]; val oy = near[1] / near[3]; val oz = near[2] / near[3]
        val fx = far[0] / far[3]; val fy = far[1] / far[3]; val fz = far[2] / far[3]
        return Ray(ox.toDouble(), oy.toDouble(), oz.toDouble(), (fx - ox).toDouble(), (fy - oy).toDouble(), (fz - oz).toDouble())
    }

    private fun floorOffset(p: Vec2, c: Vec2, sc: Double, maxR: Float): FloatArray {
        var ox = ((p.x - c.x) * sc).toFloat()
        var oy = ((p.y - c.y) * sc).toFloat()
        val l = sqrt(ox * ox + oy * oy)
        if (l > maxR) { ox *= maxR / l; oy *= maxR / l }
        return floatArrayOf(ox, oy)
    }

    private fun gridSpacing(sc: Double): Float {
        val options = floatArrayOf(5f, 10f, 20f, 25f, 50f, 100f, 200f, 250f, 500f, 1000f)
        return options.firstOrNull { it * sc >= 0.09 } ?: 1000f
    }

    private fun common(program: Int, time: Float, radius: Float, intensity: Float) {
        uMat4(program, "u_viewProj", viewProj)
        GLES30.glUniform3fv(loc(program, "u_camPos"), 1, camPos, 0)
        GLES30.glUniform3fv(loc(program, "u_anchor"), 1, anchorPos, 0)
        GLES30.glUniform1f(loc(program, "u_radius"), radius)
        GLES30.glUniform1f(loc(program, "u_time"), time)
        GLES30.glUniform3fv(loc(program, "u_color"), 1, theme.primary, 0)
        GLES30.glUniform3fv(loc(program, "u_accent"), 1, theme.accent, 0)
        GLES30.glUniform1f(loc(program, "u_intensity"), intensity)
    }

    private val locCache = HashMap<Long, Int>()
    private fun loc(program: Int, name: String): Int {
        val key = (program.toLong() shl 32) xor name.hashCode().toLong()
        return locCache.getOrPut(key) { GLES30.glGetUniformLocation(program, name) }
    }

    private fun uMat4(program: Int, name: String, m: FloatArray) =
        GLES30.glUniformMatrix4fv(loc(program, name), 1, false, m, 0)

    private fun createDiscVao(): Int {
        val ids = IntArray(2)
        GLES30.glGenVertexArrays(1, ids, 0)
        GLES30.glGenBuffers(1, ids, 1)
        GLES30.glBindVertexArray(ids[0])
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[1])
        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, Gl.floatBuffer(quad), GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        return ids[0]
    }

    private fun drawDisc() {
        GLES30.glBindVertexArray(discVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun countFps() {
        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStart == 0L) fpsWindowStart = now
        frames++
        if (now - fpsWindowStart >= 1000) {
            fps = frames; frames = 0; fpsWindowStart = now
        }
    }

    private fun pushHud() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHud < 120) return
        lastHud = now
        val st = HudState(
            arMode = arMode && session != null,
            tracking = trackingHint == null,
            trackingHint = trackingHint,
            anchored = anchor != null || !(arMode && session != null),
            reticleVisible = reticlePose != null,
            headingDeg = (Math.toDegrees(scene.playerHeading) + 360) % 360,
            geospatial = geoStatus,
            fps = fps,
        )
        main.post { listener.onHud(st) }
    }

    /** Rotates vector v by quaternion q = (x, y, z, w). */
    private fun rotate(q: FloatArray, vx: Float, vy: Float, vz: Float): FloatArray {
        val qx = q[0]; val qy = q[1]; val qz = q[2]; val qw = q[3]
        // t = 2 * cross(q.xyz, v)
        val tx = 2 * (qy * vz - qz * vy)
        val ty = 2 * (qz * vx - qx * vz)
        val tz = 2 * (qx * vy - qy * vx)
        return floatArrayOf(
            vx + qw * tx + (qy * tz - qz * ty),
            vy + qw * ty + (qz * tx - qx * tz),
            vz + qw * tz + (qx * ty - qy * tx),
        )
    }
}
