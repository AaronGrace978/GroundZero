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
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.speech.RecognizerIntent
import android.text.InputType
import android.util.Base64
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import com.groundzero.app.ai.AppSettings
import com.groundzero.app.ai.Echo
import com.groundzero.app.audio.SoundFx
import com.groundzero.app.audio.SoundFx.Sfx
import com.groundzero.app.audio.VoiceOut
import com.groundzero.app.nav.NavController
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
import com.groundzero.core.Http
import com.groundzero.core.Instructions
import com.groundzero.core.NavEvent
import com.groundzero.core.NavRoute
import com.groundzero.core.Navigator
import com.groundzero.core.PickResult
import com.groundzero.core.Sun
import com.groundzero.core.ai.AiProvider
import com.groundzero.core.ai.AssistantAction
import com.groundzero.core.ai.AssistantProtocol
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.atan2

class MainActivity : AppCompatActivity(), RendererListener, NavController.Listener {

    companion object {
        const val PRIVACY_URL = "https://github.com/AaronGrace978/GroundZero/blob/main/PRIVACY.md"
    }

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

    // v0.2: sound, voice, ECHO assistant, navigation
    private lateinit var settings: AppSettings
    private lateinit var sfx: SoundFx
    private lateinit var voice: VoiceOut
    private lateinit var echo: Echo
    private lateinit var nav: NavController
    private lateinit var navBanner: View
    private lateinit var navArrow: TextView
    private lateinit var navDistance: TextView
    private lateinit var navInstruction: TextView
    private lateinit var navRemaining: TextView
    private lateinit var echoCard: View
    private lateinit var echoText: TextView
    private lateinit var btnView: TextView
    private lateinit var btnEcho: TextView
    private var wasAnchored = false
    private var wasReticle = false
    private var echoBusy = false
    private val hideEcho = Runnable { if (!echoBusy) echoCard.visibility = View.GONE }

