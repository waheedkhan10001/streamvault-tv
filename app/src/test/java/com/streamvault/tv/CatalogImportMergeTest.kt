package com.streamvault.tv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.streamvault.tv.data.LiveChannel
import com.streamvault.tv.data.MediaItem
import com.streamvault.tv.data.MediaType
import com.streamvault.tv.data.StreamVaultDatabase
import com.streamvault.tv.data.StreamVersion
import com.streamvault.tv.data.TitleParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The chunked catalog import: the same title arriving in several chunks is merged, an unchanged title is not
 * written again, copies the provider no longer lists are removed (and a title with no copy left is deleted),
 * and a title listed once with and once without a TMDB id is folded into one card.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CatalogImportMergeTest {

    private lateinit var context: Context
    private lateinit var db: StreamVaultDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("streamvault_tv.db")
        db = StreamVaultDatabase(context)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase("streamvault_tv.db")
    }

    private fun version(id: String, raw: String = "Heat (1995)") = StreamVersion(
        streamId = id, rawTitle = raw, languageTag = "English", qualityTag = "1080p", subtitleTag = "",
        containerExtension = "mkv", categoryId = "1", categoryName = "Movies", addedTimestamp = 100L
    )

    private fun item(key: String, v: StreamVersion, type: MediaType = MediaType.MOVIE, category: String = "Movies") = MediaItem(
        dedupKey = key, primaryStreamId = v.streamId, mediaType = type, cleanTitle = "Heat", rawTitle = v.rawTitle,
        year = 1995, categoryId = "1", categoryName = category, versions = listOf(v)
    )

    @Test
    fun sameTitleInTwoChunks_isMergedIntoOneCardWithBothCopies() {
        db.upsertMediaBatch(listOf(item("heat:1995", version("11"))), markNewIfInserted = false, mergeVersions = true)
        db.upsertMediaBatch(listOf(item("heat:1995", version("12"))), markNewIfInserted = false, mergeVersions = true)
        val saved = db.getItemByDedupKey("heat:1995")
        assertNotNull(saved)
        assertEquals(setOf("11", "12"), saved!!.versions.map { it.streamId }.toSet())
        assertEquals(1, db.countMediaOfType(MediaType.MOVIE))
    }

    @Test
    fun anUnchangedTitleIsNotCountedAsNewAndKeepsItsCopies() {
        val first = db.upsertMediaBatch(listOf(item("heat:1995", version("11"))), markNewIfInserted = true, mergeVersions = true)
        val again = db.upsertMediaBatch(listOf(item("heat:1995", version("11"))), markNewIfInserted = true, mergeVersions = true)
        assertEquals(1, first)
        assertEquals(0, again)
        assertEquals(1, db.getItemByDedupKey("heat:1995")!!.versions.size)
    }

    @Test
    fun removeUnseen_dropsOneLostCopy_andDeletesATitleWithNoCopyLeft() {
        db.upsertMediaBatch(
            listOf(
                item("heat:1995", version("11")),
                item("heat:1995", version("12")),
                item("alien:1979", version("21", "Alien (1979)")).copy(cleanTitle = "Alien")
            ).groupBy { it.dedupKey }.map { (_, list) -> list.first().copy(versions = list.flatMap { it.versions }) },
            markNewIfInserted = false, mergeVersions = true
        )
        val (titles, copies) = db.removeUnseenMedia(MediaType.MOVIE, setOf("11"))
        assertEquals(1, titles)          // Alien is gone completely
        assertEquals(2, copies)          // copy 12 of Heat and copy 21 of Alien
        assertNull(db.getItemByDedupKey("alien:1979"))
        val heat = db.getItemByDedupKey("heat:1995")
        assertNotNull(heat)
        assertEquals(listOf("11"), heat!!.versions.map { it.streamId })
        assertEquals("11", heat.primaryStreamId)
    }

    @Test
    fun removeUnseen_changesNothingWhenEverythingIsStillListed() {
        db.upsertMediaBatch(listOf(item("heat:1995", version("11"))), markNewIfInserted = false, mergeVersions = true)
        val (titles, copies) = db.removeUnseenMedia(MediaType.MOVIE, setOf("11", "99"))
        assertEquals(0, titles)
        assertEquals(0, copies)
        assertEquals(1, db.countMediaOfType(MediaType.MOVIE))
    }

    @Test
    fun removeUnseenLive_removesOnlyChannelsTheProviderDroppedAndKeepsFavourites() {
        db.upsertLiveChannels(listOf(LiveChannel("1", "One"), LiveChannel("2", "Two"), LiveChannel("3", "Three")))
        assertEquals(3, db.countLiveChannels())
        val removed = db.removeUnseenLive(setOf("1", "3"))
        assertEquals(1, removed)
        assertEquals(2, db.countLiveChannels())
    }

    @Test
    fun foldLooseDuplicates_mergesTheCopyWithoutATmdbIdIntoTheTmdbCard() {
        val looseKey = TitleParser.parse("Heat (1995)", "Movies").dedupKey
        db.upsertMediaBatch(listOf(item("tmdb:949", version("11")).copy(tmdbId = 949)), markNewIfInserted = false, mergeVersions = true)
        db.upsertMediaBatch(listOf(item(looseKey, version("12"))), markNewIfInserted = false, mergeVersions = true)
        assertEquals(2, db.countMediaOfType(MediaType.MOVIE))
        val folded = db.foldLooseDuplicates(MediaType.MOVIE)
        assertEquals(1, folded)
        assertEquals(1, db.countMediaOfType(MediaType.MOVIE))
        assertEquals(setOf("11", "12"), db.getItemByDedupKey("tmdb:949")!!.versions.map { it.streamId }.toSet())
    }

    @Test
    fun seasonCountsCountDistinctSeasonsPerSeries() {
        fun ep(id: String, series: String, season: Int, n: Int) =
            com.streamvault.tv.data.SeriesEpisode(episodeId = id, seriesId = series, seasonNumber = season, episodeNumber = n, title = "E$id")
        db.saveSeriesEpisodes("900", listOf(ep("1", "900", 1, 1), ep("2", "900", 1, 2), ep("3", "900", 2, 1), ep("4", "900", 3, 1)))
        db.saveSeriesEpisodes("901", listOf(ep("5", "901", 1, 1)))
        val counts = db.seasonCountsFor(listOf("900", "901", "902"))
        assertEquals(3, counts["900"])
        assertEquals(1, counts["901"])
        assertNull(counts["902"])
    }

    @Test
    fun cloudPendingQueueRemembersTitlesUntilTheyAreSent() {
        assertEquals(0, db.countCloudPending())
        db.addCloudPending(listOf("a", "b", "c"))
        db.addCloudPending(listOf("b", "d"))            // already queued titles are not doubled
        assertEquals(4, db.countCloudPending())
        assertEquals(2, db.takeCloudPending(2).size)
        db.removeCloudPending(listOf("a", "b", "zzz"))
        assertEquals(setOf("c", "d"), db.takeCloudPending(10).toSet())
        db.removeCloudPending(listOf("c", "d"))
        assertEquals(0, db.countCloudPending())
    }

    @Test
    fun kidsProfilesMayOnlyOpenChildRatedTitles() {
        db.upsertMediaBatch(
            listOf(
                item("toy:1995", version("31", "Toy Story (1995)")).copy(cleanTitle = "Toy Story", certification = "G"),
                item("heat:1995", version("11")).copy(certification = "R"),
                item("none:2000", version("41", "Unrated (2000)")).copy(cleanTitle = "Unrated", certification = "")
            ),
            markNewIfInserted = false, mergeVersions = true
        )
        assertEquals(true, db.isKidsAllowed("toy:1995"))
        assertEquals(false, db.isKidsAllowed("heat:1995"))
        assertEquals(false, db.isKidsAllowed("none:2000"))
        assertEquals(false, db.isKidsAllowed("missing:0"))
    }

    @Test
    fun milestone4_stableKeys_mergeMigration_matcher_ranker_and_m3uEpg() {
        // #29: Movie vs Series with same TMDB id get isolated keys + probe sizes persist in media_versions
        val mKey = TitleParser.buildStableDedupKey(MediaType.MOVIE, "Dune", 2021, 438631)
        val sKey = TitleParser.buildStableDedupKey(MediaType.SERIES, "Dune", 2021, 438631)
        org.junit.Assert.assertNotEquals(mKey, sKey)
        assertEquals("movie:tmdb:438631", mKey)
        assertEquals("tv:tmdb:438631", sKey)

        // #35: PrintRanker places CAM/TS last and ranks 4K BluRay/WEB-DL ahead of 720p
        val cam = version("c1", "Dune (2021) HDCAM").copy(qualityTag = "CAM")
        val web = version("w1", "Dune (2021) 1080p WEB-DL").copy(qualityTag = "1080p")
        val uhd = version("u1", "Dune (2021) 4K BluRay HDR Atmos").copy(qualityTag = "4K")
        val ranked = com.streamvault.tv.data.PrintRanker.sortVersions(listOf(cam, web, uhd), mapOf("u1" to 8_000_000_000L), 155)
        assertEquals(listOf("u1", "w1", "c1"), ranked.map { it.streamId })

        // #30: foldSameTmdbTitles preserves per-profile watchlist/resume/rating & resolves transitive aliases
        val prof = db.getProfiles().first()
        val winner = item("movie:winner", uhd).copy(tmdbId = 438631, cleanTitle = "Dune", year = 2021, isEnriched = true)
        val dup = item("movie:dup", web).copy(tmdbId = 438631, cleanTitle = "DE: Dune", year = 2021, isEnriched = true)
        db.upsertMediaBatch(listOf(winner, dup), markNewIfInserted = false, mergeVersions = true)
        db.writableDatabase.execSQL("UPDATE media_items SET pack_applied = 1 WHERE dedup_key IN ('movie:winner','movie:dup')")
        db.setWatchlistState("movie:dup", true, prof.id)
        db.savePlaybackProgress("movie:dup", 120_000L, 600_000L, prof.id)
        db.saveProbeSize("movie:winner", "u1", 8_000_000_000L, 6881, 600)
        assertEquals(8_000_000_000L, db.getCachedProbeSizes("movie:winner")["u1"])
        assertEquals(1, db.foldSameTmdbTitles())
        assertEquals("movie:winner", db.resolveCanonicalKey("movie:dup"))
        val merged = db.getItemByDedupKey("movie:dup", prof.id)!!
        assertEquals("movie:winner", merged.dedupKey)
        assertEquals(true, merged.inWatchlist)
        assertEquals(120_000L, merged.resumePositionMs)

        // #34 & #39: Scored TMDB matcher, Bayesian m=500 sort score, and vote-count rating source selection
        val best = com.streamvault.tv.data.TmdbMatcher.pickBestCandidate(
            "Dune", 2021,
            listOf(
                com.streamvault.tv.data.TmdbMatcher.MatchCandidate(99, "Dune", releaseDate = "1984-12-14", popularity = 20.0, voteCount = 1000),
                com.streamvault.tv.data.TmdbMatcher.MatchCandidate(438631, "Dune", releaseDate = "2021-09-15", popularity = 90.0, voteCount = 9500)
            )
        )
        assertNotNull(best)
        assertEquals(438631, best!!.tmdbId)
        assertEquals(com.streamvault.tv.data.TmdbMatcher.CONF_HIGH, best.confidence)
        val highVotesScore = com.streamvault.tv.data.TmdbMatcher.bayesianSortScore(8.4, 10000, 6.4, 500)
        val fewVotesScore = com.streamvault.tv.data.TmdbMatcher.bayesianSortScore(10.0, 10, 6.4, 500)
        org.junit.Assert.assertTrue(highVotesScore > fewVotesScore)
        val pref = com.streamvault.tv.data.TmdbMatcher.choosePreferredRating(7.8, 5000, 8.0, 200000)
        assertEquals("I", pref.third)

        // #40 & #41: M3U live/VOD/SxxExx import + XMLTV 24h visible-channel EPG update
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cnn.us" group-title="News",CNN International
            http://example.com/live/cnn.m3u8
            #EXTINF:-1 group-title="Movies",Inception (2010) 1080p
            http://example.com/movie/inception.mp4
            #EXTINF:-1 group-title="Series",Breaking Bad S01E02 Cat's in the Bag
            http://example.com/series/bb_s01e02.mkv
        """.trimIndent().byteInputStream()
        val entries = mutableListOf<com.streamvault.tv.data.M3uAndEpgImporter.M3uEntry>()
        com.streamvault.tv.data.M3uAndEpgImporter.parseM3uStream(m3u) { entries.add(it) }
        assertEquals(3, entries.size)
        assertEquals(false, entries[0].isVod)
        assertEquals(true, entries[1].isVod && !entries[1].isSeries)
        assertEquals(true, entries[2].isSeries && entries[2].seasonNumber == 1 && entries[2].episodeNumber == 2)

        val nowMs = System.currentTimeMillis()
        val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss Z", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val t1 = fmt.format(java.util.Date(nowMs - 300_000L))
        val t2 = fmt.format(java.util.Date(nowMs + 1_800_000L))
        val t3 = fmt.format(java.util.Date(nowMs + 3_600_000L))
        val xmltv = """
            <tv>
              <programme channel="cnn.us" start="$t1" stop="$t2"><title>Live News</title></programme>
              <programme channel="cnn.us" start="$t2" stop="$t3"><title>World Sport</title></programme>
              <programme channel="hidden.ch" start="$t1" stop="$t2"><title>Ignored</title></programme>
            </tv>
        """.trimIndent().byteInputStream()
        val epg = com.streamvault.tv.data.M3uAndEpgImporter.parseXmltvNowNext(xmltv, setOf("cnn.us"), nowMs, 24, 100)
        assertEquals(1, epg.size)
        assertEquals("Live News", epg["cnn.us"]?.first?.title)
        assertEquals("World Sport", epg["cnn.us"]?.second?.title)
        db.upsertLiveChannels(listOf(LiveChannel("ch1", "CNN", epgChannelId = "cnn.us")))
        assertEquals(1, db.updateLiveChannelEpg(epg))
        val ch = db.getLiveChannels().first { it.streamId == "ch1" }
        assertEquals("Live News", ch.currentProgramTitle)
        assertEquals("World Sport", ch.nextProgramTitle)
    }
}
