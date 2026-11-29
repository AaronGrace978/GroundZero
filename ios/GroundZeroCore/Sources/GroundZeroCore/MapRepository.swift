import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Overpass fetch with mirror fallback and a 7-day disk cache.
public final class MapRepository: @unchecked Sendable {
    public enum FetchError: Error { case allEndpointsFailed(String) }

    private let cacheDir: URL?
    private let userAgent: String
    private let endpoints: [String]
    private let session: URLSession

    public init(cacheDir: URL?, userAgent: String = "GroundZero-AR/1.0", endpoints: [String] = OverpassQuery.endpoints) {
        self.cacheDir = cacheDir
        self.userAgent = userAgent
        self.endpoints = endpoints
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 60
        session = URLSession(configuration: cfg)
    }

    public func load(center: LatLon, radius: Int) async throws -> MapData {
        let snapped = LatLon((center.lat * 1000).rounded() / 1000, (center.lon * 1000).rounded() / 1000)
        let key = String(format: "osm_%.3f_%.3f_%d.json", snapped.lat, snapped.lon, radius)
        let file = cacheDir?.appendingPathComponent(key)
        if let f = file, let attrs = try? FileManager.default.attributesOfItem(atPath: f.path),
           let mod = attrs[.modificationDate] as? Date, Date().timeIntervalSince(mod) < 7 * 24 * 3600,
           let d = try? Data(contentsOf: f), let parsed = try? OsmParser.parse(d, origin: snapped, radius: Double(radius), source: "OpenStreetMap (cached)") {
            return parsed
        }
        let query = OverpassQuery.build(center: snapped, radius: radius)
        var lastError = "unknown"
        for ep in endpoints {
            do {
                guard let url = URL(string: ep) else { continue }
                var req = URLRequest(url: url)
                req.httpMethod = "POST"
                req.setValue(userAgent, forHTTPHeaderField: "User-Agent")
                req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
                let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-._*"))
                req.httpBody = ("data=" + (query.addingPercentEncoding(withAllowedCharacters: allowed) ?? "")).data(using: .utf8)
                let (data, resp) = try await session.data(for: req)
                guard (resp as? HTTPURLResponse)?.statusCode == 200 else {
                    lastError = "HTTP \((resp as? HTTPURLResponse)?.statusCode ?? -1)"
                    continue
                }
                let parsed = try OsmParser.parse(data, origin: snapped, radius: Double(radius))
                if let f = file {
                    try? FileManager.default.createDirectory(at: f.deletingLastPathComponent(), withIntermediateDirectories: true)
                    try? data.write(to: f)
                }
                return parsed
            } catch {
                lastError = "\(error)"
            }
        }
        if let f = file, let d = try? Data(contentsOf: f),
           let parsed = try? OsmParser.parse(d, origin: snapped, radius: Double(radius), source: "OpenStreetMap (offline cache)") {
            return parsed
        }
        throw FetchError.allEndpointsFailed(lastError)
    }
}
