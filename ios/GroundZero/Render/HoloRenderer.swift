import Foundation
import Metal
import QuartzCore
import SceneKit
import simd
import GroundZeroCore

/// Mirrors the layouts in Holo.metal.
struct FrameUniforms {
    var viewProj: simd_float4x4
    var camPos: SIMD4<Float>
    var anchor: SIMD4<Float>
    var color: SIMD4<Float>
    var accent: SIMD4<Float>
    var sunDir: SIMD4<Float> = SIMD4(0.3, 0.8, -0.5, 0)
    var radius: Float
    var time: Float
    var intensity: Float
    var daylight: Float = 1
}

struct DrawUniforms {
    var model: simd_float4x4
    var normalMat: simd_float4x4
    var layer: Int32
    var selected: Float
    var fill: Float
    var clip: Float
    var scale: Float
    var total: Float
    var pad0: Float = 0
    var pad1: Float = 0
}

struct DiscUniforms {
    var model: simd_float4x4
    var center: SIMD2<Float>
    var discRadius: Float
    var scale: Float
    var grid: Float
    var mode: Int32
    var pad0: Float = 0
    var pad1: Float = 0
}

/// Hologram palettes (same as Android).
enum HoloTheme: String, CaseIterable {
    case ember, glacier, crimson
    var label: String { ["EMBER", "GLACIER", "CRIMSON"][index] }
    var primary: SIMD3<Float> { [SIMD3<Float>(1, 0.5, 0.1), SIMD3<Float>(0.2, 0.8, 1), SIMD3<Float>(1, 0.16, 0.12)][index] }
    var accent: SIMD3<Float> { [SIMD3<Float>(0.2, 0.85, 1), SIMD3<Float>(1, 0.55, 0.12), SIMD3<Float>(1, 0.92, 0.85)][index] }
    var ui: UIColorPair {
        [UIColorPair(primary: 0xFF8C1A, accent: 0x36E2FF), UIColorPair(primary: 0x36E2FF, accent: 0xFF8C1A),
         UIColorPair(primary: 0xFF3B2F, accent: 0xFFEDE0)][index]
    }
    private var index: Int { HoloTheme.allCases.firstIndex(of: self)! }
    var next: HoloTheme { HoloTheme.allCases[(index + 1) % HoloTheme.allCases.count] }
}

struct UIColorPair { let primary: UInt32; let accent: UInt32 }

/// A GPU copy of a HoloMesh, refreshed when the scene's version changes.
final class GpuMesh {
    private(set) var buffer: MTLBuffer?
    private(set) var vertexCount = 0
    private var version = -1

    func sync(_ mesh: HoloMesh, version v: Int, device: MTLDevice) {
        guard v != version else { return }
        version = v
        vertexCount = mesh.vertexCount
        buffer = mesh.vertexCount > 0
            ? mesh.data.withUnsafeBytes { device.makeBuffer(bytes: $0.baseAddress!, length: $0.count, options: .storageModeShared) }
            : nil
    }
}

/// Per-frame camera/anchor inputs computed by the view controller.
struct HoloFrameInput {
    var viewProj: simd_float4x4
    var camPos: SIMD3<Float>
    /// Anchor (disc centre) in world space; nil = not deployed yet.
    var anchor: SIMD3<Float>?
    /// Map yaw in world space (radians, rotation about +Y).
    var yaw: Float
    /// Reticle position while placing.
    var reticle: SIMD3<Float>?
    /// CITY mode: opaque sun-lit diorama instead of the hologram.
    var city: Bool = false
    /// Sun direction in the map frame (X east, Y up, Z south) and daylight 0..1.
    var sunDirMap: SIMD3<Float> = SIMD3(0.3, 0.8, 0.5)
    var daylight: Float = 1
}

/// Draws the hologram with a custom Metal pass inside SceneKit's render loop.
final class HoloRenderer {
    let device: MTLDevice
    private var holoPipeline: MTLRenderPipelineState?
    private var pathPipeline: MTLRenderPipelineState?
    private var discPipeline: MTLRenderPipelineState?
    private var cityPipeline: MTLRenderPipelineState?
    private var discAlphaPipeline: MTLRenderPipelineState?
    private let trees = GpuMesh()
    private var pipelineFormat: MTLPixelFormat = .invalid
    private let buildings = GpuMesh(), roads = GpuMesh(), areas = GpuMesh(), path = GpuMesh()
    private let pin = GpuMesh(), marker = GpuMesh()
    private let start = CACurrentMediaTime()
    var theme: HoloTheme = .ember
    private(set) var lastError: String?

