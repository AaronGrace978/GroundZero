import ARKit
import CoreLocation
import SceneKit
import UIKit
import GroundZeroCore

/// Main screen: AR (ARSCNView) or 3D preview (SCNView) with a custom Metal hologram pass + HUD.
final class MapViewController: UIViewController, ARSCNViewDelegate, ARSessionDelegate {

    private let scene = MapScene()
    private let location = LocationService()
    private lazy var repo: MapRepository = {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?.appendingPathComponent("osm")
        let v = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
        return MapRepository(cacheDir: caches, userAgent: "GroundZero-AR/\(v) (iOS)")
    }()

    private var sceneView: SCNView!
    private var arView: ARSCNView? { sceneView as? ARSCNView }
    private var holo: HoloRenderer?
    private let arSupported = ARWorldTrackingConfiguration.isSupported
    private var arMode = false

    // HUD
    private let hud = HudView()
    private let titleLabel = UILabel(), statusLabel = UILabel(), coordsLabel = UILabel(), hintLabel = UILabel()
    private let targetCard = UIView(), targetTitle = UILabel(), targetDetail = UILabel()
    private var buttons: [UIButton] = []
    private let modeButton = UIButton(type: .system)
    private let attribution = UILabel()

    // Shared with the render thread (guarded by stateLock).
    private let stateLock = NSLock()
    private var anchorWorld: SIMD3<Float>?
    private var arAnchor: ARAnchor?
    private var reticleWorld: SIMD3<Float>?
    private var manualTwist: Float = 0
    private var lastViewProj = matrix_identity_float4x4
    private var lastMapModel = matrix_identity_float4x4
    private var lastCamPos = SIMD3<Float>(0, 0, 0)
    private var lastTick = CACurrentMediaTime()
    private var trackingHint: String?

    // Preview orbit
    private var orbitYaw: Float = -25 * .pi / 180
    private var orbitPitch: Float = 52 * .pi / 180

    private var loading = false
    private var demoMode = false
    private var displayLink: CADisplayLink?
    private var theme: HoloTheme = HoloTheme(rawValue: UserDefaults.standard.string(forKey: "theme") ?? "") ?? .ember

    // v0.2: sound, voice, ECHO, navigation, CITY mode
    private let settings = AppSettings()
    private lazy var echo = EchoService(settings: settings)
    private let sfx = SoundFx()
    private let voice = VoiceOut()
    private let speech = SpeechInput()
    private var navigator: Navigator?
    private var destination: Place?
    private var lastReroute = Date.distantPast
    private var cityMode = false
    private var sunDirMap = SIMD3<Float>(0.3, 0.8, 0.5)
    private var daylight: Float = 1
    private var lastSunUpdate = Date.distantPast
    private var wasAnchored = false
    private var wasReticle = false
    private var echoBusy = false
    private let navBanner = UIView(), navArrow = UILabel(), navDistance = UILabel(), navInstruction = UILabel(), navRemaining = UILabel()
    private let echoCard = UIView(), echoLabel = UILabel(), echoText = UILabel()
    private let viewButton = UIButton(type: .system), echoButton = UIButton(type: .system)
    private var echoHideWork: DispatchWorkItem?

    override var prefersStatusBarHidden: Bool { true }
    override var supportedInterfaceOrientations: UIInterfaceOrientationMask { .portrait }

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(hex: 0x05080C)
        let saved = UserDefaults.standard
        if saved.object(forKey: "floorRadius") != nil { scene.floorRadius = saved.double(forKey: "floorRadius") }
        if saved.object(forKey: "viewRadius") != nil { scene.viewRadius = saved.double(forKey: "viewRadius") }
        setupSceneView(ar: arSupported && saved.object(forKey: "wantAr") as? Bool ?? true)
        setupHud()
        setupGestures()
        applyTheme()

        location.onFix = { [weak self] l in self?.onLocation(l) }
        location.onAuthorizationDenied = { [weak self] in self?.startDemo("LOCATION DENIED — DEMO GRID") }
        location.start()
        setupV2()
        DispatchQueue.main.asyncAfter(deadline: .now() + 15) { [weak self] in
            guard let self, self.scene.data == nil, !self.loading else { return }
            self.startDemo("NO GPS FIX — DEMO GRID")
        }
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        startSession()
        let link = CADisplayLink(target: self, selector: #selector(uiTick))
        link.preferredFramesPerSecond = 15
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        arView?.session.pause()
        displayLink?.invalidate()
        let d = UserDefaults.standard
        d.set(scene.floorRadius, forKey: "floorRadius")
        d.set(scene.viewRadius, forKey: "viewRadius")
        d.set(theme.rawValue, forKey: "theme")
    }

    // MARK: - Scene views

    private func setupSceneView(ar: Bool) {
        sceneView?.removeFromSuperview()
        arMode = ar
        let v: SCNView
        if ar {
            let a = ARSCNView(frame: view.bounds)
            a.automaticallyUpdatesLighting = false
            a.session.delegate = self
            v = a
        } else {
            v = SCNView(frame: view.bounds)
            v.backgroundColor = UIColor(hex: 0x05080C)
            v.rendersContinuously = true
        }
        v.scene = SCNScene()
        v.antialiasingMode = .none
        // Our Metal pass uses a standard (not reversed) depth range.
        v.usesReverseZ = false
        v.delegate = self
        v.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        v.isPlaying = true
        view.insertSubview(v, at: 0)
        sceneView = v
        if holo == nil { holo = HoloRenderer(device: v.device ?? MTLCreateSystemDefaultDevice()) }
        holo?.theme = theme
        modeButton.setTitle(ar ? "3D" : "AR", for: .normal)
        stateLock.lock(); anchorWorld = ar ? nil : .zero; reticleWorld = nil; stateLock.unlock()
    }

