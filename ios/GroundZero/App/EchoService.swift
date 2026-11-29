import Foundation
import Security
import GroundZeroCore

/// API keys in the iOS Keychain (this device only).
enum Keychain {
    static func get(_ account: String) -> String {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "groundzero",
                                kSecAttrAccount as String: account, kSecReturnData as String: true, kSecMatchLimit as String: kSecMatchLimitOne]
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return "" }
        return String(decoding: d, as: UTF8.self)
    }

    static func set(_ account: String, _ value: String) {
        let base: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "groundzero",
                                   kSecAttrAccount as String: account]
        SecItemDelete(base as CFDictionary)
        guard !value.isEmpty else { return }
        var add = base
        add[kSecValueData as String] = Data(value.utf8)
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(add as CFDictionary, nil)
    }
}

final class AppSettings {
    private let d = UserDefaults.standard

    var provider: AiProvider {
        get { AiProvider(rawValue: d.string(forKey: "ai.provider") ?? "") ?? .anthropic }
        set { d.set(newValue.rawValue, forKey: "ai.provider") }
    }
    func apiKey(_ p: AiProvider) -> String { Keychain.get("key.\(p.rawValue)") }
    func setApiKey(_ p: AiProvider, _ k: String) { Keychain.set("key.\(p.rawValue)", k.trimmingCharacters(in: .whitespacesAndNewlines)) }
    func model(_ p: AiProvider) -> String { d.string(forKey: "model.\(p.rawValue)") ?? "auto" }
    func setModel(_ p: AiProvider, _ m: String) { d.set(m, forKey: "model.\(p.rawValue)") }

    func cachedModels(_ p: AiProvider) -> [ModelInfo] {
        (d.array(forKey: "models.\(p.rawValue)") as? [[String: Any]] ?? []).compactMap { o in
            guard let id = o["id"] as? String else { return nil }
            return ModelInfo(id: id, displayName: o["name"] as? String ?? id, created: o["created"] as? Double ?? 0)
        }
    }
    func storeModels(_ p: AiProvider, _ models: [ModelInfo]) {
        d.set(models.map { ["id": $0.id, "name": $0.displayName, "created": $0.created] }, forKey: "models.\(p.rawValue)")
        d.set(Date().timeIntervalSince1970, forKey: "models.\(p.rawValue).at")
    }
    func modelsAge(_ p: AiProvider) -> TimeInterval { Date().timeIntervalSince1970 - d.double(forKey: "models.\(p.rawValue).at") }

    private func bool(_ k: String, _ def: Bool) -> Bool { d.object(forKey: k) == nil ? def : d.bool(forKey: k) }
    var voiceEnabled: Bool { get { bool("voice", true) } set { d.set(newValue, forKey: "voice") } }
    var premiumVoice: Bool { get { bool("voice.premium", false) } set { d.set(newValue, forKey: "voice.premium") } }
    var soundsEnabled: Bool { get { bool("sfx", true) } set { d.set(newValue, forKey: "sfx") } }
    var humEnabled: Bool { get { bool("sfx.hum", true) } set { d.set(newValue, forKey: "sfx.hum") } }
    var cityMode: Bool { get { bool("render.city", false) } set { d.set(newValue, forKey: "render.city") } }
}

/// ECHO: conversation state, model updater and live map context (mirrors the Android Echo).
final class EchoService {
    let settings: AppSettings
    private var history: [ChatMessage] = []

    init(settings: AppSettings) { self.settings = settings }

    var isConfigured: Bool { !settings.apiKey(settings.provider).isEmpty }

    @discardableResult
    func refreshModels(_ p: AiProvider? = nil, force: Bool = false) async throws -> [ModelInfo] {
        let p = p ?? settings.provider
        let key = settings.apiKey(p)
        guard !key.isEmpty else { return settings.cachedModels(p) }
        if !force, settings.modelsAge(p) < 24 * 3600, !settings.cachedModels(p).isEmpty { return settings.cachedModels(p) }
        let models = try await Backends.make(p, apiKey: key).listModels()
        if !models.isEmpty { settings.storeModels(p, models) }
        return models
    }

    func resolvedModel(_ p: AiProvider? = nil) -> String {
        let p = p ?? settings.provider
        let chosen = settings.model(p)
        return chosen == "auto" ? ModelCatalog.pickDefault(p, settings.cachedModels(p)) : chosen
    }

