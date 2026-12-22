import XCTest
@testable import FluxCore

final class MediaPresentationTests: XCTestCase {
    func testHomeRecognizesNextEpisodesAndKeepsOfflineTitlesVisible() throws {
        let episode = try sampleItem(1, kind: "episode")
        let offline = try sampleItem(2, available: false)
        let feed = Home(continueWatching: [offline, episode], recentlyAdded: [], rows: [])
        XCTAssertEqual(feed.featured?.item, episode)
        XCTAssertEqual(feed.featured?.heading, "Up next")

        let recent = Home(continueWatching: [offline], recentlyAdded: [episode], rows: [])
        XCTAssertEqual(recent.featured?.heading, "Recently added")
        XCTAssertEqual(recent.featured?.item, episode)
        let unavailable = Home(continueWatching: [offline], recentlyAdded: [], rows: [])
        XCTAssertEqual(unavailable.featured?.heading, "Source offline")
        XCTAssertEqual(unavailable.featured?.item, offline)
        XCTAssertNil(Home(continueWatching: [], recentlyAdded: [], rows: []).featured)
    }

    func testArtworkCreditUsesTheServerSource() throws {
        let generated: ArtRef = try decodeSample(#"{"url":"/1","source":"generated","generator":"model A"}"#)
        let frame: ArtRef = try decodeSample(#"{"url":"/2","source":"frame"}"#)
        let provider: ArtRef = try decodeSample(#"{"url":"/3","source":"provider","attribution":"TMDB"}"#)
        XCTAssertEqual(generated.credit, "AI-generated · model A")
        XCTAssertEqual(frame.credit, "Frame")
        XCTAssertEqual(provider.credit, "TMDB")
    }

    func testSDRPreferenceKeepsEditionAndSkipsOfflineFiles() throws {
        let files: [MediaAsset] = try decodeSample("""
        [
          {"id":1,"path":"a","size":1,"container":"mkv","label":"4K","hdr":"hdr10","available":false},
          {"id":2,"path":"b","size":1,"container":"mkv","label":"4K","hdr":"hdr10","edition":"Extended","available":true},
          {"id":3,"path":"c","size":1,"container":"mp4","label":"HD","hdr":"sdr","edition":"Extended","available":false},
          {"id":4,"path":"d","size":1,"container":"mp4","label":"HD","hdr":"sdr","edition":"Theatrical","available":true},
          {"id":5,"path":"e","size":1,"container":"mp4","label":"HD","edition":"Extended","available":true}
        ]
        """)
        XCTAssertEqual(MediaAsset.preferred(in: files, displayHDR: true)?.id, 2)
        XCTAssertEqual(MediaAsset.preferred(in: files, displayHDR: false)?.id, 5)
        XCTAssertEqual(MediaAsset.preferred(in: Array(files.dropLast()), displayHDR: false)?.id, 2)
        XCTAssertNil(MediaAsset.preferred(in: [files[0]], displayHDR: true))
    }

    func testRewatchResumesWhileCompletedMovieStartsOver() throws {
        func movie(position: Int) throws -> MediaItem {
            try sampleItem(42, fields: """
            ,"progress":{"position_ms":\(position),"duration_ms":120000,"watched":true,"updated_at":1}
            """)
        }
        let partial = try movie(position: 30_000)
        XCTAssertTrue(partial.isWatched)
        XCTAssertEqual(partial.resumeFraction, 0.25)
        XCTAssertEqual(partial.playTitle, "Resume")
        XCTAssertEqual(partial.remaining, "2m left")
        let home = Home(continueWatching: [partial], recentlyAdded: [], rows: [])
        XCTAssertEqual(home.featured?.heading, "Continue watching")
        for position in [0, 120_000, 130_000] {
            let done = try movie(position: position)
            XCTAssertNil(done.resumeFraction)
            XCTAssertEqual(done.playTitle, "Play again")
        }
    }

    func testSeriesUsesChildCounts() throws {
        let show = try sampleItem(1, kind: "show", fields: #","unwatched_count":0"#)
        let season = try sampleItem(2, kind: "season", fields: #","unwatched_count":3"#)
        XCTAssertFalse(show.canPlay)
        XCTAssertTrue(show.isWatched)
        XCTAssertFalse(season.isWatched)
        XCTAssertEqual(season.caption, "3 unwatched")
    }

    func testClockAndRuntimeUnits() {
        XCTAssertEqual(MediaTime.clock(-200), "00:00")
        XCTAssertEqual(MediaTime.clock(30_900), "00:30")
        XCTAssertEqual(MediaTime.clock(3_661_123), "1:01:01")
        XCTAssertEqual(MediaTime.runtime(30_900), "31s")
        XCTAssertEqual(MediaTime.runtime(59_500), "1m")
        XCTAssertEqual(MediaTime.runtime(3_600_000), "1h")
        XCTAssertEqual(MediaTime.runtime(6_300_000), "1h 45m")
        XCTAssertNil(MediaTime.runtime(0))
    }

    func testTrackMenusKeepServerIndicesAndBurnInOnlyPictureSubtitles() throws {
        let asset: MediaAsset = try decodeSample("""
        {"id":4,"path":"clip","size":1,"container":"mkv","label":"HD","available":true,
         "probe":{"chapters":[],"tracks":[
          {"index":1,"kind":"audio","codec":"aac","channels":2,"default":true,"forced":false,"hearing_impaired":false},
          {"index":3,"kind":"subtitle","codec":"pgs","default":false,"forced":true,"hearing_impaired":false}
         ]},
         "subtitle_files":[{"track":7,"path":"clip.srt","codec":"srt","forced":false,"hearing_impaired":true}]}
        """)
        XCTAssertEqual(asset.audioOptions.map(\.id), [1])
        XCTAssertEqual(asset.subtitleOptions.map(\.id), [3, 7])
        XCTAssertEqual(asset.subtitleOptions.map(\.burnedIn), [true, false])
        XCTAssertTrue(try XCTUnwrap(asset.subtitleOptions.last).title.contains("SDH"))
    }
}
