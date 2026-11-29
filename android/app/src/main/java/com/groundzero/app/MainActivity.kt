package com.groundzero.app

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.UnavailableException
import com.groundzero.app.render.HoloRenderer
import com.groundzero.app.render.HoloTheme
import com.groundzero.app.render.HudState
import com.groundzero.app.render.RendererListener
import com.groundzero.app.sensors.CompassTracker
import com.groundzero.app.sensors.LocationTracker
import com.groundzero.app.ui.HudView
import com.groundzero.core.Angles
import com.groundzero.core.DemoCity
import com.groundzero.core.LatLon
import com.groundzero.core.LocalProjection
import com.groundzero.core.MapData
import com.groundzero.core.MapRepository
import com.groundzero.core.MapScene
import com.groundzero.core.PickResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.atan2

class MainActivity : AppCompatActivity(), RendererListener {

    private val scene = MapScene()
    private lateinit var surface: GLSurfaceView
    private lateinit var renderer: HoloRenderer
    private lateinit var hud: HudView
    private lateinit var status: TextView
    private lateinit var coords: TextView
    private lateinit var hint: TextView
    private lateinit var targetCard: View
    private lateinit var targetTitle: TextView
    private lateinit var targetDetail: TextView
    private lateinit var btnMode: TextView

    private lateinit var compass: CompassTracker
    private lateinit var location: LocationTracker
    private lateinit var repo: MapRepository

    private var session: Session? = null
    private var arAvailable = false
    private var installRequested = false
    private var wantAr = true
    private var demoMode = false
    private var loading = false
    private var lastHud: HudState? = null
    private val main = Handler(Looper.getMainLooper())

    private val prefs by lazy { getSharedPreferences("groundzero", MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        onPermissionsChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        surface = findViewById(R.id.surface)
        hud = findViewById(R.id.hud)
        status = findViewById(R.id.status)
        coords = findViewById(R.id.coords)
        hint = findViewById(R.id.hint)
        targetCard = findViewById(R.id.targetCard)
        targetTitle = findViewById(R.id.targetTitle)
        targetDetail = findViewById(R.id.targetDetail)
        btnMode = findViewById(R.id.btnMode)

        compass = CompassTracker(this)
        location = LocationTracker(this, ::onLocation)
        repo = MapRepository(File(cacheDir, "osm"), userAgent = "GroundZero-AR/${BuildConfig.VERSION_NAME} (Android)")

        scene.floorRadius = prefs.getFloat("floorRadius", 1.5f).toDouble()
        scene.viewRadius = prefs.getFloat("viewRadius", 250f).toDouble()
        wantAr = prefs.getBoolean("wantAr", true)

        renderer = HoloRenderer(scene, { compass.current() }, this)
        renderer.theme = runCatching { HoloTheme.valueOf(prefs.getString("theme", "SHD")!!) }.getOrDefault(HoloTheme.SHD)
        applyThemeToUi()

        surface.preserveEGLContextOnPause = true
        surface.setEGLContextClientVersion(3)
        surface.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        surface.setRenderer(renderer)
        surface.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        setupGestures()
        setupButtons()

        requestPermissionsIfNeeded()
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onResume() {
        super.onResume()
        compass.start()
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) || hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            location.start()
        }
        startArIfPossible()
        surface.onResume()
        @Suppress("DEPRECATION")
        renderer.displayRotation = windowManager.defaultDisplay.rotation
        // Fall back to the demo city if no GPS fix arrives in time.
        main.postDelayed({ if (scene.data == null && !loading) startDemo("NO GPS FIX — DEMO GRID") }, 15_000)
    }

    override fun onPause() {
        super.onPause()
        prefs.edit()
            .putFloat("viewRadius", scene.viewRadius.toFloat())
            .putFloat("floorRadius", scene.floorRadius.toFloat())
            .putString("theme", renderer.theme.name)
            .putBoolean("wantAr", wantAr)
            .apply()
        main.removeCallbacksAndMessages(null)
        surface.onPause()
        session?.pause()
        compass.stop()
        location.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        session?.close()
        session = null
    }

    // ---------------------------------------------------------------- permissions