    func ask(_ text: String, context: String, imageJpegBase64: String? = nil) async throws -> AssistantReply {
        let p = settings.provider
        let backend = Backends.make(p, apiKey: settings.apiKey(p))
        _ = try? await refreshModels(p)
        var model = resolvedModel(p)
        if imageJpegBase64 != nil { model = ModelCatalog.visionModel(p, selected: model, models: settings.cachedModels(p)) }
        history.append(ChatMessage(role: "user", text: "\(context)\n\n\(text)", imageJpegBase64: imageJpegBase64))
        do {
            let raw = try await backend.chat(model: model, system: AssistantProtocol.systemPrompt, messages: AssistantProtocol.trimHistory(history))
            history[history.count - 1] = ChatMessage(role: "user", text: text, imageJpegBase64: imageJpegBase64)
            history.append(ChatMessage(role: "assistant", text: raw.trimmingCharacters(in: .whitespacesAndNewlines)))
            if history.count > 24 { history.removeFirst(history.count - 24) }
            return AssistantProtocol.parseReply(raw)
        } catch {
            history.removeLast()
            throw error
        }
    }

    func premiumSpeech() -> ((String) async throws -> Data)? {
        let key = settings.apiKey(.openai)
        guard settings.premiumVoice, !key.isEmpty else { return nil }
        let backend = OpenAIBackend(apiKey: key)
        return { text in try await backend.speech(text) }
    }

    static func buildContext(scene: MapScene, navigator: Navigator?) -> String {
        scene.locked {
            guard let d = scene.data else { return "[CONTEXT]\nNo map data loaded yet.\n[/CONTEXT]" }
            let ll = d.projection.toLatLon(scene.player)
            let heading = (scene.playerHeading * 180 / .pi + 360).truncatingRemainder(dividingBy: 360)
            var s = "[CONTEXT]\n"
            s += String(format: "Position: %.5f, %.5f (±%.0f m). Heading: %.0f° (%@).\n", ll.lat, ll.lon,
                        scene.playerAccuracy.isNaN ? 10 : scene.playerAccuracy, heading, Angles.compassName(heading))
            let f = DateFormatter(); f.dateFormat = "EEE HH:mm"
            s += "Local time: \(f.string(from: Date())). Map source: \(d.source).\n"
            if let n = navigator {
                s += String(format: "Navigation: to %@, %.0f m remaining", n.route.destinationName, n.remaining)
                if let step = n.currentStep, !n.distanceToNext.isNaN { s += String(format: "; next: %@ in %.0f m", step.instruction, n.distanceToNext) }
                s += ".\n"
            } else if scene.waypoint != nil {
                s += "Waypoint: \(scene.waypointLabel ?? "marker").\n"
            }
            if let b = scene.selectedBuilding {
                s += "Selected: \(scene.describe(b)) (\(b.kind), \(b.levels.map { "\($0) floors, " } ?? "")\(Int(b.height)) m tall).\n"
            }
            let p = scene.player
            func dir(_ dx: Double, _ dy: Double) -> String {
                let bearing = (atan2(dx, dy) * 180 / .pi + 360).truncatingRemainder(dividingBy: 360)
                let rel = (bearing - heading + 540).truncatingRemainder(dividingBy: 360) - 180
                let side = abs(rel) < 30 ? "ahead" : abs(rel) > 150 ? "behind" : rel > 0 ? "on the right" : "on the left"
                return "\(Angles.compassName(bearing)), \(side)"
            }
            let named = d.buildings.compactMap { b -> (Building, Double)? in
                guard b.name != nil else { return nil }
                let dist = b.centroid.distance(to: p)
                return dist < 600 ? (b, dist) : nil
            }.sorted { $0.1 < $1.1 }.prefix(12)
            if !named.isEmpty {
                s += "Nearby places:\n"
                for (b, dist) in named {
                    s += String(format: "- %@ (%@%@) %.0f m %@\n", b.name!, b.kind, b.levels.map { ", \($0) floors" } ?? "", dist,
                                dir(b.centroid.x - p.x, b.centroid.y - p.y))
                }
            }
            var streets: [String: Double] = [:]
            for r in d.roads {
                guard let n = r.name, r.points.count > 1 else { continue }
                for i in 1..<r.points.count {
                    let dist = Picker.closestOnSegment(p, r.points[i - 1], r.points[i]).distance(to: p)
                    if dist < 250, dist < streets[n] ?? .greatestFiniteMagnitude { streets[n] = dist }
                }
            }
            if !streets.isEmpty {
                s += "Streets: " + streets.sorted { $0.value < $1.value }.prefix(8).map { "\($0.key) \(Int($0.value)) m" }.joined(separator: "; ") + ".\n"
            }
            return s + "[/CONTEXT]"
        }
    }
}