    private func startSession() {
        guard let a = arView else { return }
        let cfg = ARWorldTrackingConfiguration()
        cfg.planeDetection = [.horizontal]
        // -Z points to true north, +X east: the map needs no extra heading alignment.
        cfg.worldAlignment = .gravityAndHeading
        a.session.run(cfg, options: [.resetTracking, .removeExistingAnchors])
        stateLock.lock(); anchorWorld = nil; arAnchor = nil; stateLock.unlock()
    }

    // MARK: - ARSessionDelegate

    func session(_ session: ARSession, cameraDidChangeTrackingState camera: ARCamera) {
        let hint: String?
        switch camera.trackingState {
        case .normal: hint = nil
        case .notAvailable: hint = "TRACKING UNAVAILABLE"
        case .limited(let r):
            switch r {
            case .excessiveMotion: hint = "MOVE SLOWER"
            case .insufficientFeatures: hint = "AIM AT TEXTURED GROUND"
            case .initializing, .relocalizing: hint = "INITIALIZING TRACKING"
            @unknown default: hint = "LIMITED TRACKING"
            }
        }
        stateLock.lock(); trackingHint = hint; stateLock.unlock()
    }

    func session(_ session: ARSession, didFailWithError error: Error) {
        DispatchQueue.main.async { self.toast("AR FAILED — 3D PREVIEW"); self.setupSceneView(ar: false) }
    }

    // MARK: - Render loop (SceneKit render thread)

    func renderer(_ renderer: SCNSceneRenderer, didRenderScene scn: SCNScene, atTime time: TimeInterval) {
        guard let holo else { return }
        let viewport = renderer.currentViewport.size
        guard viewport.width > 0, viewport.height > 0 else { return }
        let now = CACurrentMediaTime()
        let dt = min(max(now - lastTick, 0), 0.25)
        lastTick = now

        var viewProj = matrix_identity_float4x4
        var camPos = SIMD3<Float>(0, 0, 0)
        var heading = Double.nan
        stateLock.lock()
        let anchor = anchorWorld, reticle = reticleWorld, twist = manualTwist
        stateLock.unlock()

        if arMode, let a = arView, let frame = a.session.currentFrame {
            let size = viewport // only the aspect ratio matters
            let proj = frame.camera.projectionMatrix(for: .portrait, viewportSize: size, zNear: 0.01, zFar: 100)
            let viewM = frame.camera.viewMatrix(for: .portrait)
            viewProj = proj * viewM
            let t = frame.camera.transform
            camPos = SIMD3(t.columns.3.x, t.columns.3.y, t.columns.3.z)
            // Heading of the display (camera axis, or device top when looking straight down).
            let inv = simd_inverse(viewM) // display-oriented camera-to-world
            let fwd = -SIMD3(inv.columns.2.x, inv.columns.2.y, inv.columns.2.z)
            let top = SIMD3(inv.columns.1.x, inv.columns.1.y, inv.columns.1.z)
            let v = hypot(fwd.x, fwd.z) > 0.4 ? fwd : top
            heading = Double(atan2(v.x, -v.z)) + Double(twist)
            if let anchorId = arAnchor?.identifier, let updated = frame.anchors.first(where: { $0.identifier == anchorId }) {
                let p = updated.transform.columns.3
                stateLock.lock(); anchorWorld = SIMD3(p.x, p.y, p.z); stateLock.unlock()
            }
        } else {
            let aspect = Float(viewport.width / viewport.height)
            let d = Float(3.6 * scene.floorRadius / 1.5)
            let eye = SIMD3<Float>(sin(orbitYaw) * cos(orbitPitch) * d, sin(orbitPitch) * d, cos(orbitYaw) * cos(orbitPitch) * d)
            viewProj = perspective(fovy: 55 * .pi / 180, aspect: aspect, near: 0.05, far: 60) *
                lookAt(eye: eye, target: SIMD3(0, -0.15, 0), up: SIMD3(0, 1, 0))
            camPos = eye
            if !location.headingRad.isNaN { heading = location.headingRad }
        }

        scene.locked {
            if !heading.isNaN { scene.playerHeading = Angles.wrap(heading) }
        }
        scene.tick(dt)

        let yaw = twist
        stateLock.lock()
        let city = cityMode, sun = sunDirMap, day = daylight
        stateLock.unlock()
        let input = HoloFrameInput(viewProj: viewProj, camPos: camPos, anchor: anchor, yaw: yaw, reticle: reticle,
                                   city: city, sunDirMap: sun, daylight: day)
        holo.theme = theme
        holo.draw(renderer: renderer, scene: scene, input: input)

        // Remember matrices for picking on the main thread.
        if let anchor {
            let (sc, ex, cen) = scene.locked { (scene.scale, scene.heightExaggeration, scene.center) }
            let mapModel = translation(anchor) * rotationY(yaw) * scaling(Float(sc), Float(sc * ex), Float(sc)) *
                translation(SIMD3(Float(-cen.x), 0, Float(cen.y)))
            stateLock.lock()
            lastViewProj = viewProj; lastMapModel = mapModel; lastCamPos = camPos
            stateLock.unlock()
        }
    }

    // MARK: - UI tick (main thread): reticle raycast + HUD