    init?(device: MTLDevice?) {
        guard let device else { return nil }
        self.device = device
        pin.sync(MeshBuilder.pin(), version: 1, device: device)
        marker.sync(MeshBuilder.userMarker(), version: 1, device: device)
    }

    private func buildPipelines(renderer: SCNSceneRenderer) {
        let fmt = renderer.colorPixelFormat
        guard fmt != pipelineFormat else { return }
        pipelineFormat = fmt
        guard let lib = device.makeDefaultLibrary() else { lastError = "No Metal library"; return }
        let vd = MTLVertexDescriptor()
        let offsets = [0, 12, 24, 36]
        let formats: [MTLVertexFormat] = [.float3, .float3, .float3, .float2]
        for i in 0..<4 {
            vd.attributes[i].format = formats[i]
            vd.attributes[i].offset = offsets[i]
            vd.attributes[i].bufferIndex = 0
        }
        vd.layouts[0].stride = HoloMesh.stride * 4

        func make(_ vs: String, _ fs: String, vertexDescriptor: MTLVertexDescriptor?, blend: Int = 1) -> MTLRenderPipelineState? {
            let d = MTLRenderPipelineDescriptor()
            d.vertexFunction = lib.makeFunction(name: vs)
            d.fragmentFunction = lib.makeFunction(name: fs)
            d.vertexDescriptor = vertexDescriptor
            d.colorAttachments[0].pixelFormat = fmt
            // blend: 0 = opaque, 1 = additive, 2 = alpha
            d.colorAttachments[0].isBlendingEnabled = blend != 0
            d.colorAttachments[0].rgbBlendOperation = .add
            d.colorAttachments[0].alphaBlendOperation = .add
            d.colorAttachments[0].sourceRGBBlendFactor = blend == 2 ? .sourceAlpha : .one
            d.colorAttachments[0].destinationRGBBlendFactor = blend == 2 ? .oneMinusSourceAlpha : .one
            d.colorAttachments[0].sourceAlphaBlendFactor = .zero
            d.colorAttachments[0].destinationAlphaBlendFactor = .one
            d.depthAttachmentPixelFormat = renderer.depthPixelFormat
            d.stencilAttachmentPixelFormat = renderer.stencilPixelFormat
            d.rasterSampleCount = 1
            do { return try device.makeRenderPipelineState(descriptor: d) } catch {
                lastError = "\(error)"; return nil
            }
        }
        holoPipeline = make("holo_vertex", "holo_fragment", vertexDescriptor: vd)
        pathPipeline = make("holo_vertex", "path_fragment", vertexDescriptor: vd)
        discPipeline = make("disc_vertex", "disc_fragment", vertexDescriptor: nil)
        cityPipeline = make("holo_vertex", "city_fragment", vertexDescriptor: vd, blend: 0)
        discAlphaPipeline = make("disc_vertex", "disc_fragment", vertexDescriptor: nil, blend: 2)
    }

    private lazy var noDepth: MTLDepthStencilState? = depthState(.always, write: false)
    private lazy var depthWrite: MTLDepthStencilState? = depthState(.lessEqual, write: true)
    private lazy var depthRead: MTLDepthStencilState? = depthState(.lessEqual, write: false)

    private func depthState(_ f: MTLCompareFunction, write: Bool) -> MTLDepthStencilState? {
        let d = MTLDepthStencilDescriptor()
        d.depthCompareFunction = f
        d.isDepthWriteEnabled = write
        return device.makeDepthStencilState(descriptor: d)
    }

