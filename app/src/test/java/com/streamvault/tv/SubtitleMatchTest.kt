package com.streamvault.tv

import com.streamvault.tv.data.SubtitleService
import com.streamvault.tv.data.SubtitleTrackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The subtitle fallback for titles with no TMDB/IMDb id may only accept a certain match. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SubtitleMatchTest {
    private val movies = """{"results":[
        {"id":11,"title":"The Matrix Reloaded","release_date":"2003-05-15"},
        {"id":22,"title":"The Matrix","release_date":"1999-03-30"},
        {"id":33,"title":"The Matrix","release_date":"2021-12-01"}]}"""

    @Test fun exact_title_and_year_is_accepted() =
        assertEquals(22, SubtitleService.pickExactMatch(movies, "The Matrix", 1999, false))

    @Test fun punctuation_and_case_do_not_matter() =
        assertEquals(22, SubtitleService.pickExactMatch(movies, "the matrix!", 1999, false))

    @Test fun wrong_year_is_refused() =
        assertEquals(0, SubtitleService.pickExactMatch(movies, "The Matrix", 2010, false))

    @Test fun unknown_year_is_refused_for_movies() =
        assertEquals(0, SubtitleService.pickExactMatch(movies, "The Matrix", 0, false))

    @Test fun a_longer_title_is_not_the_same_title() =
        assertEquals(0, SubtitleService.pickExactMatch(movies, "Matrix", 1999, false))

    @Test fun series_match_by_exact_name() {
        val tv = """{"results":[{"id":5,"name":"Breaking Bad","original_name":"Breaking Bad"},{"id":6,"name":"Breaking Bad Extras"}]}"""
        assertEquals(5, SubtitleService.pickExactMatch(tv, "Breaking Bad", 0, true))
        assertEquals(0, SubtitleService.pickExactMatch(tv, "Breaking", 0, true))
    }

    @Test fun garbage_answer_gives_nothing() =
        assertEquals(0, SubtitleService.pickExactMatch("not json", "The Matrix", 1999, false))

    @Test fun unicode_titles_urdu_hindi_arabic_match_accurately() {
        val urdu = """{"results":[{"id":101,"title":"مولاجٹ","release_date":"2022-10-13"}]}"""
        assertEquals(101, SubtitleService.pickExactMatch(urdu, "مولا جٹ!", 2022, false))

        val hindi = """{"results":[{"id":102,"name":"दंगल","original_name":"दंगल"}]}"""
        assertEquals(102, SubtitleService.pickExactMatch(hindi, "दंगल", 0, true))

        val arabic = """{"results":[{"id":103,"title":"الرسالة","release_date":"1976-07-09"}]}"""
        assertEquals(103, SubtitleService.pickExactMatch(arabic, "الرسالة", 1976, false))
    }

    @Test fun subtitles_rank_by_lang_release_non_hi_and_downloads() {
        val tHi = SubtitleTrackItem("hi1", "Online: English", "en", "English", false, "http://x/1", "srt", "Film.2024.1080p.BluRay", isHearingImpaired = true, downloadCount = 9999)
        val tPoorRel = SubtitleTrackItem("low", "Online: English", "en", "English", false, "http://x/2", "srt", "Film.2024.CAM", isHearingImpaired = false, downloadCount = 500)
        val tBest = SubtitleTrackItem("best", "Online: English", "en", "English", false, "http://x/3", "srt", "Film.2024.1080p.BluRay.x265", isHearingImpaired = false, downloadCount = 300)
        val tUrdu = SubtitleTrackItem("ur1", "Online: Urdu", "ur", "Urdu", false, "http://x/4", "srt", "Film.2024.1080p.BluRay", isHearingImpaired = false, downloadCount = 100)

        val ranked = SubtitleService.rankSubtitles(
            listOf(tUrdu, tPoorRel, tHi, tBest),
            preferredLangs = listOf("en", "ur"),
            releaseHint = "Film (2024) 1080p BluRay x265"
        )
        assertEquals(listOf("best", "hi1", "low", "ur1"), ranked.map { it.id })
    }

    @Test fun prune_subtitle_cache_evicts_expired_and_oversized_files() {
        val ctx = RuntimeEnvironment.getApplication()
        val svc = SubtitleService(ctx)
        val subDir = File(ctx.cacheDir, "downloaded_subs").apply { mkdirs() }
        val now = 2_000_000_000_000L
        val oldFile = File(subDir, "old.srt").apply { writeText("old"); setLastModified(now - 35L * 86_400_000L) }
        val olderLarge = File(subDir, "older_large.srt").apply { writeBytes(ByteArray(300)); setLastModified(now - 5L * 86_400_000L) }
        val recentSmall = File(subDir, "recent_small.srt").apply { writeBytes(ByteArray(100)); setLastModified(now - 1_000L) }

        val removed = svc.pruneSubtitleCache(maxAgeDays = 30, maxTotalBytes = 150L, nowMs = now)
        assertEquals(2, removed)
        assertTrue(!oldFile.exists())
        assertTrue(!olderLarge.exists())
        assertTrue(recentSmall.exists())
    }
}
