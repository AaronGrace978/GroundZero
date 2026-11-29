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
    private var theme: HoloTheme = HoloTheme(rawValue: UserDefaults.standard.string(forKey: "theme") ?? "") ?? .shd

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
        let input = HoloFrameInput(viewProj: viewProj, camPos: camPos, anchor: anchor, yaw: yaw, reticle: reticle)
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
        updateTargetCard()
    }

    // MARK: - Location & data

    private func onLocation(_ l: CLLocation) {
        guard !demoMode else { return }
        let ll = LatLon(l.coordinate.latitude, l.coordinate.longitude)
        coordsLabel.text = String(format: "%.5f\n%.5f\n±%.0fm", ll.lat, ll.lon, l.horizontalAccuracy)
        guard let d = scene.data else { loadData(ll); return }
        scene.updatePlayerLocation(ll, accuracy: l.horizontalAccuracy)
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
            return
        }
        guard let ray = screenRay(pt) else { return }
        let result: PickResult? = scene.locked {
            guard let d = scene.data else { return nil }
            return Picker.pick(ray: ray, data: d, buildingMesh: scene.buildingMesh, center: scene.center, maxRadius: scene.viewRadius)
        }
        if let result {
            scene.select(result)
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
        let top = UIStackView(arrangedSubviews: [titleStack, coordsLabel])
        top.alignment = .top

        let actions: [(String, Selector)] = [("CENTER", #selector(recenter)), ("CLEAR", #selector(clearWaypoint)),
                                             ("SIZE", #selector(cycleSize)), ("THEME", #selector(cycleTheme))]
        for (t, s) in actions {
            let b = UIButton(type: .system)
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

        let redeploy = UIButton(type: .system)
        redeploy.setTitle("⟲ RE-DEPLOY", for: .normal)
        redeploy.titleLabel?.font = .monospacedSystemFont(ofSize: 10, weight: .bold)
        redeploy.addTarget(self, action: #selector(redeployMap), for: .touchUpInside)
        buttons.append(redeploy)
        let footer = UIStackView(arrangedSubviews: [redeploy, UIView(), attribution])

        let bottom = UIStackView(arrangedSubviews: [targetCard, row, footer])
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
        scene.clearWaypoint()
        updateTargetCard()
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
