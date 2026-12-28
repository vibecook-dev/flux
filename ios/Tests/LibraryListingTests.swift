import XCTest
@testable import FluxCore

final class LibraryListingTests: XCTestCase {
    func testBidirectionalPhotoWindowIsBounded() {
        func page(_ id: Int64) -> PhotoPage {
            let photo = Photo(video: nil, id: id, name: "photo", taken: 20240229235959, fromExif: true, metadataPending: false, width: 80, height: 48,
                              bytes: 800, format: "jpeg", available: true, version: "1")
            return PhotoPage(photos: [photo], older: "o\(id)", newer: id > 1 ? "n\(id)" : nil)
        }
        var window = PhotoWindow()
        window.load(page(1))
        for i in 2...50 { window.load(page(Int64(i)), extending: .older) }
        XCTAssertEqual(window.photos.map(\.id), [48, 49, 50])
        XCTAssertEqual(window.adjacent(to: 49, .older)?.id, 50)
        XCTAssertEqual(window.adjacent(to: 49, .newer)?.id, 48)
        XCTAssertEqual(window.cursor(.newer), "n48")
        window.load(page(47), extending: .newer)
        XCTAssertEqual(window.photos.map(\.id), [47, 48, 49])
        window.load(PhotoPage(photos: [], older: nil, newer: nil), extending: .older)
        XCTAssertNil(window.older)
        XCTAssertEqual(window.photos.count, 3)
        window.load(page(1))
        XCTAssertNil(window.newer)
        XCTAssertEqual(window.photos.count, 1)
        let overlap = PhotoPage(photos: page(1).photos + page(2).photos, older: nil, newer: "back")
        window.load(overlap, extending: .older)
        XCTAssertEqual(window.photos.map(\.id), [1, 2])
    }

    func testSeveralChangesCanBeConsumedIndependentlyByEachTab() throws {
        let first = try sampleItem(1)
        let second = try sampleItem(2)
        let untouched = try sampleItem(3)
        var changes = CatalogChanges()
        changes.recordWatch(second)
        let snapshot = changes.revision
        changes.recordWatch(first)
        changes.recordWatch(first)
        XCTAssertTrue(changes.needsRefresh(first, since: snapshot))
        XCTAssertFalse(changes.needsRefresh(second, since: snapshot))
        XCTAssertTrue(changes.needsRefresh(second, since: 0))
        XCTAssertFalse(changes.needsRefresh(untouched, since: 0))
        XCTAssertEqual(changes.catalogRevision, 0)
        changes.refreshCatalog()
        XCTAssertEqual(changes.catalogRevision, changes.revision)
        XCTAssertFalse(changes.needsRefresh(first, since: 0))
    }

    func testEpisodeQuickPlayAndSeasonChangesRefreshTheShow() throws {
        var changes = CatalogChanges()
        let show = try sampleItem(1, kind: "show", title: "Afterglow")
        let other = try sampleItem(2, kind: "show", title: "Another")
        let movie = try sampleItem(3, title: "Afterglow")
        let quickPlay = try sampleItem(4, kind: "episode", fields: #","parent_title":"Afterglow""#)
        changes.recordWatch(quickPlay)
        XCTAssertTrue(changes.needsRefresh(show, since: 0))
        XCTAssertFalse(changes.needsRefresh(other, since: 0))
        XCTAssertFalse(changes.needsRefresh(movie, since: 0))
        let revision = changes.revision
        changes.recordWatch(try sampleItem(5, kind: "season", fields: #","show_id":2"#))
        XCTAssertTrue(changes.needsRefresh(other, since: revision))
        XCTAssertFalse(changes.needsRefresh(show, since: revision))
    }

    func testWatchUpdateKeepsLoadedPagesAndCursorWithoutRetainingProbeDetails() throws {
        let movie = try sampleItem(1)
        let show = try sampleItem(2, kind: "show", fields: #","unwatched_count":1"#)
        var listing = LibraryListing(items: [movie], next: "p2")
        listing.append([movie, show], next: "p3")
        listing.updateWatchState(from: try sampleItem(2, kind: "show", fields: #","unwatched_count":0"#))
        listing.updateWatchState(from: try sampleItem(1, fields: """
        ,"progress":{"position_ms":10,"duration_ms":20,"watched":false,"updated_at":12},
         "assets":[{"id":1,"path":"clip","size":1,"container":"mkv","label":"HD","available":true}]
        """))
        listing.updateWatchState(from: try sampleItem(9))
        XCTAssertEqual(listing.items.map(\.id), [1, 2])
        XCTAssertEqual(listing.items.first?.resumeFraction, 0.5)
        XCTAssertEqual(listing.items.first?.assets, [])
        XCTAssertEqual(listing.items.last?.isWatched, true)
        XCTAssertEqual(listing.cursor, "p3")
        listing.append([movie], next: "p3")
        XCTAssertNil(listing.cursor, "Stop a server repeating its last cursor")
    }
}
