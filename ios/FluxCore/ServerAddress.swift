import Foundation

/// The optional owner token only travels in a claim body. Store only the origin.
struct ServerAddress: Equatable, Sendable {
    let baseURL: URL
    let token: String?

    init(_ input: String) throws {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.rangeOfCharacter(from: .whitespacesAndNewlines) == nil, !text.contains("\\"),
              var parts = URLComponents(string: text),
              let scheme = parts.scheme?.lowercased(), ["https", "http"].contains(scheme),
              let host = parts.host?.lowercased(), !host.isEmpty,
              parts.user == nil, parts.password == nil, parts.query == nil,
              parts.rangeOfPort == nil || (1...65535).contains(parts.port ?? 0)
        else { throw FluxError.invalidAddress }
        switch parts.percentEncodedPath {
        case "", "/":
            guard parts.fragment == nil else { throw FluxError.invalidAddress }
            token = nil
        case "/own", "/own/":
            guard let value = parts.percentEncodedFragment, Self.isToken(value) else {
                throw FluxError.invalidAddress
            }
            token = value
        default: throw FluxError.invalidAddress
        }
        parts.scheme = scheme
        parts.host = host
        if parts.port == (scheme == "https" ? 443 : 80) { parts.port = nil }
        parts.fragment = nil
        parts.path = ""
        guard let origin = parts.url else { throw FluxError.invalidAddress }
        baseURL = origin
    }

    static func isToken(_ value: String) -> Bool {
        !value.isEmpty && value.allSatisfy {
            $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-" || $0 == "_")
        }
    }
}

struct SavedServer: Codable, Equatable, Sendable {
    let origin: URL
    let key: String?
}

/// Keep a consumed link's new device key in memory if Keychain is temporarily locked.
struct ConnectionPlan: Equatable, Sendable {
    let target: ServerAddress
    let saved: SavedServer?
    let pending: SavedServer?

    var key: String? {
        if pending?.origin == target.baseURL { return pending?.key }
        return saved?.origin == target.baseURL ? saved?.key : nil
    }

    var displacedOrigins: [URL] {
        var origins: [URL] = []
        for case let server? in [saved, pending] where server.key != nil && server.origin != target.baseURL {
            if !origins.contains(server.origin) { origins.append(server.origin) }
        }
        return origins
    }

    var requiresConfirmation: Bool { target.token != nil || !displacedOrigins.isEmpty }

    func claimToken(for info: ServerInfo) -> String? {
        info.you == nil ? target.token : nil
    }
}