    private fun hasPermission(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissionsIfNeeded() {
        val needed = listOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .filterNot(::hasPermission)
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }

    private fun onPermissionsChanged() {
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) || hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            location.start()
        } else {
            startDemo("LOCATION DENIED — DEMO GRID")
        }
        startArIfPossible()
    }

    // ---------------------------------------------------------------- AR

    private fun startArIfPossible() {
        if (!wantAr || !hasPermission(Manifest.permission.CAMERA)) {
            setArMode(false)
            return
        }
        if (session == null) {
            try {
                when (ArCoreApk.getInstance().requestInstall(this, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> { installRequested = true; return }
                    ArCoreApk.InstallStatus.INSTALLED -> {}
                }
                val s = Session(this)
                val cfg = Config(s).apply {
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    focusMode = Config.FocusMode.AUTO
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                    if (BuildConfig.GEOSPATIAL_ENABLED && s.isGeospatialModeSupported(Config.GeospatialMode.ENABLED)) {
                        geospatialMode = Config.GeospatialMode.ENABLED
                    }
                }
                s.configure(cfg)
                session = s
                arAvailable = true
            } catch (e: UnavailableException) {
                arAvailable = false
                toast("AR UNAVAILABLE: ${e.javaClass.simpleName.removePrefix("Unavailable").removeSuffix("Exception")} — 3D PREVIEW")
                setArMode(false)
                return
            } catch (t: Throwable) {
                arAvailable = false
                toast("AR FAILED — 3D PREVIEW")
                setArMode(false)
                return
            }
        }
        try {
            session?.resume()
            setArMode(true)
        } catch (t: Throwable) {
            toast("CAMERA UNAVAILABLE — 3D PREVIEW")
            session = null
            setArMode(false)
        }
    }

    private fun setArMode(ar: Boolean) {
        renderer.session = if (ar) session else null
        renderer.arMode = ar
        btnMode.text = if (ar) "3D" else "AR"
    }

    // ---------------------------------------------------------------- location & data

    private fun onLocation(l: Location) {
        compass.updateDeclination(l)
        if (demoMode) return
        val ll = LatLon(l.latitude, l.longitude)
        feedPlayer(ll, if (l.hasAccuracy()) l.accuracy.toDouble() else 30.0)
    }

    override fun onGeospatialFix(loc: LatLon, accuracy: Double) {
        val gps = location.last
        if (demoMode) return
        if (gps == null || !gps.hasAccuracy() || accuracy < gps.accuracy) feedPlayer(loc, accuracy)
    }

    private fun feedPlayer(ll: LatLon, accuracy: Double) {
        coords.text = String.format(Locale.US, "%.5f\n%.5f\n±%.0fm", ll.lat, ll.lon, accuracy)
        val d = scene.data
        if (d == null) {
            loadData(ll)
            return
        }
        synchronized(scene) { scene.updatePlayerLocation(ll, accuracy) }
        val drift = LocalProjection.distance(d.origin, ll)
        if (drift > d.radiusMeters * 0.45 || scene.needsMoreData()) loadData(ll)
    }

    private fun loadData(center: LatLon) {
        if (loading) return
        loading = true
        val radius = scene.fetchRadiusFor()
        status.text = "ACQUIRING MAP DATA · ${radius}M"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val data = repo.load(center, radius)
                    scene.setData(data) // builds meshes off the UI thread
                    data
                }
            }
            loading = false
            result.onSuccess { data ->
                synchronized(scene) { scene.updatePlayerLocation(center, location.last?.accuracy?.toDouble() ?: 10.0) }
                status.text = statusLine(data)
                if (data.buildings.isEmpty() && data.roads.isEmpty()) toast("NO MAPPED STRUCTURES NEARBY")
            }.onFailure {
                if (scene.data == null) {
                    startDemo("NETWORK OFFLINE — DEMO GRID", center)
                } else {
                    status.text = "UPLINK FAILED · USING CACHED MAP"
                }
            }
        }
    }

    private fun startDemo(reason: String, at: LatLon? = null) {
        if (scene.data != null && demoMode) return
        if (scene.data != null && !demoMode && at == null) return
        demoMode = true
        val origin = at ?: LatLon(40.7580, -73.9855)
        lifecycleScope.launch {
            val data = withContext(Dispatchers.Default) { DemoCity.generate(origin).also { scene.setData(it) } }
            synchronized(scene) { scene.updatePlayerLocation(origin, 5.0) }
            status.text = statusLine(data)
            toast(reason)
        }
    }

    private fun statusLine(d: MapData): String {
        val src = if (d.source.startsWith("Demo")) "SIM" else "OSM"
        return "${d.buildings.size} STRUCT · ${d.roads.size} ROUTES · $src"
    }

    // ---------------------------------------------------------------- renderer callbacks

    override fun onHud(state: HudState) {
        lastHud = state
        hud.headingDeg = state.headingDeg
        hud.zoom01 = scene.zoomLevel01()
        hud.scaleLabel = scene.scaleLabel()
        hud.showCrosshair = state.arMode && !state.anchored
        hint.visibility = View.VISIBLE
        hint.text = when {
            scene.data == null -> "ACQUIRING POSITION"
            state.arMode && !state.tracking -> state.trackingHint ?: "INITIALIZING"
            state.arMode && !state.anchored && !state.reticleVisible -> "SCAN THE GROUND"
            state.arMode && !state.anchored -> "TAP TO DEPLOY MAP"
            else -> { hint.visibility = View.GONE; "" }
        }
        val calib = if (compass.needsCalibration && state.geospatial == null) " · CALIBRATE COMPASS" else ""
        scene.data?.let { status.text = statusLine(it) + (state.geospatial?.let { g -> " · $g" } ?: "") + calib }
        updateTargetCard()
    }

    override fun onPick(result: PickResult?) {
        if (result == null) return
        updateTargetCard()
    }

    override fun onRenderError(message: String) {
        toast("RENDER ERROR: $message")
    }

    private fun updateTargetCard() {
        val (route, label, wp, player, sel) = synchronized(scene) {
            Quint(scene.route, scene.waypointLabel, scene.waypoint, scene.player, scene.selectedBuilding)
        }
        if (wp == null || route == null) {
            targetCard.visibility = View.GONE
            hud.targetBearing = Double.NaN
            return
        }
        targetCard.visibility = View.VISIBLE
        targetTitle.text = (label ?: "WAYPOINT").uppercase(Locale.US)
        val bearing = (Math.toDegrees(atan2(wp.x - player.x, wp.y - player.y)) + 360) % 360
        hud.targetBearing = bearing
        val straight = player.distanceTo(wp)
        val parts = ArrayList<String>()
        parts += "DIST ${fmtDist(straight)} · ${Angles.degToCompass(bearing)} %03.0f°".format(bearing)
        parts += "ROUTE ${fmtDist(route.lengthMeters)} · ETA ${"%.0f".format(route.walkMinutes.coerceAtLeast(1.0))} MIN" +
            if (route.onStreets) "" else " (DIRECT)"
        if (sel != null) {
            val lv = sel.levels?.let { "$it FLOORS · " } ?: ""
            parts += "$lv${"%.0f".format(sel.height)}M · ${sel.kind.uppercase(Locale.US)}"
        }
        targetDetail.text = parts.joinToString("\n")
    }

    private data class Quint<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

    private fun fmtDist(m: Double) = if (m >= 1000) "%.2fKM".format(m / 1000) else "%.0fM".format(m)

    // ---------------------------------------------------------------- input

    private fun setupGestures() {
        var lastAngle = Float.NaN
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                synchronized(scene) {
                    scene.zoomBy(d.scaleFactor.toDouble())
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                if (scene.needsMoreData()) {
                    val l = location.last
                    if (!demoMode && l != null) loadData(LatLon(l.latitude, l.longitude))
                }
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                renderer.queueTap(e.x, e.y)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (e2.pointerCount > 1 || renderer.arMode && renderer.session != null) return false
                renderer.orbitYaw += dx * 0.006
                renderer.orbitPitch = (renderer.orbitPitch - dy * 0.004).coerceIn(Math.toRadians(12.0), Math.toRadians(88.0))
                return true
            }
        })
        surface.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            // Two-finger twist rotates the map (manual heading trim).
            if (ev.pointerCount == 2) {
                val a = atan2((ev.getY(1) - ev.getY(0)).toDouble(), (ev.getX(1) - ev.getX(0)).toDouble()).toFloat()
                if (ev.actionMasked == MotionEvent.ACTION_MOVE && !lastAngle.isNaN()) {
                    var d = a - lastAngle
                    if (d > Math.PI) d -= (2 * Math.PI).toFloat()
                    if (d < -Math.PI) d += (2 * Math.PI).toFloat()
                    renderer.manualTwist -= d // clockwise twist on screen = clockwise map rotation
                }
                lastAngle = a
            } else {
                lastAngle = Float.NaN
            }
            if (!scale.isInProgress && ev.pointerCount == 1) taps.onTouchEvent(ev)
            true
        }
    }

    private fun setupButtons() {
        findViewById<View>(R.id.btnRecenter).setOnClickListener {
            synchronized(scene) { scene.recenter() }
            renderer.manualTwist = 0.0
        }
        findViewById<View>(R.id.btnClear).setOnClickListener {
            synchronized(scene) { scene.clearWaypoint() }
            updateTargetCard()
        }
        findViewById<View>(R.id.btnSize).setOnClickListener {
            val sizes = doubleArrayOf(0.5, 0.75, 1.0, 1.5)
            val next = sizes.firstOrNull { it > scene.floorRadius + 1e-3 } ?: sizes.first()
            synchronized(scene) { scene.floorRadius = next; scene.rebuildPathMesh() }
            toast("PROJECTION RADIUS ${"%.2f".format(next)}M")
        }
        findViewById<View>(R.id.btnTheme).setOnClickListener {
            renderer.theme = renderer.theme.next()
            applyThemeToUi()
            toast(renderer.theme.label)
        }
        btnMode.setOnClickListener {
            wantAr = !(renderer.arMode && renderer.session != null)
            if (wantAr) {
                if (!hasPermission(Manifest.permission.CAMERA)) requestPermissionsIfNeeded()
                startArIfPossible()
            } else {
                setArMode(false)
            }
        }
        findViewById<View>(R.id.btnAnchor).setOnClickListener {
            renderer.requestReanchor()
            renderer.manualTwist = 0.0
        }
    }

    private fun applyThemeToUi() {
        val t = renderer.theme
        hud.primary = t.uiPrimary
        hud.accent = t.uiAccent
        val root = findViewById<View>(android.R.id.content)
        tint(root, t.uiPrimary)
        targetTitle.setTextColor(t.uiAccent)
    }

    private fun tint(v: View, color: Int) {
        if (v is TextView) {
            v.setTextColor(color)
            v.setShadowLayer(6f, 0f, 0f, color and 0x00FFFFFF or 0xCC000000.toInt())
        }
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) tint(v.getChildAt(i), color)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
