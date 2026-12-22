import Foundation
import XCTest
@testable import FluxCore

final class ArtworkRequestsTests: XCTestCase {
    func testOneRequestPerSizeAndLastReaderCancels() throws {
        var requests = ArtworkRequests<Data>()
        let poster = try XCTUnwrap(URL(string: "https://media.local/art/7?w=320"))
        let backdrop = try XCTUnwrap(URL(string: "https://media.local/art/7?w=1280"))
        let first = UUID(), second = UUID(), third = UUID()
        var calls = 0
        func start() -> Task<Data, Error> {
            calls += 1
            return Task {
                try await Task.sleep(for: .seconds(10))
                return Data()
            }
        }
        let small = requests.join(poster, reader: first, start: start)
        let shared = requests.join(poster, reader: second, start: start)
        let large = requests.join(backdrop, reader: third, start: start)
        XCTAssertEqual(calls, 2)
        requests.leave(poster, reader: first)
        XCTAssertFalse(small.isCancelled)
        requests.leave(poster, reader: second)
        XCTAssertTrue(small.isCancelled)
        XCTAssertTrue(shared.isCancelled)
        XCTAssertFalse(large.isCancelled)
        requests.leave(backdrop, reader: third)
        XCTAssertTrue(large.isCancelled)
    }

    func testLateCancellationDoesNotCancelANewerRequest() throws {
        var requests = ArtworkRequests<Data>()
        let url = try XCTUnwrap(URL(string: "https://media.local/art/7?w=480"))
        let old = UUID(), new = UUID()
        _ = requests.join(url, reader: old) { Task { Data() } }
        requests.leave(url, reader: old)
        let replacement = requests.join(url, reader: new) { Task { Data() } }
        requests.leave(url, reader: old)
        XCTAssertFalse(replacement.isCancelled)
        requests.leave(url, reader: new)
    }
}