    @objc private func uiTick() {
        stateLock.lock()
        let anchored = anchorWorld != nil
        let hint = trackingHint
        stateLock.unlock()

        if arMode, !anchored, let a = arView {
            let center = CGPoint(x: a.bounds.midX, y: a.bounds.midY)
            var hit: SIMD3<Float>?
            if let q = a.raycastQuery(from: center, allowing: .existingPlaneGeometry, alignment: .horizontal),
               let r = a.session.raycast(q).first {
                let p = r.worldTransform.columns.3
                hit = SIMD3(p.x, p.y, p.z)
            }
            stateLock.lock(); reticleWorld = hit; stateLock.unlock()
        }

        let headingRad: Double = scene.locked { scene.playerHeading }
        let headingDeg = (headingRad * 180 / .pi + 360).truncatingRemainder(dividingBy: 360)
        hud.headingDeg = headingDeg
        hud.zoom01 = scene.zoomLevel01
        hud.scaleLabel = scene.scaleLabel
        hud.showCrosshair = arMode && !anchored

        stateLock.lock(); let reticle = reticleWorld; stateLock.unlock()
        var text: String?
        if scene.data == nil { text = "ACQUIRING POSITION" }
        else if arMode, let hint { text = hint }
        else if arMode, !anchored { text = reticle == nil ? "SCAN THE GROUND" : "TAP TO DEPLOY MAP" }
        hintLabel.text = text.map { "  \($0)  " }
        hintLabel.isHidden = text == nil
        if arMode, !anchored, reticle != nil, !wasReticle { sfx.play(.scan, volume: 0.6) }
        wasReticle = reticle != nil
        if anchored && !wasAnchored { sfx.startHum() }
        wasAnchored = anchored
        if Date().timeIntervalSince(lastSunUpdate) > 30 { updateSun() }
        updateNavBanner()
        updateTargetCard()
    }

    // MARK: - Location & data

    private func onLocation(_ l: CLLocation) {
        guard !demoMode else { return }
        let ll = LatLon(l.coordinate.latitude, l.coordinate.longitude)
        coordsLabel.text = String(format: "%.5f\n%.5f\n±%.0fm", ll.lat, ll.lon, l.horizontalAccuracy)
        guard let d = scene.data else { loadData(ll); return }
        scene.updatePlayerLocation(ll, accuracy: l.horizontalAccuracy)
        navUpdate(ll)
        if LocalProjection.distance(d.origin, ll) > d.radiusMeters * 0.45 || scene.needsMoreData { loadData(ll) }
    }

    private func loadData(_ center: LatLon) {
        guard !loading else { return }
        loading = true
        let radius = scene.fetchRadius()
        statusLabel.text = "ACQUIRING MAP DATA · \(radius)M"
        Task { [weak self] in
            guard let self else { return }
            do {
                let data = try await self.repo.load(center: center, radius: radius)
                await Task.detached { self.scene.setData(data) }.value
                await MainActor.run {
                    self.loading = false
                    self.scene.updatePlayerLocation(center, accuracy: self.location.last?.horizontalAccuracy ?? 10)
                    self.statusLabel.text = self.statusLine(data)
                    if data.buildings.isEmpty && data.roads.isEmpty { self.toast("NO MAPPED STRUCTURES NEARBY") }
                }
            } catch {
                await MainActor.run {
                    self.loading = false
                    if self.scene.data == nil { self.startDemo("NETWORK OFFLINE — DEMO GRID", at: center) }
                    else { self.statusLabel.text = "UPLINK FAILED · USING CACHED MAP" }
                }
            }
        }
    }

    private func startDemo(_ reason: String, at: LatLon? = nil) {
        if scene.data != nil && (demoMode || at == nil) { return }
        demoMode = true
        let origin = at ?? LatLon(40.7580, -73.9855)
        Task.detached { [weak self] in
            guard let self else { return }
            let data = DemoCity.generate(origin: origin)
            self.scene.setData(data)
            self.scene.updatePlayerLocation(origin, accuracy: 5)
            await MainActor.run {
                self.statusLabel.text = self.statusLine(data)
                self.toast(reason)
            }
        }
    }

    private func statusLine(_ d: MapData) -> String {
        "\(d.buildings.count) STRUCT · \(d.roads.count) ROUTES · \(d.source.hasPrefix("Demo") ? "SIM" : "OSM")"
    }

    // MARK: - Input