    func draw(renderer: SCNSceneRenderer, scene: MapScene, input: HoloFrameInput) {
        guard let enc = renderer.currentRenderCommandEncoder else { return }
        buildPipelines(renderer: renderer)
        guard let holoPipeline, let pathPipeline, let discPipeline else { return }
        let time = Float(CACurrentMediaTime() - start)
        enc.pushDebugGroup("GroundZeroHologram")
        defer { enc.popDebugGroup() }
        if let noDepth { enc.setDepthStencilState(noDepth) }
        enc.setCullMode(.none)

        let radius = Float(scene.floorRadius)
        var frame = FrameUniforms(viewProj: input.viewProj, camPos: SIMD4(input.camPos, 1),
                                  anchor: SIMD4(input.anchor ?? input.reticle ?? .zero, 1),
                                  color: SIMD4(theme.primary, 1), accent: SIMD4(theme.accent, 1),
                                  radius: radius, time: time, intensity: 1)

        guard let anchor = input.anchor else {
            // Placement reticle only.
            guard let ret = input.reticle else { return }
            frame.radius = 0.18
            var disc = DiscUniforms(model: translation(ret), center: .zero, discRadius: 0.18, scale: 1, grid: 1, mode: 1)
            enc.setRenderPipelineState(discPipeline)
            enc.setVertexBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
            enc.setFragmentBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
            enc.setVertexBytes(&disc, length: MemoryLayout<DiscUniforms>.stride, index: 2)
            enc.setFragmentBytes(&disc, length: MemoryLayout<DiscUniforms>.stride, index: 2)
            enc.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
            return
        }

        // Snapshot scene state.
        let snap = scene.locked { () -> (Double, Double, Vec2, Vec2, Double, Vec2?, Float, Double) in
            buildings.sync(scene.buildingMesh, version: scene.geometryVersion, device: device)
            roads.sync(scene.roadMesh, version: scene.geometryVersion, device: device)
            areas.sync(scene.areaMesh, version: scene.geometryVersion, device: device)
            path.sync(scene.pathMesh, version: scene.pathVersion, device: device)
            trees.sync(scene.treeMesh, version: scene.geometryVersion, device: device)
            return (scene.scale, scene.heightExaggeration, scene.center, scene.player, scene.playerHeading,
                    scene.waypoint, scene.selectedFeatureId(), scene.route?.lengthMeters ?? 0)
        }
        let (sc, ex, cen, player, heading, wp, selected, total) = snap

        let base = translation(anchor) * rotationY(input.yaw)
        let normalMat = rotationY(input.yaw)
        let mapModel = base * scaling(Float(sc), Float(sc * ex), Float(sc)) * translation(SIMD3(Float(-cen.x), 0, Float(cen.y)))

        // 1. Disc
        let city = input.city && cityPipeline != nil && discAlphaPipeline != nil
        let sd = input.sunDirMap
        let c = cos(input.yaw), sn = sin(input.yaw)
        frame.sunDir = SIMD4(c * sd.x + sn * sd.z, sd.y, -sn * sd.x + c * sd.z, 0)
        frame.daylight = input.daylight
        var disc = DiscUniforms(model: base, center: SIMD2(Float(cen.x), Float(cen.y)), discRadius: radius,
                                scale: Float(sc), grid: gridSpacing(sc), mode: city ? 2 : 0)
        frame.intensity = 0.85
        enc.setRenderPipelineState(city ? discAlphaPipeline! : discPipeline)
        enc.setVertexBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
        enc.setFragmentBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
        enc.setVertexBytes(&disc, length: MemoryLayout<DiscUniforms>.stride, index: 2)
        enc.setFragmentBytes(&disc, length: MemoryLayout<DiscUniforms>.stride, index: 2)
        enc.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)

