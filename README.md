# GroundZero

**A holographic AR ground map of your real surroundings.** Point your phone at the floor and
GroundZero projects a miniature, world-locked 3D map of the streets and buildings around you
onto it: a glowing orange wireframe with Fresnel edge glow that fades out at a 1.5 m radius,
inspired by the diegetic ground map in *The Division*. Tap any building or street to drop a
floating holographic pin and get an animated route there along real streets.

![Hologram preview](docs/images/hologram-preview.png)

| | Android | iOS |
|---|---|---|
| Stack | Kotlin · ARCore 1.57 · OpenGL ES 3 | Swift · ARKit · Metal (in SceneKit's render loop) |
| Minimum | Android 7.0 (API 24), ARCore-supported device for AR | iOS 16, A9+ for AR |
| Map data | OpenStreetMap (Overpass API), cached offline | same |

Devices without AR support get a **3D preview mode** (orbit the hologram with a finger).
Without GPS or network, the app falls back to a procedural **demo city**.

## Features

- Horizontal plane detection with a placement reticle; the map is pinned to an AR anchor, so you can walk around it
- Live OSM buildings (real heights from `height` / `building:levels`), roads by class, water and parks, centred on your GPS position and following you as you walk
- North-aligned map: ARKit true-north world alignment on iOS; compass + ARCore fusion on Android, with optional ARCore Geospatial (VPS) heading
- Hologram shader: anti-aliased glowing feature edges, Fresnel rim, radial clip and fade, scanlines, flicker, scan pulse, radar sweep and compass bezel
- Tap to select a building (it highlights cyan) or a street; A\* walking route with flowing chevrons; distance, bearing and ETA readout
- Pinch to zoom (40 m–1.2 km map radius, loads more data as needed); two-finger twist to trim the heading
- Division-style HUD: compass tape with target marker, range gauge, corner brackets, three colour themes (SHD orange, ISAC cyan, Rogue red)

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
4. Buttons: **CENTER** follows you again and resets the twist; **CLEAR** removes the waypoint; **SIZE** sets the projection radius (0.5–1.5 m); **THEME** changes the colours; **3D/AR** switches mode; **⟲ RE-DEPLOY** places the map again.

## Architecture

See **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)** for the system design, coordinate frames,
SDK list and the step-by-step plan from "camera feed" to "building block on the floor".

## Credits

Map data © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors, available under the ODbL.
Visual style inspired by Ubisoft's *The Division*. GroundZero is an independent project and is not
affiliated with or endorsed by Ubisoft.
