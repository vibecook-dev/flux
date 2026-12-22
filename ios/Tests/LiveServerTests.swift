import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import FluxCore

/// Run via Scripts/smoke-test.py. Never claim a link or write progress on a user's server.
final class LiveServerTests: XCTestCase {
    func testPairBrowseAndPlay() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let link = env["FLUX_SMOKE_LINK"] else {
            throw XCTSkip("Requires the disposable server from Scripts/smoke-test.py")
        }
        let address = try ServerAddress(link)
        guard address.baseURL.scheme == "http", address.baseURL.host == "127.0.0.1",
              let name = env["FLUX_SMOKE_NAME"], name.hasPrefix("smoke-"),
              UUID(uuidString: String(name.dropFirst(6))) != nil else {
            return XCTFail("Expected a loopback smoke-test server")
        }
        let guest = FluxAPI(baseURL: address.baseURL)
        let info = try await guest.server()
        guard info.name == name, info.you == nil else {
            return XCTFail("Refusing to change an unexpected server")
        }
        let token = try XCTUnwrap(address.token)
        let key = try await guest.claim(token: token, name: "Flux smoke test")
        let api = FluxAPI(baseURL: address.baseURL, deviceKey: key)
        let paired = try await api.server()
        XCTAssertEqual(paired.you?.role, "owner")
        XCTAssertEqual(paired.you?.displayName, "Flux smoke test")
        do {
            _ = try await guest.claim(token: token, name: "Duplicate")
            XCTFail("Already claimed links must expire")
        } catch FluxError.http(410, _) {}