        // 2. Map layers
        frame.intensity = 1
        func drawMesh(_ m: GpuMesh, _ u: DrawUniforms) {
            guard let buf = m.buffer, m.vertexCount > 0 else { return }
            var u = u
            enc.setVertexBuffer(buf, offset: 0, index: 0)
            enc.setVertexBytes(&u, length: MemoryLayout<DrawUniforms>.stride, index: 2)
            enc.setFragmentBytes(&u, length: MemoryLayout<DrawUniforms>.stride, index: 2)
            enc.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: m.vertexCount)
        }
        let layer = { (l: Int32, fill: Float) in
            DrawUniforms(model: mapModel, normalMat: normalMat, layer: l, selected: selected, fill: fill, clip: 1, scale: Float(sc), total: Float(total))
        }
        if city, let cityPipeline {
            enc.setRenderPipelineState(cityPipeline)
            enc.setVertexBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
            enc.setFragmentBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
            drawMesh(areas, layer(2, 0))
            drawMesh(roads, layer(1, 0))
            if let depthWrite { enc.setDepthStencilState(depthWrite) }
            drawMesh(buildings, layer(0, 0))
            drawMesh(trees, layer(4, 0))
            // Route blends on top but hides behind buildings.
            if let depthRead { enc.setDepthStencilState(depthRead) }
            enc.setRenderPipelineState(holoPipeline)
        } else {
            enc.setRenderPipelineState(holoPipeline)
            enc.setVertexBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
            enc.setFragmentBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
            drawMesh(areas, layer(2, 0.10))
            drawMesh(roads, layer(1, 0.10))
            drawMesh(buildings, layer(0, 0.08))
        }

        // 3. Route
        if path.vertexCount > 0 {
            enc.setRenderPipelineState(pathPipeline)
            drawMesh(path, layer(0, 0))
            enc.setRenderPipelineState(holoPipeline)
        }

        // 4. Pin + player marker (always visible)
        if let noDepth { enc.setDepthStencilState(noDepth) }
        enc.setRenderPipelineState(holoPipeline)
        enc.setVertexBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
        enc.setFragmentBytes(&frame, length: MemoryLayout<FrameUniforms>.stride, index: 1)
        let k = radius / 1.5
        if let wp {
            let off = floorOffset(wp, cen, sc, radius * 0.93)
            let bob = 0.012 * sin(time * 2.2) * k
            let m = base * translation(SIMD3(off.x, bob, -off.y)) * rotationY(time * 50 * .pi / 180) * scaling(0.34 * k, 0.34 * k, 0.34 * k)
            drawMesh(pin, DrawUniforms(model: m, normalMat: normalMat, layer: 3, selected: -1, fill: 0, clip: 0, scale: 1, total: 0))
        }
        let off = floorOffset(player, cen, sc, radius * 0.97)
        let mm = base * translation(SIMD3(off.x, 0.004, -off.y)) * rotationY(Float(-heading)) * scaling(0.09 * k, 0.09 * k, 0.09 * k)
        var white = frame
        white.accent = SIMD4(1, 0.95, 0.9, 1)
        enc.setVertexBytes(&white, length: MemoryLayout<FrameUniforms>.stride, index: 1)
        enc.setFragmentBytes(&white, length: MemoryLayout<FrameUniforms>.stride, index: 1)
        drawMesh(marker, DrawUniforms(model: mm, normalMat: normalMat, layer: 3, selected: -1, fill: 0, clip: 0, scale: 1, total: 0))
    }

    private func floorOffset(_ p: Vec2, _ c: Vec2, _ sc: Double, _ maxR: Float) -> SIMD2<Float> {
        var o = SIMD2<Float>(Float((p.x - c.x) * sc), Float((p.y - c.y) * sc))
        let l = simd_length(o)
        if l > maxR { o *= maxR / l }
        return o
    }

    private func gridSpacing(_ sc: Double) -> Float {
        let options: [Float] = [5, 10, 20, 25, 50, 100, 200, 250, 500, 1000]
        return options.first { Double($0) * sc >= 0.09 } ?? 1000
    }
}

// MARK: - Matrix helpers (column-major, right-handed, same as android.opengl.Matrix)

func translation(_ t: SIMD3<Float>) -> simd_float4x4 {
    var m = matrix_identity_float4x4
    m.columns.3 = SIMD4(t, 1)
    return m
}

func scaling(_ x: Float, _ y: Float, _ z: Float) -> simd_float4x4 {
    simd_float4x4(diagonal: SIMD4(x, y, z, 1))
}

func rotationY(_ a: Float) -> simd_float4x4 {
    let c = cos(a), s = sin(a)
    return simd_float4x4(columns: (SIMD4(c, 0, -s, 0), SIMD4(0, 1, 0, 0), SIMD4(s, 0, c, 0), SIMD4(0, 0, 0, 1)))
}

func perspective(fovy: Float, aspect: Float, near: Float, far: Float) -> simd_float4x4 {
    // Metal clip space: z in [0, 1].
    let y = 1 / tan(fovy / 2), x = y / aspect, z = far / (near - far)
    return simd_float4x4(columns: (SIMD4(x, 0, 0, 0), SIMD4(0, y, 0, 0), SIMD4(0, 0, z, -1), SIMD4(0, 0, z * near, 0)))
}

func lookAt(eye: SIMD3<Float>, target: SIMD3<Float>, up: SIMD3<Float>) -> simd_float4x4 {
    let f = simd_normalize(target - eye)
    let s = simd_normalize(simd_cross(f, up))
    let u = simd_cross(s, f)
    return simd_float4x4(columns: (
        SIMD4(s.x, u.x, -f.x, 0), SIMD4(s.y, u.y, -f.y, 0), SIMD4(s.z, u.z, -f.z, 0),
        SIMD4(-simd_dot(s, eye), -simd_dot(u, eye), simd_dot(f, eye), 1)))
}
