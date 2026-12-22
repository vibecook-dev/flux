import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

enum FluxError: LocalizedError {
    case invalidAddress
    case invalidResource
    case invalidResponse
    case http(status: Int, message: String)

    var errorDescription: String? {
        switch self {
        case .invalidAddress:
            return "Enter the full http:// or https:// server address, or paste an owner link."
        case .invalidResource:
            return "The requested address is outside this Flux server."
        case .invalidResponse:
            return "This server sent an unexpected response. Check the address and Flux version."
        case .http(421, _):
            return "Flux doesn't recognize that host. Use the server's network address or Tailscale name."
        case .http(let status, let message):
            return message.isEmpty ? "Flux returned HTTP \(status)." : message
        }
    }
}

struct FluxAPI: Sendable {
    let baseURL: URL
    private let deviceKey: String?
    private let session: URLSession

    init(baseURL: URL, deviceKey: String? = nil, session: URLSession = FluxAPI.sharedSession) {
        self.baseURL = baseURL
        self.deviceKey = deviceKey
        self.session = session
    }

    // Claim responses and credentials must never reach a disk cache.
    private static let sharedSession: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForRequest = 30
        return URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
    }()

    func server() async throws -> ServerInfo { try await get("/api/v1/server") }
    func home() async throws -> Home { try await get("/api/v1/home") }
    func libraries() async throws -> [Library] { try await get("/api/v1/libraries") }

    func items(libraryID: Int64, sort: String = "title", filter: String? = nil, cursor: String? = nil) async throws -> ItemPage {
        try await get("/api/v1/libraries/\(libraryID)/items", query: [
            ("sort", sort), ("filter", filter), ("cursor", cursor), ("limit", "60")
        ])
    }

    func folders(libraryID: Int64, folder: String = "", sort: String = "title", cursor: String? = nil) async throws -> FolderPage {
        try await get("/api/v1/libraries/\(libraryID)/folders", query: [
            ("folder", folder), ("sort", sort), ("cursor", cursor), ("limit", "60")
        ])
    }

    func search(_ query: String) async throws -> [MediaItem] {
        try await get("/api/v1/search", query: [("q", query)])
    }

    func item(_ id: Int64) async throws -> MediaItem { try await get("/api/v1/items/\(id)") }

    func children(_ id: Int64) async throws -> [MediaItem] {
        try await get("/api/v1/items/\(id)/children")
    }

    func markWatched(_ id: Int64, watched: Bool) async throws {
        try await postEmpty("/api/v1/items/\(id)/watched", body: ["watched": watched])
    }

    func claim(token: String, name: String) async throws -> String {
        struct Claim: Decodable { let key: String }
        guard ServerAddress.isToken(token) else { throw FluxError.invalidAddress }
        let result: Claim = try await post("/api/v1/owner/claim", body: ["token": token, "name": name])
        guard ServerAddress.isToken(result.key) else { throw FluxError.invalidResponse }
        return result.key
    }

    func resourceURL(_ path: String, width: Int? = nil) throws -> URL {
        guard !path.isEmpty, !path.hasPrefix("//"), !path.contains("\\"),
              let url = URL(string: path, relativeTo: baseURL)?.absoluteURL,
              let scheme = url.scheme?.lowercased(), ["http", "https"].contains(scheme),
              scheme == baseURL.scheme?.lowercased(),
              let host = url.host, !host.isEmpty, host.lowercased() == baseURL.host?.lowercased(),
              url.port == baseURL.port, url.user == nil, url.password == nil, url.fragment == nil,
              var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            throw FluxError.invalidResource
        }
        guard let width else { return url }
        var items = parts.queryItems?.filter { $0.name != "w" } ?? []
        items.append(URLQueryItem(name: "w", value: String(width)))
        parts.queryItems = items
        guard let resized = parts.url else { throw FluxError.invalidResource }
        return resized
    }

    private func get<Response: Decodable>(_ path: String, query: [(String, String?)] = []) async throws -> Response {
        try await decode(makeRequest(path, query: query))
    }

    func post<Body: Encodable, Response: Decodable>(_ path: String, body: Body) async throws -> Response {
        try await decode(makeRequest(path, body: encode(body)))
    }

    func postEmpty<Body: Encodable>(_ path: String, body: Body) async throws {
        _ = try await data(for: makeRequest(path, body: encode(body)))
    }

    private func encode(_ body: some Encodable) throws -> Data {
        let encoder = JSONEncoder()
        encoder.keyEncodingStrategy = .convertToSnakeCase
        return try encoder.encode(body)
    }

    private func decode<Response: Decodable>(_ request: URLRequest) async throws -> Response {
        let data = try await data(for: request)
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        do { return try decoder.decode(Response.self, from: data) }
        catch is DecodingError { throw FluxError.invalidResponse }
    }

    private func makeRequest(_ path: String, query: [(String, String?)] = [], body: Data? = nil) throws -> URLRequest {
        var url = try resourceURL(path)
        if !query.isEmpty {
            guard var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
                throw FluxError.invalidResource
            }
            parts.queryItems = query.compactMap { key, value in
                guard let value, !value.isEmpty else { return nil }
                return URLQueryItem(name: key, value: value)
            }
            // The server uses form decoding, so a literal plus must be escaped.
            parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
            guard let encoded = parts.url else { throw FluxError.invalidResource }
            url = encoded
        }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("1", forHTTPHeaderField: "X-Flux-Request")
        request.setValue(deviceKey, forHTTPHeaderField: "X-Flux-Device")
        if let body {
            request.httpMethod = "POST"
            request.httpBody = body
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        return request
    }

    private func data(for request: URLRequest) async throws -> Data {
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw FluxError.invalidResponse }
        guard (200..<300).contains(http.statusCode) else {
            let message = http.mimeType == "text/plain"
                ? String(decoding: data.prefix(400), as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
                : ""
            throw FluxError.http(status: http.statusCode, message: message)
        }
        return data
    }
}

// A 307 or 308 can replay both a device header and a one-time claim body.
private final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }
}
