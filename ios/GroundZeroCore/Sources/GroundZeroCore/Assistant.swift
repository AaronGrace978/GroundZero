import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public enum AiProvider: String, CaseIterable, Sendable {
    case anthropic, openai, ollama
    public var label: String {
        switch self { case .anthropic: return "Anthropic Claude"; case .openai: return "OpenAI"; case .ollama: return "Ollama Cloud" }
    }
}

public struct ModelInfo: Sendable, Equatable {
    public let id: String
    public let displayName: String
    public let created: Double
    public init(id: String, displayName: String, created: Double) { self.id = id; self.displayName = displayName; self.created = created }
}

public struct ChatMessage: Sendable {
    public var role: String
    public var text: String
    public var imageJpegBase64: String?
    public init(role: String, text: String, imageJpegBase64: String? = nil) { self.role = role; self.text = text; self.imageJpegBase64 = imageJpegBase64 }
}

public struct AiError: Error, LocalizedError {
    public let message: String
    public init(_ m: String) { message = m }
    public var errorDescription: String? { message }
}

public protocol ChatBackend: Sendable {
    var provider: AiProvider { get }
    func listModels() async throws -> [ModelInfo]
    func chat(model: String, system: String, messages: [ChatMessage]) async throws -> String
}

public enum ModelCatalog {
    public static func fallback(_ p: AiProvider) -> String {
        switch p { case .anthropic: return "claude-opus-5-5"; case .openai: return "gpt-5"; case .ollama: return "gpt-oss:120b" }
    }

    public static func isOpenAIChatModel(_ id: String) -> Bool {
        let l = id.lowercased()
        let isFamily = l.hasPrefix("gpt-") || l.hasPrefix("chatgpt-") || (l.first == "o" && l.dropFirst().first?.isNumber == true)
        guard isFamily else { return false }
        return !["audio", "realtime", "tts", "transcribe", "image", "search", "instruct", "embedding", "codex", "moderation", "dall-e", "whisper"]
            .contains { l.contains($0) }
    }

    public static func parseOpenAI(_ data: Data) -> [ModelInfo] {
        guard let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let arr = root["data"] as? [[String: Any]] else { return [] }
        return arr.compactMap { o in
            guard let id = o["id"] as? String, isOpenAIChatModel(id) else { return nil }
            return ModelInfo(id: id, displayName: id, created: OsmParser.num(o["created"]) ?? 0)
        }.sorted { $0.created > $1.created }
    }

    public static func parseOllama(_ data: Data) -> [ModelInfo] {
        guard let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let arr = root["models"] as? [[String: Any]] else { return [] }
        return arr.compactMap { o in
            guard let name = (o["name"] as? String) ?? (o["model"] as? String) else { return nil }
            return ModelInfo(id: name, displayName: name, created: parseDate(o["modified_at"] as? String))
        }.sorted { $0.created > $1.created }
    }

    public static func parseAnthropic(_ data: Data) -> [ModelInfo] {
        guard let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let arr = root["data"] as? [[String: Any]] else { return [] }
        return arr.compactMap { o in
            guard let id = o["id"] as? String else { return nil }
            return ModelInfo(id: id, displayName: o["display_name"] as? String ?? id, created: parseDate(o["created_at"] as? String))
        }.sorted { $0.created > $1.created }
    }

    static func parseDate(_ s: String?) -> Double {
        guard var s else { return 0 }
        // Trim fractional seconds beyond what ISO8601DateFormatter accepts.
        if let dot = s.firstIndex(of: "."), let tz = s[dot...].firstIndex(where: { $0 == "Z" || $0 == "+" || $0 == "-" }) {
            s = String(s[..<dot]) + String(s[tz...])
        }
        return ISO8601DateFormatter().date(from: s)?.timeIntervalSince1970 ?? 0
    }

    /// "Auto" model: newest flagship (Anthropic: newest Opus; OpenAI: newest non-mini; Ollama: newest).
    public static func pickDefault(_ p: AiProvider, _ models: [ModelInfo]) -> String {
        let sorted = models.sorted { $0.created > $1.created }
        let pick: ModelInfo?
        switch p {
        case .anthropic: pick = sorted.first { $0.id.contains("opus") } ?? sorted.first
        case .openai: pick = sorted.first { !$0.id.contains("mini") && !$0.id.contains("nano") } ?? sorted.first
        case .ollama: pick = sorted.first
        }
        return pick?.id ?? fallback(p)
    }

