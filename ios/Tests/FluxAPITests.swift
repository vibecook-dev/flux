import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import FluxCore

func decodeSample<T: Decodable>(_ json: String) throws -> T {
    let decoder = JSONDecoder()
    decoder.keyDecodingStrategy = .convertFromSnakeCase
    return try decoder.decode(T.self, from: Data(json.utf8))
}

func sampleItem(_ id: Int = 1, kind: String = "movie", title: String = "Title",
                available: Bool = true, fields: String = "") throws -> MediaItem {
    try decodeSample("""
        {"id":\(id),"kind":"\(kind)","title":"\(title)","available":\(available),
         "badges":[],"added_at":0\(fields)}
        """)
}

final class FluxAPITests: XCTestCase {
    func testCanonicalOwnerLinkAndIPv6() throws {
        let link = try ServerAddress("  HTTPS://Cinema.Local:443/own#a_-123\n")
        XCTAssertEqual(link.baseURL.absoluteString, "https://cinema.local")
        XCTAssertEqual(link.token, "a_-123")
        let local = try ServerAddress("http://[::1]:8096/")
        XCTAssertEqual(local.baseURL.absoluteString, "http://[::1]:8096")
        XCTAssertNil(local.token)
        XCTAssertEqual(try ServerAddress("http://example.com:80"), try ServerAddress("http://example.com/"))
    }

    func testRejectsAmbiguousAddressesAndMalformedLinks() {
        for address in ["", "cinema.local", "ftp://a", "http://", "https://a b", "https://a\\b",
                        "https://user:pass@a", "http://a:0", "http://a:65536", "http://a/foo",
                        "http://a?key=x", "https://a/#fragment", "http://a/own", "http://a/own#",
                        "http://a/own?token=x", "http://a/own#a+b", "http://a/own#abc%2F"] {
            XCTAssertThrowsError(try ServerAddress(address), address)
        }
    }

    func testResourceURLsStayOnServerAndReplaceWidth() throws {
        let api = FluxAPI(baseURL: try ServerAddress("https://cinema.local").baseURL)
        let art = try api.resourceURL("/poster?v=1&w=100", width: 480)
        XCTAssertEqual(art.absoluteString, "https://cinema.local/poster?v=1&w=480")
        for path in ["", "//other/a", "https://other/a", "https://cinema.local:8443/b",
                     "http://cinema.local/b", "https://user@cinema.local", "/x#y", "/\\other/a", "file:///a"] {
            XCTAssertThrowsError(try api.resourceURL(path), path)
        }
    }

    func testOriginChangesNeverCarryCredentials() throws {
        let original = try ServerAddress("https://cinema.local")
        let server = SavedServer(origin: original.baseURL, key: "device")
        let same = ConnectionPlan(target: original, saved: server, pending: nil)
        XCTAssertEqual(same.key, "device")
        XCTAssertFalse(same.requiresConfirmation)
        for address in ["http://cinema.local", "https://cinema.local:8443", "https://other.local"] {
            let target = try ServerAddress(address)
            let plan = ConnectionPlan(target: target, saved: server, pending: nil)
            XCTAssertNil(plan.key)
            XCTAssertEqual(plan.displacedOrigins, [original.baseURL])
            XCTAssertTrue(plan.requiresConfirmation)
            let guest = SavedServer(origin: original.baseURL, key: nil)
            XCTAssertFalse(ConnectionPlan(target: target, saved: guest, pending: nil).requiresConfirmation)
        }
    }

    func testPendingKeyIsBoundToItsOrigin() throws {
        let target = try ServerAddress("https://cinema.local/own#one-time")
        let pending = SavedServer(origin: target.baseURL, key: "fresh")
        let old = SavedServer(origin: target.baseURL, key: "old")
        let retry = ConnectionPlan(target: target, saved: old, pending: pending)
        XCTAssertEqual(retry.key, "fresh")
        XCTAssertTrue(retry.requiresConfirmation)
        let other = ConnectionPlan(target: try ServerAddress("https://other.local"), saved: old, pending: pending)
        XCTAssertNil(other.key)
        XCTAssertEqual(other.displacedOrigins, [target.baseURL])
        let persisted = String(decoding: try JSONEncoder().encode(pending), as: UTF8.self)
        XCTAssertFalse(persisted.contains("one-time"))
    }