    private func setupGestures() {
        let tap = UITapGestureRecognizer(target: self, action: #selector(onTap(_:)))
        let pinch = UIPinchGestureRecognizer(target: self, action: #selector(onPinch(_:)))
        let rot = UIRotationGestureRecognizer(target: self, action: #selector(onRotate(_:)))
        let pan = UIPanGestureRecognizer(target: self, action: #selector(onPan(_:)))
        pan.maximumNumberOfTouches = 1
        pinch.delegate = self; rot.delegate = self
        for g in [tap, pinch, rot, pan] { view.addGestureRecognizer(g) }
    }

    @objc private func onTap(_ g: UITapGestureRecognizer) {
        let pt = g.location(in: sceneView)
        stateLock.lock()
        let anchored = anchorWorld != nil
        let reticle = reticleWorld
        stateLock.unlock()

        if arMode && !anchored {
            guard let r = reticle, let a = arView else { return }
            let anchor = ARAnchor(name: "groundzero", transform: translation(r))
            a.session.add(anchor: anchor)
            stateLock.lock(); anchorWorld = r; arAnchor = anchor; stateLock.unlock()
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
            sfx.play(.deploy)
            return
        }
        guard let ray = screenRay(pt) else { return }
        let result: PickResult? = scene.locked {
            guard let d = scene.data else { return nil }
            return Picker.pick(ray: ray, data: d, buildingMesh: scene.buildingMesh, center: scene.center, maxRadius: scene.viewRadius)
        }
        if let result {
            scene.select(result)
            stopNavigationSilently()
            if case .building = result { sfx.play(.select) } else { sfx.play(.waypoint) }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.14) { self.sfx.play(.route, volume: 0.5) }
            let (r, label) = scene.locked { (scene.route, scene.waypointLabel) }
            if let r, let label {
                voice.speak("\(label). \(Navigator.formatDistance(r.lengthMeters)), about \(max(1, Int(r.walkMinutes))) minutes on foot.", interrupt: true)
            }
            UISelectionFeedbackGenerator().selectionChanged()
        }
        updateTargetCard()
    }

    /// Screen point -> ray in map-mesh coordinates.
    private func screenRay(_ p: CGPoint) -> Ray? {
        let size = sceneView.bounds.size
        stateLock.lock()
        let vp = lastViewProj, mm = lastMapModel, cam = lastCamPos
        stateLock.unlock()
        let nx = Float(2 * p.x / size.width - 1), ny = Float(1 - 2 * p.y / size.height)
        let inv = simd_inverse(vp * mm)
        let far = inv * SIMD4<Float>(nx, ny, 0.5, 1)
        guard abs(far.w) > 1e-9 else { return nil }
        let target = SIMD3(far.x, far.y, far.z) / far.w
        let c4 = simd_inverse(mm) * SIMD4(cam, 1)
        let origin = SIMD3(c4.x, c4.y, c4.z) / c4.w
        let dir = target - origin
        return Ray(origin: SIMD3(Double(origin.x), Double(origin.y), Double(origin.z)),
                   dir: SIMD3(Double(dir.x), Double(dir.y), Double(dir.z)))
    }

    private var lastPinch: CGFloat = 1
    @objc private func onPinch(_ g: UIPinchGestureRecognizer) {
        if g.state == .began { lastPinch = 1 }
        scene.zoom(by: Double(g.scale / lastPinch))
        lastPinch = g.scale
        if g.state == .ended, scene.needsMoreData, !demoMode, let l = location.last {
            loadData(LatLon(l.coordinate.latitude, l.coordinate.longitude))
        }
    }

    private var lastRotation: CGFloat = 0
    @objc private func onRotate(_ g: UIRotationGestureRecognizer) {
        if g.state == .began { lastRotation = 0 }
        // Clockwise finger twist (positive) turns the map clockwise as seen from above.
        let d = Float(g.rotation - lastRotation)
        lastRotation = g.rotation
        stateLock.lock(); manualTwist -= d; stateLock.unlock()
    }

    @objc private func onPan(_ g: UIPanGestureRecognizer) {
        guard !arMode else { return }
        let t = g.translation(in: view)
        g.setTranslation(.zero, in: view)
        orbitYaw -= Float(t.x) * 0.008
        orbitPitch = min(max(orbitPitch + Float(t.y) * 0.006, 12 * .pi / 180), 88 * .pi / 180)
    }

    // MARK: - HUD

    private func styled(_ l: UILabel, size: CGFloat, weight: UIFont.Weight = .bold) {
        l.font = .monospacedSystemFont(ofSize: size, weight: weight)
        l.numberOfLines = 0
        l.layer.shadowOffset = .zero
        l.layer.shadowRadius = 5
        l.layer.shadowOpacity = 0.8
    }

    private func setupHud() {
        hud.frame = view.bounds
        hud.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(hud)

        styled(titleLabel, size: 16); titleLabel.text = "GROUNDZERO"
        styled(statusLabel, size: 10, weight: .medium); statusLabel.text = "INITIALIZING"
        styled(coordsLabel, size: 10, weight: .medium); coordsLabel.textAlignment = .right; coordsLabel.text = "--.-----\n--.-----"
        styled(hintLabel, size: 13)
        hintLabel.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.6)
        hintLabel.layer.borderWidth = 1
        hintLabel.textAlignment = .center
        styled(targetTitle, size: 14)
        styled(targetDetail, size: 11, weight: .medium)
        styled(attribution, size: 9, weight: .regular); attribution.text = "© OpenStreetMap contributors"; attribution.alpha = 0.7

        targetCard.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.6)
        targetCard.layer.borderWidth = 1
        targetCard.isHidden = true
        let cardStack = UIStackView(arrangedSubviews: [targetTitle, targetDetail])
        cardStack.axis = .vertical; cardStack.spacing = 4
        cardStack.translatesAutoresizingMaskIntoConstraints = false
        targetCard.addSubview(cardStack)

        let titleStack = UIStackView(arrangedSubviews: [titleLabel, statusLabel])
        titleStack.axis = .vertical
        let gearButton = UIButton(type: .system)
        gearButton.setTitle("⚙", for: .normal)
        gearButton.titleLabel?.font = .systemFont(ofSize: 24, weight: .bold)
        gearButton.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.5)
        gearButton.layer.borderWidth = 1
        gearButton.accessibilityLabel = "Settings"
        gearButton.addTarget(self, action: #selector(openSettings), for: .touchUpInside)
        gearButton.widthAnchor.constraint(equalToConstant: 48).isActive = true
        gearButton.heightAnchor.constraint(equalToConstant: 48).isActive = true
        buttons.append(gearButton)
        let top = UIStackView(arrangedSubviews: [titleStack, coordsLabel, gearButton])
        top.alignment = .top
        top.spacing = 12

        let actions: [(String, Selector)] = [("CENTER", #selector(recenter)), ("CLEAR", #selector(clearWaypoint)),
                                             ("CITY", #selector(toggleCity)), ("THEME", #selector(cycleTheme))]
        for (t, s) in actions {
            let b = t == "CITY" ? viewButton : UIButton(type: .system)
            b.setTitle(t, for: .normal)
            b.addTarget(self, action: s, for: .touchUpInside)
            buttons.append(b)
        }
        modeButton.setTitle(arMode ? "3D" : "AR", for: .normal)
        modeButton.addTarget(self, action: #selector(toggleMode), for: .touchUpInside)
        buttons.append(modeButton)
        for b in buttons {
            b.titleLabel?.font = .monospacedSystemFont(ofSize: 11, weight: .bold)
            b.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.5)
            b.layer.borderWidth = 1
            b.heightAnchor.constraint(equalToConstant: 38).isActive = true
        }
        let row = UIStackView(arrangedSubviews: buttons)
        row.distribution = .fillEqually; row.spacing = 6

        echoButton.setTitle("◉ ASK ECHO", for: .normal)
        echoButton.addTarget(self, action: #selector(echoTapped), for: .touchUpInside)
        let longPress = UILongPressGestureRecognizer(target: self, action: #selector(echoLongPress(_:)))
        echoButton.addGestureRecognizer(longPress)
        let scanButton = UIButton(type: .system)
        scanButton.setTitle("◎ SCAN", for: .normal)
        scanButton.addTarget(self, action: #selector(scanTapped), for: .touchUpInside)
        let goButton = UIButton(type: .system)
        goButton.setTitle("⌕ GO TO", for: .normal)
        goButton.addTarget(self, action: #selector(searchTapped), for: .touchUpInside)
        let row2Buttons = [echoButton, scanButton, goButton]
        for b in row2Buttons {
            b.titleLabel?.font = .monospacedSystemFont(ofSize: 11, weight: .bold)
            b.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.5)
            b.layer.borderWidth = 1
            b.heightAnchor.constraint(equalToConstant: 38).isActive = true
            buttons.append(b)
        }
        let row2 = UIStackView(arrangedSubviews: row2Buttons)
        row2.distribution = .fillProportionally; row2.spacing = 6

        let redeploy = UIButton(type: .system)
        redeploy.setTitle("⟲ RE-DEPLOY", for: .normal)
        redeploy.titleLabel?.font = .monospacedSystemFont(ofSize: 10, weight: .bold)
        redeploy.addTarget(self, action: #selector(redeployMap), for: .touchUpInside)
        buttons.append(redeploy)
        redeploy.titleLabel?.font = .monospacedSystemFont(ofSize: 11, weight: .bold)
        redeploy.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.5)
        redeploy.layer.borderWidth = 1
        redeploy.contentEdgeInsets = UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 12)
        redeploy.heightAnchor.constraint(equalToConstant: 40).isActive = true
        let footer = UIStackView(arrangedSubviews: [redeploy, UIView(), attribution])
        footer.alignment = .center
        footer.spacing = 12

        // ECHO reply card
        echoCard.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.6)
        echoCard.layer.borderWidth = 1
        echoCard.isHidden = true
        styled(echoLabel, size: 10); echoLabel.text = "ECHO ›"
        styled(echoText, size: 13, weight: .medium)
        let echoStack = UIStackView(arrangedSubviews: [echoLabel, echoText])
        echoStack.axis = .vertical; echoStack.spacing = 4
        echoStack.translatesAutoresizingMaskIntoConstraints = false
        echoCard.addSubview(echoStack)
        NSLayoutConstraint.activate([
            echoStack.topAnchor.constraint(equalTo: echoCard.topAnchor, constant: 10),
            echoStack.bottomAnchor.constraint(equalTo: echoCard.bottomAnchor, constant: -10),
            echoStack.leadingAnchor.constraint(equalTo: echoCard.leadingAnchor, constant: 10),
            echoStack.trailingAnchor.constraint(equalTo: echoCard.trailingAnchor, constant: -10),
        ])
        echoCard.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(dismissEcho)))

        // Turn-by-turn banner
        navBanner.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.7)
        navBanner.layer.borderWidth = 1
        navBanner.isHidden = true
        styled(navArrow, size: 34); navArrow.textAlignment = .center
        styled(navDistance, size: 18)
        styled(navInstruction, size: 12, weight: .medium)
        styled(navRemaining, size: 10, weight: .regular); navRemaining.alpha = 0.75
        let navStop = UIButton(type: .system)
        navStop.setTitle("✕", for: .normal)
        navStop.titleLabel?.font = .systemFont(ofSize: 20, weight: .bold)
        navStop.addTarget(self, action: #selector(stopNavigationTapped), for: .touchUpInside)
        buttons.append(navStop)
        let navText = UIStackView(arrangedSubviews: [navDistance, navInstruction, navRemaining])
        navText.axis = .vertical
        let navStack = UIStackView(arrangedSubviews: [navArrow, navText, navStop])
        navStack.spacing = 10; navStack.alignment = .center
        navArrow.widthAnchor.constraint(equalToConstant: 48).isActive = true
        navStack.translatesAutoresizingMaskIntoConstraints = false
        navBanner.addSubview(navStack)
        NSLayoutConstraint.activate([
            navStack.topAnchor.constraint(equalTo: navBanner.topAnchor, constant: 10),
            navStack.bottomAnchor.constraint(equalTo: navBanner.bottomAnchor, constant: -10),
            navStack.leadingAnchor.constraint(equalTo: navBanner.leadingAnchor, constant: 10),
            navStack.trailingAnchor.constraint(equalTo: navBanner.trailingAnchor, constant: -10),
        ])
        navBanner.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(navBanner)
        NSLayoutConstraint.activate([
            navBanner.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 150),
            navBanner.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            navBanner.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
        ])

        let bottom = UIStackView(arrangedSubviews: [echoCard, targetCard, row, row2, footer])
        bottom.axis = .vertical; bottom.spacing = 10

        for v in [top, hintLabel, bottom] as [UIView] {
            v.translatesAutoresizingMaskIntoConstraints = false
            view.addSubview(v)
        }
        let g = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            top.topAnchor.constraint(equalTo: g.topAnchor, constant: 78),
            top.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 22),
            top.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -22),
            hintLabel.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            hintLabel.centerYAnchor.constraint(equalTo: view.centerYAnchor, constant: 70),
            hintLabel.heightAnchor.constraint(equalToConstant: 34),
            bottom.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            bottom.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            bottom.bottomAnchor.constraint(equalTo: g.bottomAnchor, constant: -12),
            cardStack.topAnchor.constraint(equalTo: targetCard.topAnchor, constant: 10),
            cardStack.bottomAnchor.constraint(equalTo: targetCard.bottomAnchor, constant: -10),
            cardStack.leadingAnchor.constraint(equalTo: targetCard.leadingAnchor, constant: 10),
            cardStack.trailingAnchor.constraint(equalTo: targetCard.trailingAnchor, constant: -10),
        ])
    }

    private func applyTheme() {
        let p = UIColor(hex: theme.ui.primary), a = UIColor(hex: theme.ui.accent)
        hud.primary = p; hud.accent = a
        for l in [echoLabel, echoText, navArrow, navDistance, navInstruction, navRemaining] {
            l.textColor = p; l.layer.shadowColor = p.cgColor
        }
        echoCard.layer.borderColor = p.withAlphaComponent(0.4).cgColor
        navBanner.layer.borderColor = p.withAlphaComponent(0.5).cgColor
        for l in [titleLabel, statusLabel, coordsLabel, hintLabel, targetDetail, attribution] {
            l.textColor = p; l.layer.shadowColor = p.cgColor
        }
        targetTitle.textColor = a; targetTitle.layer.shadowColor = a.cgColor
        hintLabel.layer.borderColor = p.withAlphaComponent(0.6).cgColor
        targetCard.layer.borderColor = p.withAlphaComponent(0.4).cgColor
        for b in buttons {
            b.setTitleColor(p, for: .normal)
            b.layer.borderColor = p.withAlphaComponent(0.7).cgColor
        }
        holo?.theme = theme
    }

    private func updateTargetCard() {
        let snap = scene.locked { (scene.route, scene.waypointLabel, scene.waypoint, scene.player, scene.selectedBuilding) }
        guard let route = snap.0, let wp = snap.2 else {
            targetCard.isHidden = true
            hud.targetBearing = .nan
            return
        }
        let player = snap.3
        targetCard.isHidden = false
        targetTitle.text = (snap.1 ?? "WAYPOINT").uppercased()
        let bearing = (atan2(wp.x - player.x, wp.y - player.y) * 180 / .pi + 360).truncatingRemainder(dividingBy: 360)
        hud.targetBearing = bearing
        var lines = [String(format: "DIST %@ · %@ %03.0f°", fmt(player.distance(to: wp)), Angles.compassName(bearing), bearing)]
        lines.append(String(format: "ROUTE %@ · ETA %.0f MIN%@", fmt(route.lengthMeters), max(route.walkMinutes, 1),
                            route.onStreets ? "" : " (DIRECT)"))
        if let b = snap.4 {
            let lv = b.levels.map { "\($0) FLOORS · " } ?? ""
            lines.append(String(format: "%@%.0fM · %@", lv, b.height, b.kind.uppercased()))
        }
        targetDetail.text = lines.joined(separator: "\n")
    }

    private func fmt(_ m: Double) -> String { m >= 1000 ? String(format: "%.2fKM", m / 1000) : String(format: "%.0fM", m) }

    // MARK: - Actions

    @objc private func recenter() {
        scene.recenter()
        stateLock.lock(); manualTwist = 0; stateLock.unlock()
    }

    @objc private func clearWaypoint() {
        navigator = nil; destination = nil
        scene.clearWaypoint()
        sfx.play(.select, volume: 0.5)
        updateTargetCard()
        updateNavBanner()
    }

    @objc private func cycleSize() {
        let sizes = [0.5, 0.75, 1.0, 1.5]
        let next = sizes.first { $0 > scene.floorRadius + 1e-3 } ?? sizes[0]
        scene.locked { scene.floorRadius = next }
        scene.rebuildPathMesh()
        toast(String(format: "PROJECTION RADIUS %.2fM", next))
    }

    @objc private func cycleTheme() {
        theme = theme.next
        applyTheme()
        toast(theme.label)
    }

    @objc private func toggleMode() {
        let wantAr = !arMode
        guard !wantAr || arSupported else { toast("AR NOT SUPPORTED ON THIS DEVICE"); return }
        arView?.session.pause()
        UserDefaults.standard.set(wantAr, forKey: "wantAr")
        setupSceneView(ar: wantAr)
        if wantAr { startSession() }
        applyTheme()
    }

    @objc private func redeployMap() {
        guard arMode else { return }
        stateLock.lock()
        if let a = arAnchor { arView?.session.remove(anchor: a) }
        anchorWorld = nil; arAnchor = nil; manualTwist = 0
        stateLock.unlock()
    }

    private func toast(_ msg: String) {
        let l = UILabel()
        styled(l, size: 12)
        l.text = "  \(msg)  "
        l.textColor = UIColor(hex: theme.ui.primary)
        l.backgroundColor = UIColor(hex: 0x070B10, alpha: 0.8)
        l.sizeToFit()
        l.center = CGPoint(x: view.bounds.midX, y: view.bounds.height * 0.72)
        view.addSubview(l)
        UIView.animate(withDuration: 0.4, delay: 1.8, options: [], animations: { l.alpha = 0 }) { _ in l.removeFromSuperview() }
    }
}