    public static func visionModel(_ p: AiProvider, selected: String, models: [ModelInfo]) -> String {
        guard p == .ollama else { return selected }
        let hints = ["vl", "vision", "llava", "gemma3", "llama4", "mistral-small3", "minicpm-v"]
        if hints.contains(where: { selected.lowercased().contains($0) }) { return selected }
        return models.sorted { $0.created > $1.created }.first { m in hints.contains { m.id.lowercased().contains($0) } }?.id ?? selected
    }
}

public enum AssistantAction: Equatable, Sendable {
    case navigate(String)
    case stopNavigation
    case zoom(zoomIn: Bool)
    case recenter
    case renderMode(city: Bool)
}

public struct AssistantReply: Sendable {
    public let say: String
    public let action: AssistantAction?
}

public enum AssistantProtocol {
    public static let name = "ECHO"

    public static let systemPrompt = """
You are \(AssistantProtocol.name), the navigation AI inside GroundZero, an augmented-reality app that projects a
holographic 3D map of the user's real surroundings onto the floor. You speak through a calm, warm,
quietly confident voice: unhurried, precise, reassuring, a little wry. You help the user find their
way, understand what is around them, and react to photos they take with the camera.

Every user turn starts with a [CONTEXT] block with live data: GPS position, heading, local time,
active navigation, nearby named buildings and streets with distance and compass direction. Treat it
as ground truth; never invent buildings or streets that aren't in it unless you are clearly reasoning
about a photo. If the user asks something the context can't answer, say so briefly.

Your reply is spoken aloud, so:
- Keep "say" to 1-3 short sentences, natural speech, no markdown, no lists, no emoji, no URLs.
- Use metres and compass directions or left/right relative to the user's heading.

Reply with exactly one JSON object and nothing else:
{"say": "<what you say>", "action": <action or null>}
Actions:
{"type": "navigate", "query": "<place to search for, e.g. 'nearest coffee shop' or 'Central Station'>"}
{"type": "stop_navigation"}
{"type": "zoom", "direction": "in" | "out"}
{"type": "recenter"}
{"type": "render_mode", "mode": "city" | "hologram"}
Use "navigate" whenever the user wants to go somewhere or asks for directions; the app searches
for the place and starts turn-by-turn guidance, so just confirm briefly in "say".
"""

    public static func parseReply(_ raw: String) -> AssistantReply {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let s = text.firstIndex(of: "{"), let e = text.lastIndex(of: "}"), s < e,
           let o = (try? JSONSerialization.jsonObject(with: Data(text[s...e].utf8))) as? [String: Any] {
            let say = o["say"] as? String ?? ""
            let action = (o["action"] as? [String: Any]).flatMap(parseAction)
            if !say.isEmpty || action != nil { return AssistantReply(say: say, action: action) }
        }
        let cleaned = text.replacingOccurrences(of: "[*_#`]", with: "", options: .regularExpression)
        return AssistantReply(say: cleaned, action: nil)
    }

    static func parseAction(_ o: [String: Any]) -> AssistantAction? {
        switch o["type"] as? String {
        case "navigate": return (o["query"] as? String).flatMap { $0.isEmpty ? nil : .navigate($0) }
        case "stop_navigation": return .stopNavigation
        case "zoom": return .zoom(zoomIn: (o["direction"] as? String) != "out")
        case "recenter": return .recenter
        case "render_mode": return .renderMode(city: (o["mode"] as? String) == "city")
        default: return nil
        }
    }

    public static func trimHistory(_ history: [ChatMessage], max maxMessages: Int = 12) -> [ChatMessage] {
        var tail = Array(history.suffix(maxMessages))
        while let f = tail.first, f.role != "user" { tail.removeFirst() }
        return tail.enumerated().map { i, m in
            guard m.imageJpegBase64 != nil, i != tail.count - 1 else { return m }
            return ChatMessage(role: m.role, text: m.text + " [photo]")
        }
    }
}

// MARK: - HTTP

enum HTTP {
    static var userAgent = "GroundZero-AR/1.0 (iOS)"

