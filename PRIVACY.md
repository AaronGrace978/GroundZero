# GroundZero Privacy Policy

_Last updated: 2026-11-29_

GroundZero is an augmented-reality map app. This policy explains what data the app uses, where it goes, and what stays on your device.

## Data the app uses

| Data | Why | Where it goes |
|---|---|---|
| **Location (GPS)** | To load the buildings and streets around you, place you on the map, and guide navigation. | Your approximate position (rounded to about 100 m) is sent to the map-data service (OpenStreetMap Overpass, or the operator's own server) to download nearby map data. Search and routing requests include the coordinates needed for that request. |
| **Camera** | To show the AR view and anchor the map on the floor. | Processed on your device by ARCore/ARKit. Camera frames are **not** uploaded, except when you tap **SCAN** (below). |
| **SCAN photos** | When you tap SCAN, one picture of the current view is sent to the AI provider you configured so ECHO can describe it. | The AI provider you selected (Anthropic, OpenAI or Ollama Cloud). Not stored by GroundZero. |
| **Microphone / speech** | When you tap ASK ECHO, your question is transcribed. | Android: your device's speech recognition service. iOS: Apple Speech recognition. The text of your question is then sent to your AI provider. |
| **Questions to ECHO** | To answer you. | Your AI provider receives your question plus a context block: approximate position, heading, local time, nearby place and street names, and active route. |
| **Search queries** | To find destinations. | The search service (OpenStreetMap Nominatim, or the operator's own server). |
| **API keys** | To call your AI provider. | Stored encrypted on your device (Android Keystore / iOS Keychain) and sent only to that provider. |

## What we don't do

- GroundZero has no account system, analytics, advertising SDKs or tracking.
- The app does not sell or share your data. Requests go directly from your device to the services listed above.
- Map data, settings and cached map tiles stay on your device.

## Third-party services

Their own privacy policies apply when the app contacts them:
- OpenStreetMap services (Overpass, Nominatim) and the OSRM routing server at routing.openstreetmap.de.
- Your chosen AI provider: Anthropic, OpenAI or Ollama.
- Google Play Services (ARCore, location) on Android; Apple ARKit, Core Location and Speech on iOS.

## Your choices

- Deny location to use the demo city, and deny camera to use the 3D preview.
- Leave the AI key empty to disable ECHO entirely.
- Uninstalling the app deletes all local data, including stored keys.

## Contact

Questions about this policy: open an issue at https://github.com/AaronGrace978/GroundZero/issues.