extension MapViewController: UIGestureRecognizerDelegate {
    func gestureRecognizer(_ g: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool {
        (g is UIPinchGestureRecognizer || g is UIRotationGestureRecognizer) &&
            (other is UIPinchGestureRecognizer || other is UIRotationGestureRecognizer)
    }
}

// MARK: - v0.2: ECHO assistant, voice, sound, navigation, CITY mode

extension MapViewController {
    fileprivate func setupV2() {
        let info = Bundle.main.infoDictionary ?? [:]
        GeoServices.configure(nominatim: info["GZNominatimURL"] as? String, osrm: info["GZOsrmURL"] as? String,
                              overpass: info["GZOverpassURLs"] as? String)
        GeoServices.setUserAgent("GroundZero-AR/\(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0") (iOS)")
        cityMode = settings.cityMode
        viewButton.setTitle(cityMode ? "HOLO" : "CITY", for: .normal)
        voice.onSpeaking = { [weak self] speaking in DispatchQueue.main.async { self?.sfx.duck(speaking) } }
        applyVoiceSettings()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { self.sfx.play(.boot, volume: 0.7) }
        // Model updater: refresh the provider's model list in the background (daily).
        Task { _ = try? await echo.refreshModels() }
    }

    fileprivate func applyVoiceSettings() {
        voice.enabled = settings.voiceEnabled
        voice.premium = echo.premiumSpeech()
        sfx.enabled = settings.soundsEnabled
        sfx.humEnabled = settings.humEnabled
    }