    static func send(_ url: URL, method: String = "GET", json: Any? = nil, headers: [String: String] = [:],
                     timeout: TimeInterval = 90) async throws -> (Int, Data) {
        var req = URLRequest(url: url, timeoutInterval: timeout)
        req.httpMethod = method
        req.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        if let json {
            req.httpBody = try JSONSerialization.data(withJSONObject: json)
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (data, resp) = try await URLSession.shared.data(for: req)
        return ((resp as? HTTPURLResponse)?.statusCode ?? 0, data)
    }

    static func requireOK(_ r: (Int, Data), _ who: String) throws -> Data {
        switch r.0 {
        case 200...299: return r.1
        case 401, 403: throw AiError("\(who) rejected the API key")
        case 429: throw AiError("\(who) rate limit reached, try again shortly")
        default: throw AiError("\(who) error \(r.0): \(String(decoding: r.1.prefix(200), as: UTF8.self))")
        }
    }
}

public enum Backends {
    public static func make(_ p: AiProvider, apiKey: String) -> ChatBackend {
        switch p {
        case .anthropic: return AnthropicBackend(apiKey: apiKey)
        case .openai: return OpenAIBackend(apiKey: apiKey)
        case .ollama: return OllamaBackend(apiKey: apiKey)
        }
    }
}

/// Claude Messages API over raw HTTP (Swift has no official Anthropic SDK).
public struct AnthropicBackend: ChatBackend {
    public let provider = AiProvider.anthropic
    let apiKey: String
    var base = URL(string: "https://api.anthropic.com/v1")!
    public init(apiKey: String, base: URL? = nil) { self.apiKey = apiKey; if let base { self.base = base } }

    var headers: [String: String] { ["x-api-key": apiKey, "anthropic-version": "2026-10-21"] }

    public func listModels() async throws -> [ModelInfo] {
        let data = try HTTP.requireOK(try await HTTP.send(base.appendingPathComponent("models").appending100(), headers: headers), "Anthropic")
        return ModelCatalog.parseAnthropic(data)
    }

    public func requestBody(model: String, system: String, messages: [ChatMessage]) -> [String: Any] {
        var body: [String: Any] = [
            "model": model,
            "max_tokens": 16000,
            "system": system,
            // Spoken one-to-three-sentence replies: low effort keeps the voice responsive.
            "output_config": ["effort": "low"],
            "messages": messages.map { m -> [String: Any] in
                var content: [[String: Any]] = []
                if let img = m.imageJpegBase64 {
                    content.append(["type": "image", "source": ["type": "base64", "media_type": "image/jpeg", "data": img]])
                }
                content.append(["type": "text", "text": m.text])
                return ["role": m.role == "assistant" ? "assistant" : "user", "content": content]
            },
        ]
        if Self.supportsServerFallback(model) { body["fallbacks"] = "default" }
        return body
    }

    static func supportsServerFallback(_ model: String) -> Bool {
        ["claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5", "claude-fable-5-2", "claude-fable-5-1"].contains(model)
    }

    public func chat(model: String, system: String, messages: [ChatMessage]) async throws -> String {
        var h = headers
        // Server-side refusal fallback: a declined request is re-run on a fallback model in the same call.
        if Self.supportsServerFallback(model) { h["anthropic-beta"] = "server-side-fallback-2026-07-01" }
        let data = try HTTP.requireOK(try await HTTP.send(base.appendingPathComponent("messages"), method: "POST",
                                                          json: requestBody(model: model, system: system, messages: messages), headers: h), "Anthropic")
        return Self.parseResponse(data)
    }

    public static func parseResponse(_ data: Data) -> String {
        guard let o = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return "" }
        if o["stop_reason"] as? String == "refusal" { return #"{"say": "I can't help with that one.", "action": null}"# }
        let blocks = o["content"] as? [[String: Any]] ?? []
        return blocks.filter { $0["type"] as? String == "text" }.compactMap { $0["text"] as? String }.joined(separator: "\n")
    }
}

private extension URL {
    func appending100() -> URL {
        var c = URLComponents(url: self, resolvingAgainstBaseURL: false)!
        c.queryItems = [URLQueryItem(name: "limit", value: "100")]
        return c.url!
    }
}

public struct OpenAIBackend: ChatBackend {
    public let provider = AiProvider.openai
    let apiKey: String
    var base = URL(string: "https://api.openai.com/v1")!
    public init(apiKey: String, base: URL? = nil) { self.apiKey = apiKey; if let base { self.base = base } }
    var headers: [String: String] { ["Authorization": "Bearer \(apiKey)"] }

    public func listModels() async throws -> [ModelInfo] {
        ModelCatalog.parseOpenAI(try HTTP.requireOK(try await HTTP.send(base.appendingPathComponent("models"), headers: headers), "OpenAI"))
    }