    private val speechLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val text = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (r.resultCode == RESULT_OK && !text.isNullOrBlank()) askEcho(text) else setEchoBusy(false)
    }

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
        renderer.theme = runCatching { HoloTheme.valueOf(prefs.getString("theme", "EMBER")!!) }.getOrDefault(HoloTheme.EMBER)
        applyThemeToUi()

        surface.preserveEGLContextOnPause = true
        surface.setEGLContextClientVersion(3)
        surface.setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        surface.setRenderer(renderer)
        surface.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        setupGestures()
        setupButtons()
        setupV2()
        setupSystemBars()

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
        main.post(sunTicker)
        if (wasAnchored) sfx.startHum()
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
        voice.stop()
        sfx.stopHum()
    }

    override fun onDestroy() {
        super.onDestroy()
        session?.close()
        session = null
        voice.shutdown()
        sfx.release()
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
        nav.onLocation(ll)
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
        if (state.reticleVisible && !wasReticle && !state.anchored) sfx.play(Sfx.SCAN, 0.6f)
        wasReticle = state.reticleVisible
        if (state.anchored && !wasAnchored) {
            if (state.arMode) sfx.play(Sfx.DEPLOY)
            sfx.startHum()
        }
        wasAnchored = state.anchored
        updateNavBanner()
        val calib = if (compass.needsCalibration && state.geospatial == null) " · CALIBRATE COMPASS" else ""
        scene.data?.let { status.text = statusLine(it) + (state.geospatial?.let { g -> " · $g" } ?: "") + calib }
        updateTargetCard()
    }

    override fun onPick(result: PickResult?) {
        if (result == null) return
        nav.navigatorStopSilently()
        sfx.play(if (result is PickResult.BuildingHit) Sfx.SELECT else Sfx.WAYPOINT)
        main.postDelayed({ sfx.play(Sfx.ROUTE, 0.5f) }, 140)
        updateTargetCard()
        val route = synchronized(scene) { scene.route }
        val label = synchronized(scene) { scene.waypointLabel }
        if (route != null && label != null) {
            voice.speak("$label. ${Navigator.formatDistance(route.lengthMeters)}, about ${maxOf(1, route.walkMinutes.toInt())} minutes on foot.", interrupt = true)
        }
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
            if (nav.active) nav.stop() else synchronized(scene) { scene.clearWaypoint() }
            sfx.play(Sfx.SELECT, 0.5f)
            updateTargetCard()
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


    // ---------------------------------------------------------------- v0.2: ECHO, voice, sound, search

    private fun setupV2() {
        settings = AppSettings(this)
        sfx = SoundFx(this).apply { enabled = settings.soundsEnabled; humEnabled = settings.humEnabled }
        voice = VoiceOut(this) { speaking -> main.post { sfx.duck(speaking) } }
        echo = Echo(settings)
        nav = NavController(lifecycleScope, scene, this)
        Http.userAgent = "GroundZero-AR/${BuildConfig.VERSION_NAME} (Android)"
        if (BuildConfig.NOMINATIM_URL.isNotBlank()) com.groundzero.core.Geocoder.baseUrl = BuildConfig.NOMINATIM_URL
        if (BuildConfig.OSRM_URL.isNotBlank()) com.groundzero.core.OsrmDirections.baseUrl = BuildConfig.OSRM_URL
        if (BuildConfig.OVERPASS_URLS.isNotBlank()) {
            com.groundzero.core.OverpassQuery.ENDPOINTS = BuildConfig.OVERPASS_URLS.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
        navBanner = findViewById(R.id.navBanner)
        navArrow = findViewById(R.id.navArrow)
        navDistance = findViewById(R.id.navDistance)
        navInstruction = findViewById(R.id.navInstruction)
        navRemaining = findViewById(R.id.navRemaining)
        echoCard = findViewById(R.id.echoCard)
        echoText = findViewById(R.id.echoText)
        btnView = findViewById(R.id.btnView)
        btnEcho = findViewById(R.id.btnEcho)
        applyVoiceSettings()
        renderer.cityMode = settings.cityMode
        btnView.text = if (renderer.cityMode) "HOLO" else "CITY"

        btnView.setOnClickListener { setCityMode(!renderer.cityMode) }
        btnEcho.setOnClickListener { startVoiceQuery() }
        btnEcho.setOnLongClickListener { typedQuery(); true }
        findViewById<View>(R.id.btnScan).setOnClickListener { scanWithEcho() }
        findViewById<View>(R.id.btnSearch).setOnClickListener { searchDialog() }
        findViewById<View>(R.id.btnSettings).setOnClickListener { settingsDialog() }
        findViewById<View>(R.id.navStop).setOnClickListener {
            nav.stop(); voice.speak("Navigation ended.", interrupt = true); updateTargetCard()
        }
        echoCard.setOnClickListener { voice.stop(); echoCard.visibility = View.GONE }

        main.postDelayed({ sfx.play(Sfx.BOOT, 0.7f) }, 400)
        // Model updater: refresh the provider's model list in the background (daily).
        lifecycleScope.launch(Dispatchers.IO) { runCatching { echo.refreshModels() } }
    }

    private fun applyVoiceSettings() {
        voice.enabled = settings.voiceEnabled
        voice.premium = echo.premiumSpeech()
        sfx.enabled = settings.soundsEnabled
        sfx.humEnabled = settings.humEnabled
    }

    private fun setCityMode(city: Boolean) {
        renderer.cityMode = city
        settings.cityMode = city
        btnView.text = if (city) "HOLO" else "CITY"
        sfx.play(Sfx.SELECT, 0.6f)
        toast(if (city) "CITY RENDER · LIVE SUNLIGHT" else "HOLOGRAM")
    }

    /** Updates sun direction + daylight for CITY mode from the real time and position. */
    private val sunTicker = object : Runnable {
        override fun run() {
            val d = scene.data
            if (d != null) {
                val ll = synchronized(scene) { d.projection.toLatLon(scene.player) }
                val sun = Sun.position(ll, System.currentTimeMillis())
                renderer.sunDirMap = sun.direction()
                renderer.daylight = sun.daylight.toFloat()
            }
            main.postDelayed(this, 30_000)
        }
    }

    private fun setEchoBusy(busy: Boolean) {
        echoBusy = busy
        btnEcho.text = if (busy) "◌ THINKING" else "◉ ASK ECHO"
    }

    private fun showEcho(text: String, holdMs: Long = 14_000) {
        main.removeCallbacks(hideEcho)
        echoText.text = text
        echoCard.visibility = View.VISIBLE
        main.postDelayed(hideEcho, holdMs)
    }

    private fun requireEcho(): Boolean {
        if (echo.isConfigured()) return true
        sfx.play(Sfx.ERROR)
        showEcho("I need an AI provider key before I can talk. Open ⚙ SETTINGS and add an Anthropic, OpenAI or Ollama Cloud key.")
        voice.speak("I need an AI provider key before I can talk. Open settings to add one.", interrupt = true)
        return false
    }

    private fun startVoiceQuery() {
        if (echoBusy) return
        if (!requireEcho()) return
        voice.stop()
        sfx.play(Sfx.LISTEN)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Ask ECHO")
        setEchoBusy(true)
        runCatching { speechLauncher.launch(intent) }.onFailure { setEchoBusy(false); typedQuery() }
    }

    private fun typedQuery() {
        if (!requireEcho()) return
        val input = EditText(this).apply { hint = "Ask ECHO anything…"; setSingleLine(false) }
        AlertDialog.Builder(this)
            .setTitle("ASK ECHO")
            .setView(padded(input))
            .setPositiveButton("SEND") { _, _ -> input.text.toString().takeIf { it.isNotBlank() }?.let { askEcho(it) } }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun scanWithEcho() {
        if (echoBusy) return
        if (!requireEcho()) return
        sfx.play(Sfx.SHUTTER)
        setEchoBusy(true)
        renderer.requestSnapshot { bmp ->
            lifecycleScope.launch {
                val b64 = withContext(Dispatchers.Default) { encodeJpeg(bmp) }
                askEcho("I just took this photo through the camera. What am I looking at? React briefly, and connect it to the map if you can.", b64)
            }
        }
    }

    private fun encodeJpeg(src: Bitmap): String {
        val maxSide = 1024
        val scale = maxSide.toFloat() / maxOf(src.width, src.height)
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun askEcho(text: String, imageB64: String? = null) {
        setEchoBusy(true)
        sfx.play(Sfx.THINKING, 0.4f)
        showEcho(if (imageB64 != null) "Analyzing image…" else "“$text”", 60_000)
        val context = Echo.buildContext(scene, nav.navigator)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { echo.ask(text, context, imageB64) } }
            setEchoBusy(false)
            result.onSuccess { reply ->
                sfx.play(Sfx.REPLY, 0.6f)
                if (reply.say.isNotBlank()) {
                    showEcho(reply.say)
                    voice.speak(reply.say, interrupt = true)
                }
                reply.action?.let(::runAction)
            }.onFailure { e ->
                sfx.play(Sfx.ERROR)
                showEcho("Uplink problem: ${e.message}")
                voice.speak("I'm having trouble reaching my servers.", interrupt = true)
            }
        }
    }

    private fun runAction(a: AssistantAction) {
        when (a) {
            is AssistantAction.Navigate -> {
                val here = playerLatLon() ?: return
                nav.searchAndGo(a.query, here)
            }
            AssistantAction.StopNavigation -> { nav.stop(); updateTargetCard() }
            is AssistantAction.Zoom -> synchronized(scene) { scene.zoomBy(if (a.zoomIn) 1.6 else 1 / 1.6) }
            AssistantAction.Recenter -> { synchronized(scene) { scene.recenter() }; renderer.manualTwist = 0.0 }
            is AssistantAction.RenderMode -> if (a.city != renderer.cityMode) setCityMode(a.city)
        }
    }

    private fun playerLatLon(): LatLon? = synchronized(scene) { scene.data?.projection?.toLatLon(scene.player) }

    private fun searchDialog() {
        val here = playerLatLon()
        if (here == null) { toast("WAITING FOR POSITION"); return }
        val input = EditText(this).apply {
            hint = "Place, address or category (e.g. coffee)"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("SEARCH DESTINATION")
            .setView(padded(input))
            .setPositiveButton("SEARCH") { _, _ ->
                val q = input.text.toString().trim()
                if (q.isEmpty()) return@setPositiveButton
                status.text = "SEARCHING · ${q.uppercase(Locale.US)}"
                lifecycleScope.launch {
                    val places = runCatching { nav.search(q, here) }.getOrElse {
                        sfx.play(Sfx.ERROR); toast("SEARCH UNAVAILABLE"); return@launch
                    }
                    if (places.isEmpty()) { sfx.play(Sfx.ERROR); toast("NO RESULTS"); return@launch }
                    val labels = places.map { p ->
                        val d = LocalProjection.distance(here, p.location)
                        "${p.name} · ${fmtDist(d)}\n${p.kind.uppercase(Locale.US)} · ${p.displayName.take(70)}"
                    }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("SELECT DESTINATION")
                        .setItems(labels) { _, i -> sfx.play(Sfx.WAYPOINT); nav.navigateTo(places[i], here) }
                        .setNegativeButton("CANCEL", null)
                        .show()
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun settingsDialog() {
        val ctx = this
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        fun label(t: String) = TextView(ctx).apply { text = t; textSize = 12f; setPadding(0, 24, 0, 6); setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD) }

        root.addView(label("AI PROVIDER"))
        val group = RadioGroup(ctx)
        val providers = AiProvider.entries
        providers.forEachIndexed { i, p ->
            group.addView(RadioButton(ctx).apply { id = 1000 + i; text = p.label; isChecked = p == settings.provider })
        }
        root.addView(group)
        root.addView(label("API KEY (stored encrypted on this device)"))
        val keyField = EditText(ctx).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setSingleLine(true) }
        root.addView(keyField)
        root.addView(label("MODEL (Auto = newest, kept up to date)"))
        val spinner = Spinner(ctx)
        root.addView(spinner)
        val refresh = TextView(ctx).apply { text = "⟳ REFRESH MODEL LIST"; setPadding(0, 16, 0, 8) }
        root.addView(refresh)

        var current = settings.provider
        fun loadProvider(p: AiProvider) {
            current = p
            keyField.setText(settings.apiKey(p))
            val models = settings.cachedModels(p)
            val auto = "Auto · ${ModelCatalogNames.auto(p, models)}"
            val items = listOf(auto) + models.map { it.id }
            spinner.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, items)
            val sel = settings.model(p)
            spinner.setSelection(if (sel == "auto") 0 else (items.indexOf(sel).takeIf { it >= 0 } ?: 0))
        }
        loadProvider(current)
        group.setOnCheckedChangeListener { _, id -> settings.setApiKey(current, keyField.text.toString()); loadProvider(providers[id - 1000]) }
        refresh.setOnClickListener {
            settings.setApiKey(current, keyField.text.toString())
            refresh.text = "⟳ UPDATING…"
            val p = current
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) { runCatching { echo.refreshModels(p, force = true) } }
                refresh.text = r.fold({ "⟳ ${it.size} MODELS · UPDATED" }, { "⟳ FAILED: ${it.message?.take(60)}" })
                if (p == current) loadProvider(p)
            }
        }

        root.addView(label("VOICE & SOUND"))
        val cbVoice = CheckBox(ctx).apply { text = "ECHO voice + spoken directions"; isChecked = settings.voiceEnabled }
        val cbPremium = CheckBox(ctx).apply { text = "Premium neural voice (uses your OpenAI key)"; isChecked = settings.premiumVoice }
        val cbSfx = CheckBox(ctx).apply { text = "Sound effects"; isChecked = settings.soundsEnabled }
        val cbHum = CheckBox(ctx).apply { text = "Ambient hologram hum"; isChecked = settings.humEnabled }
        listOf(cbVoice, cbPremium, cbSfx, cbHum).forEach(root::addView)

        root.addView(label("PROJECTION RADIUS"))
        val sizes = doubleArrayOf(0.5, 0.75, 1.0, 1.5)
        val sizeGroup = RadioGroup(ctx).apply { orientation = RadioGroup.HORIZONTAL }
        sizes.forEachIndexed { i, r ->
            sizeGroup.addView(RadioButton(ctx).apply { id = 2000 + i; text = "${r}m"; isChecked = kotlin.math.abs(scene.floorRadius - r) < 1e-3 })
        }
        root.addView(sizeGroup)

        root.addView(TextView(ctx).apply {
            text = "PRIVACY POLICY ›"
            setPadding(0, 24, 0, 0)
            setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            setOnClickListener {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(PRIVACY_URL))) }
            }
        })
        root.addView(TextView(ctx).apply {
            text = "Keys are only sent to the provider you choose. Map data © OpenStreetMap contributors; search by Nominatim; walking routes by OSRM."
            textSize = 10f; alpha = 0.7f; setPadding(0, 24, 0, 0)
        })

        AlertDialog.Builder(ctx)
            .setTitle("⚙ GROUNDZERO SETTINGS")
            .setView(ScrollView(ctx).apply { addView(padded(root)) })
            .setPositiveButton("SAVE") { _, _ ->
                settings.setApiKey(current, keyField.text.toString())
                settings.provider = current
                val idx = spinner.selectedItemPosition
                settings.setModel(current, if (idx <= 0) "auto" else spinner.selectedItem.toString())
                settings.voiceEnabled = cbVoice.isChecked
                settings.premiumVoice = cbPremium.isChecked
                settings.soundsEnabled = cbSfx.isChecked
                settings.humEnabled = cbHum.isChecked
                val sizeIdx = sizeGroup.checkedRadioButtonId - 2000
                if (sizeIdx in sizes.indices) synchronized(scene) { scene.floorRadius = sizes[sizeIdx]; scene.rebuildPathMesh() }
                applyVoiceSettings()
                if (wasAnchored) sfx.startHum()
                sfx.play(Sfx.SELECT)
                toast("SETTINGS SAVED · ${current.label.uppercase(Locale.US)} · ${echo.resolvedModel(current)}")
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private object ModelCatalogNames {
        fun auto(p: AiProvider, models: List<com.groundzero.core.ai.ModelInfo>) =
            com.groundzero.core.ai.ModelCatalog.pickDefault(p, models)
    }

    private fun padded(v: View): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(48, 16, 48, 8)
        addView(v)
    }

    // ---------------------------------------------------------------- navigation callbacks

    override fun onRouteReady(route: NavRoute, rerouted: Boolean) {
        sfx.play(Sfx.ROUTE)
        updateTargetCard()
        updateNavBanner()
        if (rerouted) voice.speak("New route. ${route.steps.getOrNull(1)?.instruction ?: ""}", interrupt = true)
    }

    override fun onNavEvent(event: NavEvent) {
        when (event) {
            is NavEvent.Announce -> {
                if (event.urgent) sfx.play(Sfx.TURN, 0.7f)
                voice.speak(event.text, interrupt = event.urgent)
            }
            is NavEvent.Arrived -> {
                sfx.play(Sfx.ARRIVE)
                voice.speak(event.text, interrupt = true)
                showEcho(event.text)
            }
            NavEvent.OffRoute -> {}
        }
        updateNavBanner()
    }

    override fun onNavError(message: String) {
        sfx.play(Sfx.ERROR)
        showEcho(message)
        voice.speak(message, interrupt = true)
    }

    override fun onNavStopped() {
        updateNavBanner()
    }

    private fun updateNavBanner() {
        val n = nav.navigator
        val step = n?.currentStep
        if (n == null || step == null) { navBanner.visibility = View.GONE; return }
        navBanner.visibility = View.VISIBLE
        navArrow.text = Instructions.arrow(step.modifier, step.type)
        navDistance.text = if (n.distanceToNext.isNaN()) "—" else fmtDist(n.distanceToNext)
        navInstruction.text = step.instruction.uppercase(Locale.US)
        navRemaining.text = "${n.route.destinationName.uppercase(Locale.US)} · ${fmtDist(n.remaining)} · ${maxOf(1, (n.remaining / 1.4 / 60).toInt())} MIN"
    }


    // ---------------------------------------------------------------- system bars & back

    /**
     * Android 15 (targetSdk 35) forces edge-to-edge, so the HUD would otherwise sit under the status bar and the
     * back/home navigation bar. Pad the overlays by the real system-bar + cutout insets.
     */
    private fun setupSystemBars() {
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<View>(android.R.id.content)
        val topBar = findViewById<View>(R.id.topBar)
        val bottom = findViewById<View>(R.id.bottomPanel)
        val topLp = topBar.layoutParams as android.view.ViewGroup.MarginLayoutParams
        val navLp = navBanner.layoutParams as android.view.ViewGroup.MarginLayoutParams
        val baseTop = topLp.topMargin
        val baseNav = navLp.topMargin
        val basePad = intArrayOf(bottom.paddingLeft, bottom.paddingTop, bottom.paddingRight, bottom.paddingBottom)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            topLp.topMargin = baseTop + bars.top
            topBar.layoutParams = topLp
            navLp.topMargin = baseNav + bars.top
            navBanner.layoutParams = navLp
            bottom.setPadding(basePad[0] + bars.left, basePad[1], basePad[2] + bars.right, basePad[3] + bars.bottom)
            hud.insetTop = bars.top
            hud.insetBottom = bars.bottom
            insets
        }
        root.requestApplyInsets()

        // Back: close ECHO → end navigation → clear waypoint → leave the app.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val hasWaypoint = synchronized(scene) { scene.waypoint != null }
                when {
                    echoCard.visibility == View.VISIBLE -> { voice.stop(); echoCard.visibility = View.GONE }
                    nav.active -> { nav.stop(); voice.speak("Navigation ended.", interrupt = true); updateTargetCard() }
                    hasWaypoint -> { synchronized(scene) { scene.clearWaypoint() }; sfx.play(Sfx.SELECT, 0.5f); updateTargetCard() }
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })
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