    fileprivate func updateSun() {
        lastSunUpdate = Date()
        let ll: LatLon? = scene.locked { scene.data.map { $0.projection.toLatLon(scene.player) } }
        guard let ll else { return }
        let sun = Sun.position(at: ll, date: Date())
        stateLock.lock()
        sunDirMap = sun.direction
        daylight = Float(sun.daylight)
        stateLock.unlock()
    }

    @objc fileprivate func toggleCity() {
        stateLock.lock(); cityMode.toggle(); let c = cityMode; stateLock.unlock()
        settings.cityMode = c
        viewButton.setTitle(c ? "HOLO" : "CITY", for: .normal)
        sfx.play(.select, volume: 0.6)
        updateSun()
        toast(c ? "CITY RENDER · LIVE SUNLIGHT" : "HOLOGRAM")
    }

    fileprivate func playerLatLon() -> LatLon? {
        scene.locked { scene.data.map { $0.projection.toLatLon(scene.player) } }
    }

    // MARK: ECHO

    fileprivate func requireEcho() -> Bool {
        if echo.isConfigured { return true }
        sfx.play(.error)
        showEcho("I need an AI provider key before I can talk. Open ⚙ SETTINGS and add an Anthropic, OpenAI or Ollama Cloud key.")
        voice.speak("I need an AI provider key before I can talk. Open settings to add one.", interrupt: true)
        return false
    }