    public func chat(model: String, system: String, messages: [ChatMessage]) async throws -> String {
        var msgs: [[String: Any]] = [["role": "system", "content": system]]
        for m in messages {
            if let img = m.imageJpegBase64 {
                msgs.append(["role": m.role, "content": [["type": "text", "text": m.text],
                                                           ["type": "image_url", "image_url": ["url": "data:image/jpeg;base64,\(img)"]]]])
            } else {
                msgs.append(["role": m.role, "content": m.text])
            }
        }
        let body: [String: Any] = ["model": model, "max_completion_tokens": 2000, "messages": msgs]
        let data = try HTTP.requireOK(try await HTTP.send(base.appendingPathComponent("chat/completions"), method: "POST", json: body, headers: headers), "OpenAI")
        guard let o = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let choice = (o["choices"] as? [[String: Any]])?.first,
              let msg = choice["message"] as? [String: Any] else { throw AiError("OpenAI returned no choices") }
        return msg["content"] as? String ?? ""
    }

    /// Premium neural voice: MP3 bytes.
    public func speech(_ text: String, voice: String = "shimmer") async throws -> Data {
        let body: [String: Any] = [
            "model": "gpt-4o-mini-tts", "voice": voice, "input": text, "response_format": "mp3",
            "instructions": "Calm, warm, softly confident female AI companion. Unhurried pace, gentle and clear, like a trusted guide.",
        ]
        return try HTTP.requireOK(try await HTTP.send(base.appendingPathComponent("audio/speech"), method: "POST", json: body, headers: headers, timeout: 60), "OpenAI voice")
    }
}

public struct OllamaBackend: ChatBackend {
    public let provider = AiProvider.ollama
    let apiKey: String
    var base = URL(string: "https://ollama.com")!
    public init(apiKey: String, base: URL? = nil) { self.apiKey = apiKey; if let base { self.base = base } }
    var headers: [String: String] { ["Authorization": "Bearer \(apiKey)"] }

    public func listModels() async throws -> [ModelInfo] {
        ModelCatalog.parseOllama(try HTTP.requireOK(try await HTTP.send(base.appendingPathComponent("api/tags"), headers: headers), "Ollama"))
    }

    public func chat(model: String, system: String, messages: [ChatMessage]) async throws -> String {
        var msgs: [[String: Any]] = [["role": "system", "content": system]]
        for m in messages {
            var o: [String: Any] = ["role": m.role, "content": m.text]
            if let img = m.imageJpegBase64 { o["images"] = [img] }
            msgs.append(o)
        }
        let body: [String: Any] = ["model": model, "stream": false, "messages": msgs]
        let data = try HTTP.requireOK(try await HTTP.send(base.appendingPathComponent("api/chat"), method: "POST", json: body, headers: headers), "Ollama")
        guard let o = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let msg = o["message"] as? [String: Any], let content = msg["content"] as? String else { throw AiError("Ollama returned no message") }
        return content
    }
}

public enum GeoServices {
    private static var lastSearch = Date.distantPast

    public static func search(_ query: String, near: LatLon?) async throws -> [Place] {
        // Public Nominatim allows at most one request per second.
        if Geocoder.baseURL.contains("nominatim.openstreetmap.org") {
            let wait = 1.1 - Date().timeIntervalSince(lastSearch)
            if wait > 0 { try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000)) }
            lastSearch = Date()
        }
        let r = try await HTTP.send(Geocoder.searchURL(query, near: near), timeout: 20)
        guard r.0 == 200 else { throw AiError("Search failed (\(r.0))") }
        return Geocoder.rankByDistance(Geocoder.parse(r.1), from: near)
    }

    public static func walkingRoute(from: LatLon, to place: Place) async -> NavRoute? {
        guard let r = try? await HTTP.send(OsrmDirections.url(from: from, to: place.location), timeout: 20), r.0 == 200 else { return nil }
        return OsrmDirections.parse(r.1, destinationName: place.name)
    }

    public static func setUserAgent(_ ua: String) { HTTP.userAgent = ua }

    /// Applies optional server overrides (empty strings keep the public OpenStreetMap services).
    public static func configure(nominatim: String?, osrm: String?, overpass: String?) {
        if let n = nominatim, !n.isEmpty { Geocoder.baseURL = n }
        if let o = osrm, !o.isEmpty { OsrmDirections.baseURL = o }
        if let p = overpass, !p.isEmpty {
            OverpassQuery.endpoints = p.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        }
    }
}
