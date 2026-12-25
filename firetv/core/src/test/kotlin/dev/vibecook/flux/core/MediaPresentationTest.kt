package dev.vibecook.flux.core

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPresentationTest {
    @Test
    fun homeRecognizesNextEpisodesAndKeepsOfflineTitlesVisible() {
        val episode = sampleItem(1, "episode")
        val offline = sampleItem(2, available = false)
        fun featured(watching: List<MediaItem>, recent: List<MediaItem>) = Home(watching, recent, emptyList()).featured
        assertEquals(Featured(episode, "Up next"), featured(listOf(offline, episode), emptyList()))
        assertEquals(Featured(episode, "Recently added"), featured(listOf(offline), listOf(episode)))
        assertEquals(Featured(offline, "Source offline"), featured(listOf(offline), emptyList()))
        assertNull(featured(emptyList(), emptyList()))
    }

    @Test
    fun artworkCreditUsesTheServerSource() {
        fun credit(fields: String) = decodeSample<ArtRef>("""{"url":"/1",$fields}""").credit
        assertEquals("AI-generated · model A", credit(""""source":"generated","generator":"model A""""))
        assertEquals("Frame", credit(""""source":"frame""""))
        assertEquals("TMDB", credit(""""source":"provider","attribution":"TMDB""""))
        assertNull(credit(""""source":"local""""))
    }

    @Test
    fun sdrPreferenceKeepsEditionAndSkipsOfflineFiles() {
        val files = decodeSample<List<MediaAsset>>(
            """[
              {"id":1,"path":"a","size":1,"container":"mkv","label":"4K","hdr":"hdr10","available":false},
              {"id":2,"path":"b","size":1,"container":"mkv","label":"4K","hdr":"hdr10","edition":"Extended","available":true},
              {"id":3,"path":"c","size":1,"container":"mp4","label":"HD","hdr":"sdr","edition":"Extended","available":false},
              {"id":4,"path":"d","size":1,"container":"mp4","label":"HD","hdr":"sdr","edition":"Theatrical","available":true},
              {"id":5,"path":"e","size":1,"container":"mp4","label":"HD","edition":"Extended","available":true}
            ]""",
        )
        assertEquals(2L, files.preferred(displayHdr = true)?.id)
        assertEquals(5L, files.preferred(displayHdr = false)?.id)
        assertEquals(2L, files.dropLast(1).preferred(displayHdr = false)?.id)
        assertNull(files.take(1).preferred(displayHdr = true))
    }

    @Test
    fun rewatchResumesWhileCompletedMovieStartsOver() {
        fun movie(position: Int) = sampleItem(
            42, fields = ""","progress":{"position_ms":$position,"duration_ms":120000,"watched":true,"updated_at":1}""",
        )
        val partial = movie(30_000)
        assertTrue(partial.isWatched)
        assertEquals(0.25f, partial.resumeFraction)
        assertEquals("Resume", partial.playTitle)
        assertEquals("2m left", partial.remaining)
        assertEquals("Continue watching", Home(listOf(partial), emptyList(), emptyList()).featured?.heading)
        for (position in listOf(0, 120_000, 130_000)) {
            assertNull(movie(position).resumeFraction)
            assertEquals("Play again", movie(position).playTitle)
        }
    }

    @Test
    fun seriesUseChildCounts() {
        val show = sampleItem(1, "show", fields = ""","unwatched_count":0""")
        val season = sampleItem(2, "season", fields = ""","unwatched_count":3""")
        assertFalse(show.canPlay)
        assertTrue(show.isWatched)
        assertFalse(season.isWatched)
        assertEquals("3 unwatched", season.caption)
    }

    @Test
    fun clockAndRuntimeUnits() {
        assertEquals("00:00", MediaTime.clock(-200))
        assertEquals("00:30", MediaTime.clock(30_900))
        assertEquals("1:01:01", MediaTime.clock(3_661_123))
        assertEquals("31s", MediaTime.runtime(30_900))
        assertEquals("1m", MediaTime.runtime(59_500))
        assertEquals("1h", MediaTime.runtime(3_600_000))
        assertEquals("1h 45m", MediaTime.runtime(6_300_000))
        assertNull(MediaTime.runtime(0))
    }

    @Test
    fun trackMenusKeepServerIndicesAndBurnInOnlyPictureSubtitles() {
        val asset = decodeSample<MediaAsset>(
            """{"id":4,"path":"clip","size":1,"container":"mkv","label":"HD","available":true,
             "probe":{"chapters":[],"tracks":[
              {"index":1,"kind":"audio","codec":"aac","channels":2,"default":true,"forced":false,"hearing_impaired":false},
              {"index":3,"kind":"subtitle","codec":"pgs","default":false,"forced":true,"hearing_impaired":false}]},
             "subtitle_files":[{"track":7,"path":"clip.srt","codec":"srt","forced":false,"hearing_impaired":true}]}""",
        )
        assertEquals(listOf(1), asset.audioOptions.map { it.index })
        assertEquals(listOf(3, 7), asset.subtitleOptions.map { it.index })
        assertEquals(listOf(true, false), asset.subtitleOptions.map { it.burnedIn })
        assertEquals("Track 4 · PGS · Forced", asset.subtitleOptions.first().title)
        assertTrue("SDH" in asset.subtitleOptions.last().title)
    }

    @Test
    fun namesALanguageByAnyOfItsCodes() {
        fun name(code: String) = decodeSample<MediaAsset>(
            """{"id":1,"path":"a.mkv","size":1,"container":"matroska","label":"","available":true,"subtitle_files":[
                {"track":0,"path":"a.srt","codec":"subrip","language":"$code","forced":false,"hearing_impaired":false}]}""",
        ).subtitleOptions.single().title.substringBefore(" · ")
        for (code in listOf("fr", "fra", "fre")) assertEquals(Locale.FRENCH.displayLanguage, name(code))
        assertEquals("xx", name("xx"))
    }
}