    fileprivate func setEchoBusy(_ busy: Bool, title: String? = nil) {
        echoBusy = busy
        echoButton.setTitle(title ?? (busy ? "◌ THINKING" : "◉ ASK ECHO"), for: .normal)
    }

    fileprivate func showEcho(_ text: String, hold: TimeInterval = 14) {
        echoHideWork?.cancel()
        echoText.text = text
        echoCard.isHidden = false
        let work = DispatchWorkItem { [weak self] in
            guard let self, !self.echoBusy else { return }
            self.echoCard.isHidden = true
        }
        echoHideWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + hold, execute: work)
    }

    @objc fileprivate func dismissEcho() {
        voice.stop()
        echoCard.isHidden = true
    }

    /// Tap: start listening; tap again: send. (Long-press: type instead.)
    @objc fileprivate func echoTapped() {
        if speech.listening { speech.stop(); return }
        guard !echoBusy, requireEcho() else { return }
        speech.requestAuthorization { [weak self] ok in
            guard let self else { return }
            guard ok else { self.typedQuery(); return }
            self.voice.stop()
            self.sfx.play(.listen)
            self.setEchoBusy(false, title: "● LISTENING · TAP TO SEND")
            self.showEcho("Listening…", hold: 30)
            self.speech.start(onPartial: { [weak self] t in self?.echoText.text = "“\(t)”" },
                              onResult: { [weak self] text in
                                  guard let self else { return }
                                  self.setEchoBusy(false)
                                  if let text { self.askEcho(text) } else { self.echoCard.isHidden = true }
                              })
        }
    }

    @objc fileprivate func echoLongPress(_ g: UILongPressGestureRecognizer) {
        if g.state == .began { typedQuery() }
    }

    fileprivate func typedQuery() {
        guard requireEcho() else { return }
        let a = UIAlertController(title: "ASK ECHO", message: nil, preferredStyle: .alert)
        a.addTextField { $0.placeholder = "Ask ECHO anything…" }
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        a.addAction(UIAlertAction(title: "Send", style: .default) { [weak self] _ in
            if let t = a.textFields?.first?.text, !t.isEmpty { self?.askEcho(t) }
        })
        present(a, animated: true)
    }

    @objc fileprivate func scanTapped() {
        guard !echoBusy, requireEcho() else { return }
        sfx.play(.shutter)
        let image = sceneView.snapshot()
        let maxSide: CGFloat = 1024
        let scale = min(1, maxSide / max(image.size.width, image.size.height))
        let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        let resized = UIGraphicsImageRenderer(size: size).image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
        guard let jpeg = resized.jpegData(compressionQuality: 0.82) else { return }
        askEcho("I just took this photo through the camera. What am I looking at? React briefly, and connect it to the map if you can.",
                image: jpeg.base64EncodedString())
    }

    fileprivate func askEcho(_ text: String, image: String? = nil) {
        setEchoBusy(true)
        sfx.play(.thinking, volume: 0.4)
        showEcho(image != nil ? "Analyzing image…" : "“\(text)”", hold: 60)
        let context = EchoService.buildContext(scene: scene, navigator: navigator)
        Task { @MainActor in
            do {
                let reply = try await echo.ask(text, context: context, imageJpegBase64: image)
                setEchoBusy(false)
                sfx.play(.reply, volume: 0.6)
                if !reply.say.isEmpty {
                    showEcho(reply.say)
                    voice.speak(reply.say, interrupt: true)
                }
                if let a = reply.action { runAction(a) }
            } catch {
                setEchoBusy(false)
                sfx.play(.error)
                showEcho("Uplink problem: \(error.localizedDescription)")
                voice.speak("I'm having trouble reaching my servers.", interrupt: true)
            }
        }
    }

