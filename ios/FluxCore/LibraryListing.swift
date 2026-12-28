import Foundation

/// Each open grid can catch up after several changes in another tab.
struct CatalogChanges: Sendable {
    private(set) var revision = 0
    private(set) var catalogRevision = 0
    private var changedIDs: [Int64: Int] = [:]
    private var changedShows: [String: Int] = [:]

    mutating func refreshCatalog() {
        revision += 1
        catalogRevision = revision
        changedIDs.removeAll()
        changedShows.removeAll()
    }

    mutating func recordWatch(_ item: MediaItem) {
        revision += 1
        changedIDs[item.id] = revision
        if let show = item.showId {
            changedIDs[show] = revision
        } else if item.kind == "episode", let parent = item.parentTitle {
            // Quick play has only an episode summary. A title match merely
            // triggers a refetch by ID, even if two shows share a title.
            changedShows[parent] = revision
        }
    }

    func needsRefresh(_ item: MediaItem, since revision: Int) -> Bool {
        if (changedIDs[item.id] ?? 0) > revision { return true }
        return item.kind == "show" && (changedShows[item.title] ?? 0) > revision
    }
}

/// Only the current page and its immediate neighbours are needed for scrolling.
/// Older and newer denote next and previous in the current browser order.
struct PhotoWindow: Sendable {
    enum Direction: Hashable, Sendable { case older, newer }
    private var pages: [PhotoPage] = []
    private(set) var photos: [Photo] = []
    private(set) var newer: String?
    private(set) var older: String?

    func cursor(_ direction: Direction) -> String? {
        direction == .older ? older : newer
    }

    func adjacent(to id: Int64, _ direction: Direction) -> Photo? {
        guard let i = photos.firstIndex(where: { $0.id == id }) else { return nil }
        let next = i + (direction == .older ? 1 : -1)
        return photos.indices.contains(next) ? photos[next] : nil
    }

    mutating func load(_ page: PhotoPage, extending direction: Direction? = nil) {
        // During import a newly discovered capture date can move an
        // already-visible photo across the cursor.
        var ids = direction == nil ? Set<Int64>() : Set(photos.map(\.id))
        let page = PhotoPage(photos: page.photos.filter { ids.insert($0.id).inserted },
                             older: page.older, newer: page.newer)
        if let direction, page.photos.isEmpty {
            // The remaining photos disappeared during a scan.
            if direction == .older { older = nil } else { newer = nil }
            return
        }
        switch direction {
        case .older:
            pages.append(page)
            if pages.count > 3 { pages.removeFirst() }
        case .newer:
            pages.insert(page, at: 0)
            if pages.count > 3 { pages.removeLast() }
        case nil:
            pages = [page]
        }
        newer = pages.first?.newer
        older = pages.last?.older
        photos = pages.flatMap(\.photos)
    }
}

struct LibraryListing: Sendable {
    private(set) var items: [MediaItem] = []
    private(set) var cursor: String?
    private var offsets: [Int64: Int] = [:]

    init(items: [MediaItem], next: String?) {
        append(items, next: next)
    }

    mutating func append(_ page: [MediaItem], next: String?) {
        // A concurrent scan may move a title between two pages.
        for item in page where offsets[item.id] == nil {
            offsets[item.id] = items.count
            items.append(item)
        }
        cursor = next == cursor ? nil : next
    }

    mutating func updateWatchState(from detail: MediaItem) {
        guard let index = offsets[detail.id] else { return }
        items[index].progress = detail.progress
        items[index].unwatchedCount = detail.unwatchedCount
    }
}
