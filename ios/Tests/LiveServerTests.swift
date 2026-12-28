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
        let photos = try XCTUnwrap(libraries.first { $0.kind == "photos" })
        try await checkPhotos(api, photos.id)
        let roll = try XCTUnwrap(libraries.first { $0.combinesMedia })
        try await checkTimeline(api, roll.id)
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
            let counts = ["videos": 61, "movies": 1, "shows": 1, "photos": 101, "photos_videos": 101]
            if libraries.count == counts.count, libraries.allSatisfy({
                $0.scan.state == "idle" && $0.itemCount == counts[$0.kind]
            }) {
                return libraries
            }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        let state = try await api.libraries()
        XCTFail("Scan timed out: \(state.map { "\($0.name) \($0.scan.state) \($0.itemCount)" })")
        throw URLError(.timedOut)
    }

    private func checkTimeline(_ api: FluxAPI, _ libraryID: Int64) async throws {
        let (months, all) = try await api.photoLanding(libraryID: libraryID, folder: nil, month: nil)
        XCTAssertEqual(months.map(\.month), [202402, 202002])
        XCTAssertEqual(all.photos.first?.name, "Clip.mp4")
        XCTAssertEqual(months.map(\.count), [1, 100])
        let root = try await api.cameraPage(libraryID: libraryID, query: CameraQuery(folder: ""))
        XCTAssertTrue(root.items.isEmpty)
        let children = try XCTUnwrap(root.directory?.folders)
        XCTAssertEqual(children.map(\.name), ["Weekend", "Yearbook"])
        let weekend = try XCTUnwrap(children.first)
        XCTAssertEqual(weekend.itemCount, 2)
        let yearbook = try XCTUnwrap(children.last)
        try await checkSortedWindow(api, libraryID, folder: nil)
        try await checkSortedWindow(api, libraryID, folder: yearbook.folder)
        let scoped = try await api.cameraPage(libraryID: libraryID,
                                              query: CameraQuery(folder: weekend.folder, sort: .colour), media: .photos)
        XCTAssertEqual(scoped.items.map(\.name), ["Still.jpg"])
        XCTAssertEqual(scoped.colourPending, 100)
        XCTAssertEqual(scoped.colourPaused, true)
        let (filtered, clips) = try await api.photoLanding(libraryID: libraryID, folder: nil, month: nil, media: .videos)
        XCTAssertEqual(filtered, [PhotoMonth(month: 202402, count: 1)])
        XCTAssertEqual(clips.photos.count, 1)
        let video = try XCTUnwrap(clips.photos.first?.video)
        XCTAssertTrue(video.fromContainer)
        let item = try await api.item(video.itemId)
        XCTAssertTrue(item.canPlay)
        let result = try await api.photoFolders(libraryID: libraryID, search: "Weekend", media: .photos)
        let folder = try XCTUnwrap(result.folders.first)
        XCTAssertEqual(folder.count, 1)
        XCTAssertNil(folder.cover.video)
        let (_, inside) = try await api.photoLanding(libraryID: libraryID, folder: folder.id, month: nil, media: .videos)
        XCTAssertEqual(inside.photos, clips.photos)
    }

    private func checkSortedWindow(_ api: FluxAPI, _ libraryID: Int64, folder: String?) async throws {
        let query = CameraQuery(folder: folder, sort: .titleDescending)
        let media: PhotoFilter = folder == nil ? .all : .photos
        let first = try await api.cameraPage(libraryID: libraryID, query: query, media: media)
        let expected = (1...99).reversed().map { "Yearbook \($0).jpg" } + (folder == nil ? ["Still.jpg", "Clip.mp4"] : [])
        XCTAssertEqual(first.total, expected.count)
        XCTAssertEqual(first.items.count, 96)
        var window = PhotoWindow()
        window.load(first.windowPage)
        let edge = try XCTUnwrap(window.photos.last)
        let next = try await api.photoExtension(libraryID: libraryID, folderID: nil, query: query,
                                                media: media, cursor: XCTUnwrap(window.older))
        window.load(next, extending: .older)
        XCTAssertEqual(window.adjacent(to: edge.id, .older)?.name, "Yearbook 3.jpg")
        XCTAssertEqual(window.photos.map(\.name), expected)
        XCTAssertNil(window.older)
        let previous = try await api.photoExtension(libraryID: libraryID, folderID: nil, query: query,
                                                    media: media, cursor: XCTUnwrap(next.newer))
        XCTAssertEqual(previous, first.windowPage)
    }

    private func checkPhotos(_ api: FluxAPI, _ libraryID: Int64) async throws {
        let (months, first) = try await api.photoLanding(libraryID: libraryID, folder: nil, month: 202002)
        XCTAssertEqual(months, [PhotoMonth(month: 202002, count: 101)])
        let last = try await api.photos(libraryID: libraryID, cursor: XCTUnwrap(first.older))
        XCTAssertEqual(first.photos.count, 96)
        XCTAssertEqual(last.photos.count, 5)
        XCTAssertNil(last.older)
        XCTAssertEqual(Set((first.photos + last.photos).map(\.id)).count, 101)
        let reverse = try await api.photos(libraryID: libraryID, cursor: XCTUnwrap(last.newer))
        XCTAssertEqual(reverse, first)
        let page = try await api.photoFolders(libraryID: libraryID, search: "Day & Night")
        let folder = try XCTUnwrap(page.folders.first)
        XCTAssertEqual(folder.count, 101)
        XCTAssertEqual(folder.cover.name, "View 1.jpg")
        let (dates, inside) = try await api.photoLanding(libraryID: libraryID, folder: folder.id, month: nil)
        XCTAssertTrue(dates.isEmpty)
        XCTAssertEqual(inside.photos.first, folder.cover)
        XCTAssertEqual(inside.photos.last?.name, "View 96.jpg")
        let p = folder.cover
        XCTAssertTrue(p.fromExif)
        XCTAssertFalse(p.metadataPending)
        XCTAssertEqual(p.width, 48)
        XCTAssertEqual(p.height, 80)
        for size in [FluxAPI.PhotoSize.thumb, .preview] {
            let data = try await media(api.photoURL(p, size: size))
            XCTAssertTrue(data.starts(with: [0xff, 0xd8, 0xff]))
        }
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