        let libraries = try await waitForScan(api)
        let videos = try XCTUnwrap(libraries.first { $0.kind == "videos" })
        try await checkPages(api, videos.id)
        let films = try XCTUnwrap(libraries.first { $0.kind == "movies" })
        let page = try await api.items(libraryID: films.id)
        let summary = try XCTUnwrap(page.items.first)
        let movie = try await api.item(summary.id)
        XCTAssertEqual(movie.title, "Solstice")
        let results = try await api.search("Solstice")
        XCTAssertTrue(results.contains { $0.id == movie.id })
        try await checkPlayback(api, movie)
        let shows = try XCTUnwrap(libraries.first { $0.kind == "shows" })
        try await checkEpisode(api, shows.id)
    }

    private func waitForScan(_ api: FluxAPI) async throws -> [Library] {
        for _ in 0..<300 {
            let libraries = try await api.libraries()
            if libraries.count == 3, libraries.allSatisfy({
                $0.scan.state == "idle" && $0.itemCount == ($0.kind == "videos" ? 61 : 1)
            }) {
                return libraries
            }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        let state = try await api.libraries()
        XCTFail("Scan timed out: \(state.map { "\($0.name) \($0.scan.state) \($0.itemCount)" })")
        throw URLError(.timedOut)
    }

    private func checkPages(_ api: FluxAPI, _ libraryID: Int64) async throws {
        let first = try await api.items(libraryID: libraryID)
        XCTAssertEqual(first.total, 61)
        XCTAssertEqual(first.items.count, 60)
        let second = try await api.items(libraryID: libraryID, cursor: XCTUnwrap(first.next))
        XCTAssertNil(second.next)
        XCTAssertEqual(second.items.count, 1)
        let ids = Set((first.items + second.items).map(\.id))
        XCTAssertEqual(ids.count, 61)

        let root = try await api.folders(libraryID: libraryID)
        let folder = try XCTUnwrap(root.folders.first { $0.name == "Day & Night" })
        let inside = try await api.folders(libraryID: libraryID, folder: folder.folder)
        XCTAssertEqual(inside.total, 61)
        XCTAssertEqual(inside.items.count, 60)
        let last = try await api.folders(libraryID: libraryID, folder: folder.folder, cursor: XCTUnwrap(inside.next))
        XCTAssertNil(last.next)
        XCTAssertEqual(Set((inside.items + last.items).map(\.id)), ids)
    }

    private func checkPlayback(_ api: FluxAPI, _ movie: MediaItem) async throws {
        let asset = try XCTUnwrap(movie.assets.first)
        let direct = try await api.play(PlaybackRequest(item: movie))
        XCTAssertEqual(direct.assetId, asset.id)
        XCTAssertEqual(direct.plan.delivery, "progressive_file")
        XCTAssertEqual(direct.startMs, 0)
        XCTAssertGreaterThan(try XCTUnwrap(direct.durationMs), 17_000)
        let file = try await media(api.resourceURL(direct.url))
        XCTAssertEqual(file.dropFirst(4).prefix(4), Data("ftyp".utf8))

        let track = try XCTUnwrap(asset.subtitleFiles.first?.track)
        let stream = try await api.play(PlaybackRequest(item: movie, subtitleTrack: track))
        XCTAssertEqual(stream.plan.delivery, "hls_fmp4")
        XCTAssertEqual(stream.subtitles.first?.track, track)
        let master = try api.resourceURL(stream.url)
        let playlist = try await playlistText(master)
        let captions = "s/\(track).m3u8"
        XCTAssertTrue(playlist.contains("URI=\"\(captions)\""))
        let subtitleURL = master.deletingLastPathComponent().appendingPathComponent(captions)
        let vtt = try await firstResource(api, in: subtitleURL)
        let text = String(decoding: try await media(vtt), as: UTF8.self)
        XCTAssertTrue(text.hasPrefix("WEBVTT"))
        XCTAssertTrue(text.contains("Sunrise"))

        try await api.reportProgress(sessionId: stream.sessionId, positionMs: 6_000, paused: true)
        let home = try await api.home()
        XCTAssertTrue(home.continueWatching.contains { $0.id == movie.id })
        let resumed = try await api.play(PlaybackRequest(item: movie))
        XCTAssertEqual(resumed.startMs, 6_000)
        let restart = try await api.play(PlaybackRequest(item: movie, startMs: 0))
        XCTAssertEqual(restart.startMs, 0)
        try await api.markWatched(movie.id, watched: true)
        let watched = try await api.item(movie.id)
        XCTAssertEqual(watched.progress?.watched, true)
        try await api.markWatched(movie.id, watched: false)
        let unwatched = try await api.item(movie.id)
        XCTAssertFalse(unwatched.progress?.watched ?? false)
    }

    private func checkEpisode(_ api: FluxAPI, _ libraryID: Int64) async throws {
        let shows = try await api.items(libraryID: libraryID)
        let show = try XCTUnwrap(shows.items.first { $0.kind == "show" })
        let seasons = try await api.children(show.id)
        let season = try XCTUnwrap(seasons.first { $0.kind == "season" })
        let episodes = try await api.children(season.id)
        let summary = try XCTUnwrap(episodes.first { $0.kind == "episode" })
        let episode = try await api.item(summary.id)
        XCTAssertEqual(episode.showId, show.id)
        XCTAssertEqual(episode.seasonNumber, 1)
        XCTAssertEqual(episode.episodeNumbers, [1])
        let tracks = try XCTUnwrap(episode.assets.first?.probe?.tracks)
        let audio = tracks.filter { $0.kind == "audio" }
        XCTAssertEqual(audio.count, 2)
        let french = try XCTUnwrap(audio.dropFirst().first)
        let stream = try await api.play(PlaybackRequest(item: episode, audioTrack: french.index))
        XCTAssertEqual(stream.plan.delivery, "hls_fmp4")
        XCTAssertEqual(stream.audio.first?.track, french.index)
        let master = try api.resourceURL(stream.url)
        let variant = try await firstResource(api, in: master)
        let playlist = try await playlistText(master)
        let audioPath = "a/\(french.index)/index.m3u8"
        XCTAssertTrue(playlist.split(whereSeparator: \.isNewline).contains {
            $0.hasPrefix("#EXT-X-MEDIA:TYPE=AUDIO") && $0.contains("DEFAULT=YES") && $0.contains("URI=\"\(audioPath)\"")
        })
        let rendition = master.deletingLastPathComponent().appendingPathComponent(audioPath)
        for url in [variant, rendition] {
            let segment = try await firstResource(api, in: url)
            let data = try await media(segment)
            XCTAssertEqual(data.dropFirst(4).prefix(4), Data("styp".utf8))
        }
    }

    // AVPlayer fetches stream resources directly, without the device key.
    private func media(_ url: URL) async throws -> Data {
        let (bytes, response) = try await URLSession.shared.data(from: url)
        XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 200, url.path)
        return bytes
    }

    private func playlistText(_ url: URL) async throws -> String {
        let text = String(decoding: try await media(url), as: UTF8.self)
        XCTAssertTrue(text.hasPrefix("#EXTM3U"), url.path)
        return text
    }

    private func firstResource(_ api: FluxAPI, in playlist: URL) async throws -> URL {
        let text = try await playlistText(playlist)
        let line = try XCTUnwrap(text.split(whereSeparator: \.isNewline).first { !$0.hasPrefix("#") })
        let resource = try XCTUnwrap(URL(string: String(line), relativeTo: playlist)?.absoluteURL)
        return try api.resourceURL(resource.absoluteString)
    }
}
