# GroundZero — System Architecture

GroundZero projects a world-locked, miniature holographic map of your real surroundings
onto the floor at your feet: buildings, streets, water and parks, rendered as a glowing
orange/cyan wireframe that dissolves at the edge of a 1.5 m disc. Tap a building or street
to drop a floating pin and get an animated walking route from your position.

![Hologram preview](images/hologram-preview.png)

*Real shaders + demo-city meshes rendered by `tools/preview` (WebGL2 / headless Chromium).*

## 1. Technology decisions

| Requirement | Choice | Why |
|---|---|---|
| Platform / engine | **Native**: Kotlin + ARCore + OpenGL ES 3 (Android); Swift + ARKit + Metal (iOS) | Full shader control (wireframe, Fresnel, radial clip) with no engine licence, small APKs (~2 MB), and CI builds without Unity licensing. The geometry core is shared *by design*: the same algorithms and vertex layout on both platforms, each with its own unit tests. |
| Plane tracking | ARCore `Plane` hit-tests / ARKit raycasts on horizontal planes, map pinned to an `Anchor` / `ARAnchor` | Stays world-locked while you walk around it. |
| Heading / north alignment | ARKit: `worldAlignment = .gravityAndHeading`. ARCore: magnetometer (rotation-vector + declination) fused into AR yaw with a circular low-pass; **ARCore Geospatial (VPS)** heading used automatically when an API key is provided. Two-finger twist trims manually. | ARCore's world frame has arbitrary yaw; the compass-to-AR offset is estimated continuously, and VPS gives ~1-5° heading where Street View coverage exists. |
| Geospatial data | **OpenStreetMap via Overpass API** (buildings with `height` / `building:levels`, highways, water, parks), with mirror fallback and a 7-day on-disk cache | Free, global, keyless, *vector* data. Clean extrusions give the tactical-hologram look far better than wireframing photogrammetry. Google Photorealistic 3D Tiles is a planned optional provider (see roadmap). |
| Visuals | Custom shaders: barycentric anti-aliased wireframe + halo, Fresnel rim, radial distance fade (`smoothstep(0.8R, R)` + discard), scanlines, flicker, expanding pulse ring, radar sweep, compass bezel | All additive with no depth writes: order-independent transparency, cheap on mobile. |
| Waypoints & routing | CPU ray picking (Möller–Trumbore against building triangles, then the ground plane, then nearest road), **A\*** over the OSM street graph, animated chevron ribbon | Routes follow real streets, not straight lines; falls back to direct when the graph is disconnected. |

## 2. High-level architecture

```
┌──────────────────────────── Device ────────────────────────────┐
│                                                                │
│  Sensors                    Data                               │
│  ┌──────────────┐           ┌────────────────────────────────┐ │
│  │ GPS (Fused / │──fix────▶│ MapRepository                  │ │
│  │ CoreLocation)│           │  Overpass QL ─▶ mirrors ─▶ cache│ │
│  │ Compass/VPS  │           │  OsmParser ─▶ MapData (ENU m)  │ │
│  └──────┬───────┘           └───────────────┬────────────────┘ │
│         │heading                            │                  │
│         ▼                                   ▼                  │
│  ┌──────────────────────────── MapScene (core) ──────────────┐ │
│  │ zoom/viewRadius · player (smoothed) · follow-centre       │ │
│  │ MeshBuilder: buildings / roads / areas / path / pin       │ │
│  │ RoadGraph (A*) · Picker (ray → building/road/ground)      │ │
│  └──────────────┬─────────────────────────────▲──────────────┘ │
│                 │ meshes + state              │ taps / pinch   │
│                 ▼                             │ / twist        │
│  ┌─────────────────────────────┐    ┌────────┴─────────────┐   │
│  │ AR layer                    │    │ UI / HUD             │   │
│  │ ARCore Session / ARKit      │    │ compass tape, range  │   │
│  │ plane hit → Anchor          │    │ gauge, target card,  │   │
│  │ camera view/proj matrices   │    │ buttons, hints       │   │
│  └──────────────┬──────────────┘    └──────────────────────┘   │
│                 ▼                                              │
│  ┌─────────────────────────────────────────────────────────┐   │
│  │ Hologram renderer (GLES 3 / Metal)                      │   │
│  │ camera bg → ground disc → areas → roads → buildings     │   │
│  │ → route → pin → player marker   (additive, no depth)    │   │
│  └─────────────────────────────────────────────────────────┘   │
└────────────────────────────────────────────────────────────────┘
```

