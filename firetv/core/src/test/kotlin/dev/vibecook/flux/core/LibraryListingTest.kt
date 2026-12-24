package dev.vibecook.flux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryListingTest {
    @Test
    fun severalChangesCanBeConsumedIndependentlyByEachScreen() {
        val (first, second, untouched) = List(3) { sampleItem(it + 1L) }
        val changes = CatalogChanges()
        changes.recordWatch(second)
        val snapshot = changes.revision
        changes.recordWatch(first)
        changes.recordWatch(first)
        assertTrue(changes.needsRefresh(first, snapshot))
        assertFalse(changes.needsRefresh(second, snapshot))
        assertTrue(changes.needsRefresh(second, 0))
        assertFalse(changes.needsRefresh(untouched, 0))
        assertEquals(0, changes.catalogRevision)
        changes.refreshCatalog()
        assertEquals(changes.revision, changes.catalogRevision)
        assertFalse(changes.needsRefresh(first, 0))
    }

    @Test
    fun episodeAndSeasonChangesRefreshTheShow() {
        val changes = CatalogChanges()
        val show = sampleItem(1, "show", "Afterglow")
        val other = sampleItem(2, "show", "Another")
        changes.recordWatch(sampleItem(4, "episode", fields = ""","parent_title":"Afterglow""""))
        assertTrue(changes.needsRefresh(show, 0))
        assertFalse(changes.needsRefresh(other, 0))
        assertFalse("A film can share a show's title", changes.needsRefresh(sampleItem(3, title = "Afterglow"), 0))
        val revision = changes.revision
        changes.recordWatch(sampleItem(5, "season", fields = ""","show_id":2"""))
        assertTrue(changes.needsRefresh(other, revision))
        assertFalse(changes.needsRefresh(show, revision))
    }

    @Test
    fun watchUpdatesKeepLoadedPagesAndDropProbeDetails() {
        val movie = sampleItem(1)
        val show = sampleItem(2, "show", fields = ""","unwatched_count":1""")
        val listing = LibraryListing().append(listOf(movie), "p2").append(listOf(movie, show), "p3")
            .updateWatchState(sampleItem(2, "show", fields = ""","unwatched_count":0"""))
            .updateWatchState(
                sampleItem(
                    1,
                    fields = ""","progress":{"position_ms":10,"duration_ms":20,"watched":false,"updated_at":12},
                        "assets":[{"id":1,"path":"clip","size":1,"container":"mkv","label":"HD","available":true}]""",
                ),
            )
            .updateWatchState(sampleItem(9))
        assertEquals(listOf(1L, 2L), listing.items.map { it.id })
        assertEquals(0.5f, listing.items.first().resumeFraction)
        assertEquals(emptyList<MediaAsset>(), listing.items.first().assets)
        assertTrue(listing.items.last().isWatched)
        assertEquals("p3", listing.cursor)
        assertNull("Stop a server repeating its last cursor", listing.append(listOf(movie), "p3").cursor)
    }
}
