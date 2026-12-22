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