### Coordinate frames

* **WGS84** (lat/lon) → **local ENU metres** around a snapped origin (`LocalProjection`,
  equirectangular; < 0.1 % error at these ranges).
* **Map frame** (meshes): X = east, Y = up, Z = south. Identical to the AR convention once rotated.
* **Model matrix**: `T(anchor) · R_y(yaw) · S(s, s·exaggeration, s) · T(−centre)` where
  `s = floorRadius / viewRadius` (default 1.5 m ↔ 250 m, i.e. 1:166) and `centre` follows the
  player's GPS position, so the map slides under you as you walk.
* **Yaw** (Android): `yaw = α − h_ar`, where `α` is the camera's true-north azimuth (compass or VPS)
  and `h_ar` is the camera's heading in ARCore's world, smoothed on the circle. iOS gets `yaw = 0`
  from `.gravityAndHeading`. Both add the user's manual twist.

### Vertex format (both platforms)

`pos(3) · normal(3) · barycentric edge mask(3) · attr0 · attr1` = 11 floats, non-indexed.
The edge mask lets the fragment shader draw anti-aliased glowing lines on *feature edges only*.
Roof triangulation diagonals and wall-quad diagonals carry `1` in their component, so they
never light up. Vertical wall edges are drawn only at real corners (> 20° turn), so curved
buildings don't turn into a picket fence.

## 3. Repository layout

```
android/
  core/   Pure Kotlin/JVM library: Geo, Osm (Overpass + parser), Triangulator, MeshBuilder,
          RoadGraph (A*), Picker, DemoCity, MapRepository, MapScene  (+ JUnit tests)
  app/    ARCore + GLES app: MainActivity, render/{HoloRenderer, Shaders, BackgroundRenderer, Gl},
          sensors/{LocationTracker, CompassTracker}, ui/HudView
ios/
  GroundZeroCore/  Swift package mirroring android/core (+ XCTest; also runs on Linux)
  GroundZero/      UIKit app: MapViewController (ARSCNView / SCNView), Render/{Holo.metal,
                   HoloRenderer.swift}, LocationService, HudView
  project.yml      XcodeGen spec (the .xcodeproj is generated)
tools/preview/     Renders the real Android shaders with WebGL2 for visual regression checks
.github/workflows/build.yml   CI + releases
```

## 4. SDKs and packages

### Android
| Package | Version | Purpose |
|---|---|---|
| Android Gradle Plugin | 8.13.2 | build |
| Kotlin | 2.1.21 | language |
| `com.google.ar:core` | 1.57.0 | ARCore (planes, anchors, Geospatial API) |
| `com.google.android.gms:play-services-location` | 21.3.0 | fused GPS |
| `org.jetbrains.kotlinx:kotlinx-serialization-json` | 1.8.1 | Overpass JSON |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.9.0 | background loading |
| `androidx.appcompat` / `core-ktx` / `lifecycle-runtime-ktx` | 1.7.0 / 1.13.1 / 2.8.7 | app shell |
| OpenGL ES 3.0 | platform | rendering (`GL_OES_EGL_image_external_essl3` for the camera) |

compileSdk/targetSdk 35, minSdk 24, JDK 17.

### iOS
| Framework | Purpose |
|---|---|
| ARKit (`ARWorldTrackingConfiguration`, raycasts, `ARAnchor`) | plane tracking, true-north world alignment |
| SceneKit (`ARSCNView` / `SCNView`) | camera feed and render loop host |
| Metal | hologram pipelines injected via `renderer(_:didRenderScene:atTime:)` |
| CoreLocation | GPS + heading |
| `GroundZeroCore` (local Swift package) | shared geometry/data logic |

iOS 16+, Swift 5 mode, Xcode 16, XcodeGen to generate the project.

