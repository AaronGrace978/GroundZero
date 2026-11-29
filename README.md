# GroundZero

**A holographic AR ground map of your real surroundings.** Point your phone at the floor and
GroundZero projects a miniature, world-locked 3D map of the streets and buildings around you
onto it: a glowing orange wireframe with Fresnel edge glow that fades out at a 1.5 m radius,
in the style of a tactical video-game ground map. Tap any building or street to drop a
floating holographic pin and get an animated route there along real streets.

| Hologram | City · day | City · night |
|---|---|---|
| ![Hologram](docs/images/hologram-preview.png) | ![City day](docs/images/city-day.png) | ![City night](docs/images/city-night.png) |

*Rendered by the app's real shaders (`tools/preview`). CITY mode lights the diorama with the real sun position for your time and place; at night the windows come on.*

| | Android | iOS |
|---|---|---|
| Stack | Kotlin · ARCore 1.57 · OpenGL ES 3 | Swift · ARKit · Metal (in SceneKit's render loop) |
| Minimum | Android 7.0 (API 24), ARCore-supported device for AR | iOS 16, A9+ for AR |
| Map data | OpenStreetMap (Overpass API), cached offline | same |

Devices without AR support get a **3D preview mode** (orbit the hologram with a finger).
Without GPS or network, the app falls back to a procedural **demo city**.

## What's new in 0.2

- **⌕ Go to**: search any place, address or category (OpenStreetMap Nominatim) and get **walking directions** (OSRM) drawn on the hologram, with a **turn-by-turn banner and spoken guidance**. It reroutes automatically when you go off-route, and falls back to the offline street graph when there's no network.
- **ECHO, your navigation AI**: a calm, warm voice companion. Tap **◉ ASK ECHO** and talk (long-press to type). ECHO sees your live context (position, heading, nearby named buildings and streets, active route) and can **start navigation, zoom, recenter or switch view** for you.
- **◎ Scan**: snap the camera view (with the hologram) and ECHO reacts to what it sees.
- **Bring your own AI**: Anthropic Claude (official SDK on Android), OpenAI, or Ollama Cloud. The **model updater** refreshes each provider's model list daily, and "Auto" always uses the newest flagship (newest Claude Opus, newest non-mini GPT, newest Ollama model). Keys are stored encrypted (Android Keystore / iOS Keychain).
- **Voice**: system TTS tuned calm (premium/enhanced voices preferred), or an optional **neural voice** through your OpenAI key.
- **Sound design**: original synthesized effects (boot, ground scan, deploy, select, waypoint, route, turn chime, arrival, AI listen/think/reply, shutter) plus an ambient hologram hum that ducks under the voice.
- **CITY render mode**: a fully rendered, sun-lit miniature city. It has facades with window grids, concrete roofs, asphalt streets, parks with trees and animated water. Lighting follows the **real-time sun**, and lit windows glow at night.

## Features

- Horizontal plane detection with a placement reticle; the map is pinned to an AR anchor, so you can walk around it
- Live OSM buildings (real heights from `height` / `building:levels`), roads by class, water and parks, centred on your GPS position and following you as you walk
- North-aligned map: ARKit true-north world alignment on iOS; compass + ARCore fusion on Android, with optional ARCore Geospatial (VPS) heading
- Hologram shader: anti-aliased glowing feature edges, Fresnel rim, radial clip and fade, scanlines, flicker, scan pulse, radar sweep and compass bezel
- Tap to select a building (it highlights cyan) or a street; A\* walking route with flowing chevrons; distance, bearing and ETA readout
- Pinch to zoom (40 m–1.2 km map radius, loads more data as needed); two-finger twist to trim the heading
- Tactical HUD: compass tape with target marker, range gauge, corner brackets, three colour themes (Ember, Glacier, Crimson)

## Download

Releases are published under [Releases](../../releases):

- `GroundZero-<ver>-android.apk`: enable "Install unknown apps" and open it. Release APKs are
  debug-key signed unless a release keystore is configured (see below).
- `GroundZero-<ver>-ios-unsigned.ipa`: unsigned. Sideload with AltStore / Sideloadly (they re-sign
  with your Apple ID), or build from source in Xcode with your own team.

## Build from source

### Android
```bash
cd android
./gradlew :core:test :app:assembleDebug
```
The APK is written to `android/app/build/outputs/apk/debug/`. Open the `android/` folder in Android Studio to run it on a device.

Optional `android/local.properties` or environment variables:
```
ARCORE_API_KEY=...          # enables ARCore Geospatial (VPS) heading/position
GZ_KEYSTORE_PATH=...        # release signing
GZ_KEYSTORE_PASSWORD=...
GZ_KEY_ALIAS=...
GZ_KEY_PASSWORD=...
```

### iOS (macOS + Xcode 16)
```bash
brew install xcodegen
cd ios && xcodegen generate && open GroundZero.xcodeproj
```
Select your team under *Signing & Capabilities* and run on a device. The core logic has its own tests:
```bash
cd ios/GroundZeroCore && swift test
```

### Visual check of the shaders (no device needed)
```bash
cd android && GZ_DUMP_DIR=/tmp/gz ./gradlew :core:test --rerun-tasks
node tools/preview/render.js /tmp/gz preview.png
```

## CI and releases

`.github/workflows/build.yml` runs on every push:

1. Android: unit tests, then a release APK.
2. iOS: `swift test` for the core, then an XcodeGen project build for device (unsigned `.ipa`).
3. Release: runs on a `v*` tag push, on a manual *Run workflow*, or when the head commit message contains `[release]`. It publishes both files to a GitHub Release tagged `v$(cat VERSION)`.

Optional repository secrets: `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`,
`ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`, `ARCORE_API_KEY`. App Store / TestFlight distribution
additionally needs an Apple distribution certificate and provisioning profile (not wired up yet).

## Using it

1. Grant camera and location permissions.
2. Sweep the phone slowly over the floor until the reticle appears, then **tap to deploy**.
3. **Pinch** to change the range, **twist** with two fingers if north looks off, and **tap** a building or street to set a waypoint.
4. **⌕ GO TO** searches for a destination and starts turn-by-turn guidance. **◉ ASK ECHO** talks to the AI (long-press to type), and **◎ SCAN** sends ECHO what the camera sees.
5. Buttons: **CENTER** follows you again and resets the twist; **CLEAR** ends navigation or removes the waypoint; **CITY/HOLO** switches render mode; **THEME** changes the colours; **3D/AR** switches mode; **⟲ RE-DEPLOY** places the map again; the **⚙** button (top right) holds the AI provider, key, model, voice, sound and projection size. On Android, **Back** closes ECHO, then ends navigation, then clears the waypoint, before exiting.

### Setting up ECHO
Tap **⚙** (top right), choose a provider, paste your API key and tap **⟳ REFRESH MODEL LIST**. Leave the model on **Auto** to always use the newest model. To use the premium neural voice, add an OpenAI key, even if ECHO itself runs on Claude or Ollama.

## Commercial builds

The default build uses free public services whose usage policies don't allow heavy commercial traffic:
OpenStreetMap Overpass (map data), Nominatim (search) and routing.openstreetmap.de (walking routes).
Before selling the app, point it at a paid or self-hosted provider. Nothing else needs to change.

| Setting | Android (gradle property / env) | iOS (build setting) |
|---|---|---|
| Search (Nominatim-compatible) | `GZ_NOMINATIM_URL` | `GZ_NOMINATIM_URL` |
| Walking routes (OSRM-compatible, up to `/route/v1/<profile>`) | `GZ_OSRM_URL` | `GZ_OSRM_URL` |
| Map data (Overpass, comma-separated) | `GZ_OVERPASS_URLS` | `GZ_OVERPASS_URLS` |

Also needed for the stores: a privacy policy (see [`PRIVACY.md`](PRIVACY.md)), a stable Android release keystore
(`ANDROID_KEYSTORE_*` secrets) and Apple signing.

## Architecture

See **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)** for the system design, coordinate frames,
SDK list and the step-by-step plan from "camera feed" to "building block on the floor".

## Credits

Map data © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors, available under the ODbL.
Search by [Nominatim](https://nominatim.org/) and walking routes by [OSRM](https://project-osrm.org/) / routing.openstreetmap.de (public instances; please keep usage fair).
Sound effects are synthesized from scratch by `tools/sfx/generate.py`.
GroundZero is an independent project with original artwork, sounds and code.
