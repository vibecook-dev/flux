package dev.vibecook.flux.core

/** Lets each open grid catch up after several changes made on another screen. */
class CatalogChanges {
    var revision = 0
        private set
    var catalogRevision = 0
        private set
    private val changedIds = mutableMapOf<Long, Int>()
    private val changedShows = mutableMapOf<String, Int>()

    fun refreshCatalog() {
        revision += 1
        catalogRevision = revision
        changedIds.clear()
        changedShows.clear()
    }

    fun recordWatch(item: MediaItem) {
        revision += 1
        changedIds[item.id] = revision
        val show = item.showId
        val parent = item.parentTitle
        if (show != null) {
            changedIds[show] = revision
        } else if (item.kind == "episode" && parent != null) {
            // Quick play has only an episode summary. A title match merely
            // triggers a refetch by ID, even if two shows share a title.
            changedShows[parent] = revision
        }
    }

    fun needsRefresh(item: MediaItem, since: Int): Boolean =
        (changedIds[item.id] ?: 0) > since || item.kind == "show" && (changedShows[item.title] ?: 0) > since
}

/** The loaded pages of a grid. Immutable, so a screen can hold it as state. */
data class LibraryListing(val items: List<MediaItem> = emptyList(), val cursor: String? = null) {
    fun append(page: List<MediaItem>, next: String?): LibraryListing {
        // A concurrent scan may move a title between two pages, and a server
        // that repeats its last cursor must not keep a grid loading.
        val seen = items.mapTo(HashSet()) { it.id }
        return LibraryListing(items + page.filter { seen.add(it.id) }, next.takeIf { it != cursor })
    }

    /** Takes the watch state alone: a grid shouldn't retain a title's probe details. */
    fun updateWatchState(detail: MediaItem) = copy(
        items = items.map {
            if (it.id == detail.id) it.copy(progress = detail.progress, unwatchedCount = detail.unwatchedCount) else it
        },
    )
}
