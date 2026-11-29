# Changelog

## 0.3.0
- Original theme names: **Ember**, **Glacier**, **Crimson**; removed third-party game trademarks from the app and docs.
- Map servers are swappable at build time (search, routing, map data) so commercial builds can use a paid or self-hosted provider; see "Commercial builds" in the README.
- Respects the public Nominatim usage policy (at most one search per second).
- Privacy policy (`PRIVACY.md`), linked from Settings on both platforms.

## 0.2.1
- Android: the HUD now respects the status bar and the back/home navigation bar (Android 15 forces edge-to-edge), so the bottom buttons are no longer hidden under or crowded by the system navigation.
- Settings moved to a large ⚙ button in the top-right corner (Android and iOS); RE-DEPLOY is now a full-size button.
- Android back button: closes the ECHO card, then ends navigation, then clears the waypoint, before leaving the app.
- Release workflow: `[release]` commits only publish from the default branch.

## 0.2.0
- **Search & directions**: find places (OpenStreetMap Nominatim) and get walking routes (OSRM) on the hologram, with a turn-by-turn banner, spoken cues, auto-reroute and an offline fallback on the local street graph.
- **ECHO navigation AI**: voice, typed or photo questions; it knows your live map context and can start navigation, zoom, recenter and switch views. Supports Anthropic Claude, OpenAI and Ollama Cloud, with a daily model updater ("Auto" = newest flagship). Keys are stored in the Android Keystore / iOS Keychain.
- **Voice**: calm system TTS (premium/enhanced voices preferred) or an optional OpenAI neural voice.
- **Sound design**: synthesized effects for every interaction, plus an ambient hum that ducks under speech.
- **CITY render mode**: an opaque, sun-lit miniature city with window grids, night lights, roads, parks with trees and animated water, lit by the real sun position.
- Settings screen: provider, key, model picker, voice/sound toggles, projection radius.

## 0.1.0
- First release: ARCore/ARKit ground-plane hologram of OpenStreetMap buildings and roads, wireframe/Fresnel/radial-fade shaders, tap-to-waypoint with A* street routing, compass and VPS heading, Division-style HUD, 3D preview mode, demo city.