    fileprivate func runAction(_ a: AssistantAction) {
        switch a {
        case .navigate(let q):
            guard let here = playerLatLon() else { return }
            Task { @MainActor in
                do {
                    let places = try await GeoServices.search(q, near: here)
                    guard let best = places.first else { navError("I couldn't find \(q) nearby."); return }
                    startNavigation(to: best, from: here)
                } catch { navError("I couldn't reach the search service.") }
            }
        case .stopNavigation: clearWaypoint()
        case .zoom(let zoomIn): scene.zoom(by: zoomIn ? 1.6 : 1 / 1.6)
        case .recenter: recenter()
        case .renderMode(let city): if city != cityMode { toggleCity() }
        }
    }

    // MARK: Search & navigation

    @objc fileprivate func searchTapped() {
        guard let here = playerLatLon() else { toast("WAITING FOR POSITION"); return }
        let a = UIAlertController(title: "SEARCH DESTINATION", message: nil, preferredStyle: .alert)
        a.addTextField { $0.placeholder = "Place, address or category (e.g. coffee)" }
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        a.addAction(UIAlertAction(title: "Search", style: .default) { [weak self] _ in
            guard let self, let q = a.textFields?.first?.text?.trimmingCharacters(in: .whitespaces), !q.isEmpty else { return }
            self.statusLabel.text = "SEARCHING · \(q.uppercased())"
            Task { @MainActor in
                do {
                    let places = try await GeoServices.search(q, near: here)
                    guard !places.isEmpty else { self.sfx.play(.error); self.toast("NO RESULTS"); return }
                    let sheet = UIAlertController(title: "SELECT DESTINATION", message: nil, preferredStyle: .actionSheet)
                    for p in places {
                        let d = LocalProjection.distance(here, p.location)
                        sheet.addAction(UIAlertAction(title: "\(p.name) · \(self.fmtDistance(d))", style: .default) { _ in
                            self.sfx.play(.waypoint)
                            self.startNavigation(to: p, from: here)
                        })
                    }
                    sheet.addAction(UIAlertAction(title: "Cancel", style: .cancel))
                    sheet.popoverPresentationController?.sourceView = self.view
                    self.present(sheet, animated: true)
                } catch {
                    self.sfx.play(.error); self.toast("SEARCH UNAVAILABLE")
                }
            }
        })
        present(a, animated: true)
    }

    fileprivate func fmtDistance(_ m: Double) -> String {
        m >= 1000 ? String(format: "%.2fKM", m / 1000) : String(format: "%.0fM", m)
    }

    fileprivate func startNavigation(to place: Place, from: LatLon, rerouted: Bool = false) {
        Task { @MainActor in
            var route = await GeoServices.walkingRoute(from: from, to: place)
            if route == nil, let d = scene.data {
                // Offline: route on the loaded street graph and synthesize the turns.
                scene.setWaypoint(d.projection.toLocal(place.location), label: place.name)
                route = scene.localNavRoute()
                route?.destinationName = place.name
            }
            guard let r = route else { navError("I couldn't find a walking route to \(place.name)."); return }
            scene.setNavRoute(r)
            let nav = Navigator(route: r)
            navigator = nav
            destination = place
            sfx.play(.route)
            updateTargetCard()
            updateNavBanner()
            if rerouted {
                voice.speak("New route. \(r.steps.count > 1 ? r.steps[1].instruction : "")", interrupt: true)
            } else {
                for e in nav.start() { handleNav(e) }
            }
        }
    }

    fileprivate func navUpdate(_ pos: LatLon) {
        guard let nav = navigator else { return }
        for e in nav.update(pos) {
            if e == .offRoute {
                if let dest = destination, Date().timeIntervalSince(lastReroute) > 15 {
                    lastReroute = Date()
                    voice.speak("Recalculating.", interrupt: true)
                    startNavigation(to: dest, from: pos, rerouted: true)
                }
                continue
            }
            handleNav(e)
            if case .arrived = e { navigator = nil }
        }
        updateNavBanner()
    }

    fileprivate func handleNav(_ e: NavEvent) {
        switch e {
        case .announce(let text, let urgent):
            if urgent { sfx.play(.turn, volume: 0.7) }
            voice.speak(text, interrupt: urgent)
        case .arrived(let text):
            sfx.play(.arrive)
            voice.speak(text, interrupt: true)
            showEcho(text)
        case .offRoute: break
        }
    }

    fileprivate func navError(_ message: String) {
        sfx.play(.error)
        showEcho(message)
        voice.speak(message, interrupt: true)
    }

    fileprivate func stopNavigationSilently() {
        navigator = nil
        destination = nil
        updateNavBanner()
    }

    @objc fileprivate func stopNavigationTapped() {
        clearWaypoint()
        voice.speak("Navigation ended.", interrupt: true)
    }

    fileprivate func updateNavBanner() {
        guard let n = navigator, let step = n.currentStep else { navBanner.isHidden = true; return }
        navBanner.isHidden = false
        navArrow.text = Instructions.arrow(step.modifier, type: step.type)
        navDistance.text = n.distanceToNext.isNaN ? "—" : fmtDistance(n.distanceToNext)
        navInstruction.text = step.instruction.uppercased()
        navRemaining.text = "\(n.route.destinationName.uppercased()) · \(fmtDistance(n.remaining)) · \(max(1, Int(n.remaining / 1.4 / 60))) MIN"
    }

    // MARK: Settings

    @objc fileprivate func openSettings() {
        let vc = SettingsViewController(settings: settings, echo: echo, floorRadius: scene.floorRadius, primary: UIColor(hex: theme.ui.primary))
        vc.onSave = { [weak self] radius in
            guard let self else { return }
            self.scene.locked { self.scene.floorRadius = radius }
            self.scene.rebuildPathMesh()
            self.applyVoiceSettings()
            if self.wasAnchored { self.sfx.startHum() }
            self.sfx.play(.select)
            self.toast("SETTINGS SAVED · \(self.settings.provider.label.uppercased()) · \(self.echo.resolvedModel())")
        }
        vc.modalPresentationStyle = .formSheet
        present(vc, animated: true)
    }
}