    func testOwnerLinkIsOnlyClaimedWhenAnonymous() throws {
        let plan = ConnectionPlan(target: try ServerAddress("https://host/own#secret"), saved: nil, pending: nil)
        func server(_ role: String?) -> ServerInfo {
            let you = role.map { ServerIdentity(loginName: "t", displayName: "Test", role: $0) }
            return ServerInfo(name: "Flux", version: "1", path: "", you: you, tailnetName: nil,
                              httpsUrl: nil, metadata: MetadataInfo(source: "local"))
        }
        XCTAssertEqual(plan.claimToken(for: server(nil)), "secret")
        for role in ["owner", "admin", "viewer", "guest", "kid"] {
            XCTAssertNil(plan.claimToken(for: server(role)))
        }
    }

    func testServerGoldenSamples() throws {
        struct Fixture: Decodable {
            struct Samples: Decodable {
                let server: ServerInfo
                let library: Library
                let home: Home
                let page: ItemPage
                let folder: FolderPage
                let detail: MediaItem
                enum CodingKeys: String, CodingKey {
                    case server = "ServerInfo", library = "Library", home = "Home"
                    case page = "PageItemSummary", folder = "FolderPage", detail = "ItemDetail"
                }
            }
            let samples: Samples
        }
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        let file = root.appendingPathComponent("web/src/api/__golden__/golden.json")
        let fixture: Fixture = try decodeSample(String(contentsOf: file, encoding: .utf8))
        let samples = fixture.samples
        XCTAssertEqual(samples.server.you?.role, "owner")
        XCTAssertEqual(samples.library.itemCount, 10)
        XCTAssertEqual(samples.home.continueWatching.first?.progress?.positionMs, 1000)
        XCTAssertEqual(samples.page.items.first?.assets, [])
        XCTAssertEqual(samples.folder.folders.first?.itemCount, 4)
        XCTAssertEqual(samples.detail.assets.first?.probe?.tracks.first?.isDefault, true)
        XCTAssertEqual(samples.detail.assets.first?.subtitleFiles.first?.track, 1048580)
    }

    func testRequestsAuthQueryEncodingEmptyResponseAndErrors() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [TestTransport.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        let link = try ServerAddress("https://server.test/own#one-time")
        let guest = FluxAPI(baseURL: link.baseURL, session: session)
        do {
            _ = try await guest.claim(token: "invalid+", name: "Device")
            XCTFail("Expected to reject the malformed link")
        } catch FluxError.invalidAddress {}
        let key = try await guest.claim(token: try XCTUnwrap(link.token), name: "Device")
        let api = FluxAPI(baseURL: link.baseURL, deviceKey: key, session: session)
        _ = try await api.search("A+B & C")
        _ = try await api.items(libraryID: 7, cursor: "a&+é #")
        try await api.markWatched(42, watched: true)
        do {
            _ = try await api.item(42)
            XCTFail("Expected HTTP 404")
        } catch FluxError.http(let status, let message) {
            XCTAssertEqual(status, 404)
            XCTAssertEqual(message, "No such item")
        }
    }
}

private final class TestTransport: URLProtocol {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}
    override func startLoading() {
        let url = request.url!
        XCTAssertNil(url.fragment)
        XCTAssertFalse(url.absoluteString.contains("one-time"))
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Flux-Request"), "1")
        let claim = url.path == "/api/v1/owner/claim"
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Flux-Device"), claim ? nil : "key")
        let status: Int
        let body: String
        switch (request.httpMethod, url.path) {
        case ("POST", "/api/v1/owner/claim"):
            (status, body) = (200, #"{"key":"key"}"#)
        case ("GET", "/api/v1/search"):
            XCTAssertEqual(url.query, "q=A%2BB%20%26%20C")
            (status, body) = (200, "[]")
        case ("GET", "/api/v1/libraries/7/items"):
            XCTAssertTrue(url.query?.contains("cursor=a%26%2B%C3%A9%20%23") == true)
            (status, body) = (200, #"{"items":[],"next":null,"total":0}"#)
        case ("POST", "/api/v1/items/42/watched"):
            (status, body) = (204, "")
        case ("GET", "/api/v1/items/42"):
            (status, body) = (404, "No such item\n")
        default:
            XCTFail("Unexpected request to \(url)")
            (status, body) = (500, "")
        }
        let mime = status == 404 ? "text/plain" : "application/json"
        let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: nil,
                                       headerFields: ["Content-Type": mime])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
}