### Data services
* Overpass API (`overpass-api.de`, with `overpass.kumi.systems` and `maps.mail.ru` mirrors). No key.
  Please respect their [usage policy](https://wiki.openstreetmap.org/wiki/Overpass_API#Public_Overpass_API_instances).
* Optional: ARCore Geospatial API key (Google Cloud, "ARCore API" enabled) → `ARCORE_API_KEY`.

## 5. Step-by-step: from zero to a building on your floor

This is the path the codebase took. Each step is runnable on its own.

1. **Project skeleton.** Gradle multi-module (`core` JVM library + `app`), ARCore dependency,
   `CAMERA` + `ACCESS_FINE_LOCATION` permissions, `com.google.ar.core = optional` meta-data.
2. **Camera feed.** `Session` + `Config(planeFindingMode = HORIZONTAL)`, an external OES texture,
   a full-screen quad using `frame.transformCoordinates2d` (`BackgroundRenderer.kt`).
3. **Find the floor.** Each frame, hit-test the screen centre; keep the first
   `Plane.Type.HORIZONTAL_UPWARD_FACING` hit inside its polygon; draw a reticle there.
4. **Anchor.** On tap, `hit.createAnchor()`. Everything is now relative to `anchor.pose`.
5. **One building block.** `MeshBuilder.building()` extrudes a 10×10 m footprint to 20 m:
   4 walls (2 triangles each) plus an ear-clipped roof. Draw it with model matrix
   `T(anchor)·S(0.006)`: a ~6 cm × 12 cm block on your floor. *This is the first milestone.*
6. **Make it a hologram.** Swap the flat shader for `HOLO_FS`: barycentric glowing edges, Fresnel,
   additive blending with depth writes off, then the radial fade around the anchor.
7. **Real data.** `OverpassQuery.build(lat, lon, radius)` → `OsmParser.parse` → `MeshBuilder`
   for buildings, roads and areas → upload as VBOs.
8. **North-up.** Fuse the rotation-vector azimuth with the AR camera yaw (`HoloRenderer.arFrame`).
9. **Interaction.** Pinch changes `viewRadius`; tap → `screenRay` → `Picker.pick` → `MapScene.select`
   → `RoadGraph.route` → path ribbon + pin.
10. **HUD and polish.** Compass tape, range gauge, target card, themes, demo city fallback.
11. **iOS.** Same core in Swift, Metal port of the shaders, `.gravityAndHeading` instead of compass fusion.

## 6. Version 0.2 additions

```
            ┌──────────── ECHO (AI) ────────────┐
 voice ──▶ │ SpeechRecognizer / SFSpeech        │
 photo ──▶ │ GL/Metal frame grab ─▶ JPEG        │
           │ context = position, heading, route,│      Anthropic (Java SDK / REST)
           │   nearby named buildings, streets  │ ───▶ OpenAI (chat completions)
           │ system prompt + JSON reply contract│      Ollama Cloud (/api/chat)
           │ {"say": …, "action": navigate|…}   │
           └───────┬─────────────────┬──────────┘
                   │ say             │ action
                   ▼                 ▼
         TTS (system / neural)   NavController ─▶ Nominatim ─▶ OSRM foot ─▶ Navigator
                                         ▲                 (offline: A* + TurnGenerator)
                     GPS fixes ──────────┘   cues ─▶ voice + SFX + banner; off-route ─▶ reroute
```

* **Provider-neutral protocol** (`core/ai/Assistant.kt`, `GroundZeroCore/Assistant.swift`): one system prompt and a
  strict one-JSON-object reply (`say` + optional `action`). Works with any chat model; non-JSON replies are spoken as-is.
* **Model updater** (`ModelCatalog`): lists models from each provider (`GET /v1/models`, `GET /api/tags`), caches them
  for a day, and resolves "Auto" to the newest flagship. Anthropic falls back to `claude-opus-5-5` when no list exists.
* **Anthropic specifics**: Android uses the official `anthropic-java` SDK; iOS uses the documented REST shape. Requests
  use `output_config.effort = low` for snappy spoken replies, and opt into server-side refusal fallbacks
  (`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`) on models that support them.
* **CITY mode** (`CITY_FS` / `city_fragment`): the same meshes rendered opaque and depth-tested. Lighting is the sun
  vector from `Sun.position(lat, lon, now)` plus hemisphere ambient. Facade windows are procedural in mesh-local metres,
  and the disc edge is dithered (4×4 Bayer) so it dissolves like the hologram.
* **Audio**: `tools/sfx/generate.py` synthesizes every effect (additive/FM tones, filtered noise, simple reverb).

## 7. Roadmap

* **Google Photorealistic 3D Tiles** provider (3D Tiles traversal + Draco glTF + edge extraction) for
  cities where OSM heights are sparse (needs a Map Tiles API key).
* **Terrain**: Terrarium/Mapzen elevation tiles to displace the ground disc in hilly areas.
* **ARKit geo-tracking** (`ARGeoTrackingConfiguration`) where Apple supports it.
* Labels for street names and selected buildings (SDF text).
* Multi-user shared waypoints.
