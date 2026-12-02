package com.streamvault.tv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.streamvault.tv.data.AppApiRouter
import com.streamvault.tv.data.CatalogSyncEngine
import com.streamvault.tv.data.ContentCertifications
import com.streamvault.tv.data.LiveChannel
import com.streamvault.tv.data.MediaItem
import com.streamvault.tv.data.MediaType
import com.streamvault.tv.data.PreferencesManager
import com.streamvault.tv.data.StreamVaultDatabase
import com.streamvault.tv.data.SubtitleFilterMode
import com.streamvault.tv.data.SuperFilterState
import com.streamvault.tv.data.XtreamCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric unit test suite covering:
 * 1. Kids mode certification filtering & strict isolation (young-child certification only, uncertified hidden).
 * 2. Adult progress rejection & absolute privacy (zero database tracking for 18+ content).
 * 3. Parental PIN lifecycle: no 0000 default, required initial setup, 5-attempt lockout, and sign-out purging.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RobolectricSecurityAndContentTest {

    private lateinit var context: Context
    private lateinit var db: StreamVaultDatabase
    private lateinit var prefs: PreferencesManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("streamvault_tv.db")
        context.getSharedPreferences("streamvault_prefs", Context.MODE_PRIVATE).edit().clear().commit()

        db = StreamVaultDatabase(context)
        prefs = PreferencesManager(context)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase("streamvault_tv.db")
        context.getSharedPreferences("streamvault_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // =========================================================================
    // 1. KIDS FILTERING TESTS
    // =========================================================================

    @Test
    fun testKidsCertificationConstant_ContainsExactYoungChildCertifications() {
        val expected = setOf("G", "TV-Y", "TV-G", "U", "UK U", "FSK 0", "AU G", "CA G", "IN U", "NL AL")
        assertEquals(expected, ContentCertifications.KIDS_CERTIFICATIONS)

        // Kids decisions now come from the content pack (kids_ok); titles the pack has not seen use their own US rating
        // Kids shows all-ages ratings only (not PG, not TV-Y7)
        val inList = ContentCertifications.KIDS_CERTIFICATIONS_SQL_IN
        assertEquals("(kids_ok = 1 AND certification IN ($inList))", ContentCertifications.kidsClause("certification"))
        assertEquals("(m.kids_ok = 1 AND m.certification IN ($inList))", ContentCertifications.kidsClause("m.certification"))
        for (cert in expected) assertEquals(1, ContentCertifications.kidsOkFromCertification(cert))
        for (cert in listOf("PG", "TV-PG", "TV-Y7", "R", "TV-MA", "NC-17", "")) assertEquals(0, ContentCertifications.kidsOkFromCertification(cert))
    }

    @Test
    fun testKidsCatalogFiltering_StrictlyAllowsYoungChildCertsAndExcludesAdultOrUncertified() {
        val testItems = listOf(
            createTestMediaItem("nemo", "Finding Nemo", certification = "G", isAdult = false),
            createTestMediaItem("shrek", "Shrek", certification = "PG", isAdult = false),
            createTestMediaItem("bluey", "Bluey", certification = "TV-Y", isAdult = false),
            createTestMediaItem("peppa", "Peppa Pig", certification = "TV-G", isAdult = false),
            createTestMediaItem("sponge", "SpongeBob", certification = "TV-Y7", isAdult = false),
            createTestMediaItem("incredibles", "The Incredibles", certification = "TV-PG", isAdult = false),
            createTestMediaItem("paddington", "Paddington", certification = "U", isAdult = false),
            // Non-kids / restricted
            createTestMediaItem("deadpool", "Deadpool", certification = "R", isAdult = false),
            createTestMediaItem("got", "Game of Thrones", certification = "TV-MA", isAdult = false),
            createTestMediaItem("nc17_flick", "NC17 Art Film", certification = "NC-17", isAdult = false),
            // Uncertified title
            createTestMediaItem("uncertified", "Mystery Indie Movie", certification = "", isAdult = false),
            // Adult title
            createTestMediaItem("adult_xxx", "Adult Feature 18+", certification = "R", isAdult = true)
        )

        db.upsertMediaBatch(testItems, markNewIfInserted = false)

        // Query catalog as regular adult user (kids = false)
        val regularResults = db.queryMedia(
            filter = SuperFilterState(),
            isKids = false,
            isAdultVaultUnlocked = false,
            isVaultTab = false
        )
        val regularKeys = regularResults.map { it.dedupKey }.toSet()
        assertEquals("Regular catalog must contain all 11 non-adult titles", 11, regularResults.size)
        assertTrue(regularKeys.contains("nemo"))
        assertTrue(regularKeys.contains("deadpool"))
        assertTrue(regularKeys.contains("uncertified"))
        assertFalse("Regular catalog must exclude adult title", regularKeys.contains("adult_xxx"))

        // Query catalog as Kids profile (kids = true)
        val kidsResults = db.queryMedia(
            filter = SuperFilterState(),
            isKids = true,
            isAdultVaultUnlocked = false,
            isVaultTab = false
        )
        val kidsKeys = kidsResults.map { it.dedupKey }.toSet()

        // Must ONLY contain all-ages ratings (G, TV-Y, TV-G, U): not PG, TV-PG or TV-Y7
        assertEquals("Kids catalog must contain only the 4 all-ages titles", 4, kidsResults.size)
        assertTrue(kidsKeys.contains("nemo"))
        assertFalse("Kids mode must reject shrek (not all-ages)", kidsKeys.contains("shrek"))
        assertTrue(kidsKeys.contains("bluey"))
        assertTrue(kidsKeys.contains("peppa"))
        assertFalse("Kids mode must reject sponge (not all-ages)", kidsKeys.contains("sponge"))
        assertFalse("Kids mode must reject incredibles (not all-ages)", kidsKeys.contains("incredibles"))
        assertTrue(kidsKeys.contains("paddington"))

        // Must strictly exclude R, TV-MA, NC-17, uncertified, and adult
        assertFalse("Kids mode must reject R-rated title", kidsKeys.contains("deadpool"))
        assertFalse("Kids mode must reject TV-MA title", kidsKeys.contains("got"))
        assertFalse("Kids mode must reject NC-17 title", kidsKeys.contains("nc17_flick"))
        assertFalse("Kids mode must reject uncertified title", kidsKeys.contains("uncertified"))
        assertFalse("Kids mode must reject adult title", kidsKeys.contains("adult_xxx"))
    }

    @Test
    fun testKidsWatchlistAndContinueWatchingIsolation() {
        val kidItem = createTestMediaItem("kid_watch", "Kids Story", certification = "G", isAdult = false)
        val matureItem = createTestMediaItem("mature_watch", "Action Thriller", certification = "R", isAdult = false)
        db.upsertMediaBatch(listOf(kidItem, matureItem), markNewIfInserted = false)

        val profileId = "profile_kids_42"
        db.toggleWatchlist("kid_watch", profileId)
        db.toggleWatchlist("mature_watch", profileId)

        // Query watchlist for regular profile (isKids = false)
        val normalList = db.getWatchlist(profileId = profileId, isKids = false)
        assertEquals(2, normalList.size)

        // Query watchlist for kids profile (isKids = true)
        val kidsList = db.getWatchlist(profileId = profileId, isKids = true)
        assertEquals("Kids watchlist must strictly filter out non-kids certification", 1, kidsList.size)
        assertEquals("kid_watch", kidsList[0].dedupKey)
        assertEquals("G", kidsList[0].certification)
    }

    // =========================================================================
    // 2. ADULT PROGRESS REJECTION & PRIVACY TESTS
    // =========================================================================

    @Test
    fun testAdultPlaybackProgressRejection_ZeroDatabaseTracking() {
        val adultItem = createTestMediaItem("adult_title_1", "Private Adult Feature", certification = "R", isAdult = true)
        val familyItem = createTestMediaItem("family_title_1", "Family Adventure", certification = "PG", isAdult = false)
        db.upsertMediaBatch(listOf(adultItem, familyItem), markNewIfInserted = false)

        val profileId = "prof_privacy_test"

        // 1. Attempt to save progress on adult title
        val adultResult = db.savePlaybackProgress(
            dedupKey = "adult_title_1",
            positionMs = 120_000L,
            durationMs = 600_000L,
            profileId = profileId
        )
        assertFalse("savePlaybackProgress must return false for adult title", adultResult)

        // Verify zero rows in profile_media_state
        val countAdult = getRowCount(
            "SELECT COUNT(*) FROM profile_media_state WHERE profile_id = ? AND dedup_key = ?",
            arrayOf(profileId, "adult_title_1")
        )
        assertEquals("No state row must EVER be inserted for adult title", 0, countAdult)

        // 2. Normal non-adult title progress save succeeds
        val familyResult = db.savePlaybackProgress(
            dedupKey = "family_title_1",
            positionMs = 150_000L,
            durationMs = 600_000L,
            profileId = profileId
        )
        assertTrue("savePlaybackProgress must return true for regular title", familyResult)

        val countFamily = getRowCount(
            "SELECT COUNT(*) FROM profile_media_state WHERE profile_id = ? AND dedup_key = ?",
            arrayOf(profileId, "family_title_1")
        )
        assertEquals("Exactly 1 state row must be inserted for regular title", 1, countFamily)

        // 3. Continue watching must never return adult titles
        val cw = db.getContinueWatchingList(profileId = profileId, isKids = false)
        val cwKeys = cw.map { it.dedupKey }
        assertTrue("Continue watching includes regular title", cwKeys.contains("family_title_1"))
        assertFalse("Continue watching MUST NEVER include adult title", cwKeys.contains("adult_title_1"))
    }

    @Test
    fun testAdultKeywordDetection_IdentifiesAdultMarkers() {
        assertTrue(StreamVaultDatabase.checkIsAdult("Brazzers Live", "raw", "Movies", ""))
        assertTrue(StreamVaultDatabase.checkIsAdult("Title", "raw", "XXX Movies", ""))
        assertTrue(StreamVaultDatabase.checkIsAdult("Title", "raw", "Category", "Erotic|Drama"))
        assertTrue(StreamVaultDatabase.checkIsAdult("Late Night 18+", "raw", "VOD", ""))
        assertTrue(StreamVaultDatabase.checkIsAdult("Playboy Special", "raw", "General", ""))

        assertFalse(StreamVaultDatabase.checkIsAdult("Toy Story 4", "Toy.Story.4.2019", "Animation", "Family|Adventure"))
        assertFalse(StreamVaultDatabase.checkIsAdult("The Dark Knight", "Dark.Knight", "Action", "Action|Crime"))
    }

    // =========================================================================
    // 3. PIN LOCKOUT & LIFECYCLE TESTS
    // =========================================================================

    @Test
    fun testPinInitialState_RequiresSetupAndRejectsDefaults() {
        // No 0000 default!
        assertFalse("No custom PIN should exist initially", prefs.hasCustomParentalPin())
        assertFalse("PIN should not be configured initially", prefs.isPinConfigured())
        assertNull("PIN hash should be null initially", prefs.getPinHash())

        // Default '0000' and arbitrary inputs must fail verification
        assertFalse("Default '0000' must not verify when unset", prefs.verifyParentalPin("0000"))
        assertFalse("Arbitrary '1234' must not verify when unset", prefs.verifyParentalPin("1234"))
    }

    @Test
    fun testSetPinAndVerification_AllowsFirstTimeCreationAndVerifies() {
        // Setting invalid length should fail
        assertFalse("Non-4-digit PIN '12' should be rejected", prefs.setParentalPin(null, "12"))
        assertFalse("Non-4-digit PIN '12345' should be rejected", prefs.setParentalPin(null, "12345"))

        // First-time creation without currentPin succeeds
        assertTrue("Setting initial 4-digit PIN must succeed", prefs.setParentalPin(null, "8492"))
        assertTrue("PIN is now configured", prefs.hasCustomParentalPin())
        assertTrue("isPinConfigured is true", prefs.isPinConfigured())
        assertNotNull("PIN hash is non-null", prefs.getPinHash())

        // Verification checks
        assertTrue("Correct PIN '8492' must verify", prefs.verifyParentalPin("8492"))
        assertFalse("Incorrect PIN '0000' must fail", prefs.verifyParentalPin("0000"))
        assertFalse("Incorrect PIN '1234' must fail", prefs.verifyParentalPin("1234"))

        // Updating PIN requires current valid PIN
        assertFalse("Updating PIN with wrong current PIN must fail", prefs.setParentalPin("9999", "1111"))
        assertTrue("Updating PIN with correct current PIN must succeed", prefs.setParentalPin("8492", "1111"))
        assertTrue("New PIN '1111' now verifies", prefs.verifyParentalPin("1111"))
        assertFalse("Old PIN '8492' no longer verifies", prefs.verifyParentalPin("8492"))
    }

    @Test
    fun testFiveFailedAttempts_TriggerSixtySecondLockout() {
        assertTrue(prefs.setParentalPin(null, "7777"))

        val now = System.currentTimeMillis()

        // 4 failed attempts should not lock out
        for (i in 1..4) {
            assertFalse("Wrong attempt $i must fail", prefs.verifyParentalPin("0000"))
            assertTrue("Must not be locked out after $i attempts", prefs.getPinLockoutUntil() <= System.currentTimeMillis())
        }

        // 5th failed attempt triggers 60s lockout
        assertFalse("5th wrong attempt must fail", prefs.verifyParentalPin("0000"))
        val lockoutUntil = prefs.getPinLockoutUntil()
        assertTrue("Lockout must be set into the future (> now)", lockoutUntil > now + 50_000L)

        // Even the CORRECT PIN must be rejected during lockout!
        assertFalse("Correct PIN must be rejected while locked out", prefs.verifyParentalPin("7777"))
    }

    @Test
    fun testSignOut_ClearsPinHashLockoutAndActiveProfile() {
        assertTrue(prefs.setParentalPin(null, "3333"))
        prefs.setActiveProfileId("prof_user_99")

        // Trigger lockout
        for (i in 1..5) {
            prefs.verifyParentalPin("9999")
        }
        assertTrue("Lockout is active", prefs.getPinLockoutUntil() > System.currentTimeMillis())
        assertEquals("prof_user_99", prefs.getActiveProfileId())

        // Clear auth session (Sign out)
        prefs.clearAuthSession()

        // Verify everything is wiped clean
        assertFalse("PIN hash must be purged on sign-out", prefs.hasCustomParentalPin())
        assertNull("PIN hash must be null", prefs.getPinHash())
        assertEquals("PIN lockout must be cleared", 0L, prefs.getPinLockoutUntil())
        assertEquals("Active profile must be cleared", "", prefs.getActiveProfileId())
        assertFalse("Auth session must be false", prefs.hasActiveSession())
    }

    // =========================================================================
    // 4. ROUND 1 GUARDRAILS (Kids switch/delete PIN, detail/stream locks, restore, category retry)
    // =========================================================================

    private fun makeRouter(): AppApiRouter {
        val sync = CatalogSyncEngine(db, prefs, CoroutineScope(Dispatchers.IO))
        return AppApiRouter(context, db, prefs, sync)
    }

    @Test
    fun testKidsProfileSwitchAndDeleteRequireMasterPin() {
        prefs.setAuthToken("tok_test")
        prefs.setParentalPin(null, "5678")
        val adultPrimary = db.ensureDefaultProfile("Parent")
        val kidsProf = db.createProfile("Kiddo", "#10B981", "purple", true)!!
        prefs.setActiveProfileId(kidsProf.id)
        val router = makeRouter()

        val switchNoPin = JSONObject(router.handle("POST", "/api/profiles/switch", """{"id":"${adultPrimary.id}"}""", "Bearer tok_test"))
        assertFalse(switchNoPin.optBoolean("ok", true))
        assertTrue(switchNoPin.optBoolean("requirePin", false))

        val switchWrongPin = JSONObject(router.handle("POST", "/api/profiles/switch", """{"id":"${adultPrimary.id}","pin":"0000"}""", "Bearer tok_test"))
        assertFalse(switchWrongPin.optBoolean("ok", true))

        val delNoPin = JSONObject(router.handle("POST", "/api/profiles/delete", """{"id":"${kidsProf.id}"}""", "Bearer tok_test"))
        assertFalse(delNoPin.optBoolean("ok", true))
        assertTrue(delNoPin.optBoolean("requirePin", false))

        val switchOk = JSONObject(router.handle("POST", "/api/profiles/switch", """{"id":"${adultPrimary.id}","pin":"5678"}""", "Bearer tok_test"))
        assertTrue(switchOk.optBoolean("ok", false))

        prefs.setActiveProfileId(kidsProf.id)
        val delOk = JSONObject(router.handle("POST", "/api/profiles/delete", """{"id":"${kidsProf.id}","pin":"5678"}""", "Bearer tok_test"))
        assertTrue(delOk.optBoolean("ok", false))
        router.shutdown()
    }

    @Test
    fun testDetailRelatedProbeAndStreamUrlEnforceLocksAndExtension() {
        prefs.setAuthToken("tok_test")
        prefs.saveCredentials(XtreamCredentials(serverUrl = "http://iptv.example.com:8080", username = "u", password = "p"))
        prefs.setParentalPin(null, "4321")
        val adultProf = db.ensureDefaultProfile("Parent")
        val kidsProf = db.createProfile("Kids", "#10B981", "purple", true)!!
        db.upsertMediaBatch(
            listOf(
                createTestMediaItem("m_g", "Happy Film", "G", isAdult = false),
                createTestMediaItem("m_pg", "PG Film", "PG", isAdult = false),
                createTestMediaItem("m_adult", "Adult Film", "NC-17", isAdult = true),
                createTestMediaItem("m_extra", "Dance Clip", "", isAdult = false).copy(isExtra = true, categoryName = "Dance Mix")
            ),
            markNewIfInserted = false
        )
        db.upsertLiveChannels(listOf(LiveChannel("live_xxx", "Adult Live", "", "99", "XXX 18+")))
        val router = makeRouter()

        // Adult profile with vaults locked: detail/related/probe/stream-url block 18+ and Extras
        prefs.setActiveProfileId(adultProf.id)
        prefs.lockAllVaults()
        assertFalse(JSONObject(router.handle("GET", "/api/detail?dedupKey=m_adult", "", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("GET", "/api/related?dedupKey=m_extra", "", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("GET", "/api/probe-versions?dedupKey=m_adult", "", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("POST", "/api/stream-url", """{"kind":"movie","id":"stream_m_adult","ext":"mp4"}""", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("POST", "/api/stream-url", """{"kind":"live","id":"live_xxx"}""", "Bearer tok_test")).optBoolean("ok", true))

        // Extension allowlist ^[A-Za-z0-9]{1,8}$ rejects bad characters and overlong values
        assertFalse(JSONObject(router.handle("POST", "/api/stream-url", """{"kind":"movie","id":"stream_m_g","ext":"../evil"}""", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("POST", "/api/stream-url", """{"kind":"movie","id":"stream_m_g","ext":"mp4?x=1"}""", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("POST", "/api/stream-url", """{"kind":"movie","id":"stream_m_g","ext":"toolongext"}""", "Bearer tok_test")).optBoolean("ok", true))
        assertTrue(JSONObject(router.handle("POST", "/api/stream-url", """{"kind":"movie","id":"stream_m_g","ext":"mkv"}""", "Bearer tok_test")).optBoolean("ok", false))

        // Kids profile blocks PG on detail, related, probe-versions, and stream-url while allowing G
        prefs.setActiveProfileId(kidsProf.id)
        assertFalse(JSONObject(router.handle("GET", "/api/detail?dedupKey=m_pg", "", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("GET", "/api/related?dedupKey=m_pg", "", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("GET", "/api/probe-versions?dedupKey=m_pg", "", "Bearer tok_test")).optBoolean("ok", true))
        assertFalse(JSONObject(router.handle("POST", "/api/stream-url", """{"kind":"movie","id":"stream_m_pg","ext":"mp4"}""", "Bearer tok_test")).optBoolean("ok", true))
        assertTrue(JSONObject(router.handle("POST", "/api/stream-url", """{"kind":"movie","id":"stream_m_g","ext":"mp4"}""", "Bearer tok_test")).optBoolean("ok", false))
        router.shutdown()
    }

    @Test
    fun testPinRestoreOnlySetsMissingPin() {
        prefs.setAuthToken("tok_test")
        val router = makeRouter()

        // First restore on missing PIN succeeds (#9 requires valid 64-hex or pbkdf2 hash)
        val h1 = "a".repeat(64)
        val h2 = "b".repeat(64)
        val first = JSONObject(router.handle("POST", "/api/parental-pin", """{"action":"restore","pinHash":"$h1","pinSalt":"salt1234"}""", "Bearer tok_test"))
        assertTrue(first.optBoolean("success", false))
        assertEquals(h1, prefs.getPinHash())

        // Second restore must NOT overwrite existing PIN
        val second = JSONObject(router.handle("POST", "/api/parental-pin", """{"action":"restore","pinHash":"$h2","pinSalt":"salt5678"}""", "Bearer tok_test"))
        assertFalse(second.optBoolean("success", true))
        assertEquals(h1, prefs.getPinHash())
        router.shutdown()
    }

    @Test
    fun testCategoryMapFetchRetriesAndReturnsNullOnPersistentFailure() {
        val sync = CatalogSyncEngine(db, prefs, CoroutineScope(Dispatchers.IO))
        var attempts = 0
        val failed = sync.fetchCategoryMapWithRetry(
            url = "http://invalid.test/cat",
            maxAttempts = 3,
            backoffMs = 0L,
            sleepFn = {},
            fetchRaw = { attempts++; null }
        )
        assertEquals(3, attempts)
        assertNull(failed)

        var okAttempts = 0
        val recovered = sync.fetchCategoryMapWithRetry(
            url = "http://invalid.test/cat",
            maxAttempts = 3,
            backoffMs = 0L,
            sleepFn = {},
            fetchRaw = {
                okAttempts++
                if (okAttempts < 2) "{not-an-array}" else """[{"category_id":"9","category_name":"Action"}]"""
            }
        )
        assertEquals(2, okAttempts)
        assertEquals("Action", recovered?.get("9"))
    }

    @Test
    fun testPerProfileRatingsAndProgressStayIsolated() {
        val m = createTestMediaItem("iso_mov", "Isolated Title", certification = "PG", isAdult = false)
        db.upsertMediaBatch(listOf(m), markNewIfInserted = false)
        val p1 = db.createProfile("User One", "#7C3AED", "purple", false, requestedId = "prof_iso_1")!!
        val p2 = db.createProfile("User Two", "#059669", "purple", false, requestedId = "prof_iso_2")!!
        assertEquals("prof_iso_1", p1.id)
        assertEquals("prof_iso_2", p2.id)

        db.setUserStarRating("iso_mov", 4.0, p1.id)
        db.savePlaybackProgress("iso_mov", 600_000L, 600_000L, p1.id, explicitWatched = true)

        val globalItem = db.getItemByDedupKey("iso_mov")!!
        assertEquals(8.0, globalItem.rating, 0.01)
        assertFalse(globalItem.isWatched)

        val p2Item = db.getItemByDedupKey("iso_mov", p2.id)!!
        assertEquals(8.0, p2Item.rating, 0.01)
        assertEquals(0.0, p2Item.userRating, 0.01)
        assertFalse(p2Item.isWatched)

        val p1Item = db.getItemByDedupKey("iso_mov", p1.id)!!
        assertEquals(4.0, p1Item.userRating, 0.01)
        assertTrue(p1Item.isWatched)
    }

    @Test
    fun testExplicitSyncStatesLivePaginationAndUpdateCheck() {
        db.upsertMediaBatch(
            listOf(createTestMediaItem("sync_mov", "Sync Movie", certification = "PG", isAdult = false)),
            markNewIfInserted = false
        )
        db.upsertLiveChannels(
            listOf(
                LiveChannel("c1", "Ch 1", categoryName = "News"),
                LiveChannel("c2", "Ch 2", categoryName = "News"),
                LiveChannel("c3", "Ch 3", categoryName = "News"),
                LiveChannel("c4", "Ch 4", categoryName = "News")
            )
        )
        val router = makeRouter()

        val auth = "Bearer tok_test"
        val wlTrue = JSONObject(router.handle("POST", "/api/watchlist/toggle", """{"dedupKey":"sync_mov","inWatchlist":true}""", auth))
        assertTrue(wlTrue.optBoolean("inWatchlist", false))
        val wlStillTrue = JSONObject(router.handle("POST", "/api/watchlist/toggle", """{"dedupKey":"sync_mov","inWatchlist":true}""", auth))
        assertTrue(wlStillTrue.optBoolean("inWatchlist", false))

        val pId = JSONObject(router.handle("GET", "/api/profiles", "", auth)).getString("activeProfileId")
        JSONObject(router.handle("POST", "/api/progress", """{"dedupKey":"sync_mov","positionMs":0,"durationMs":600000,"isWatched":true}""", auth))
        assertTrue(db.getItemByDedupKey("sync_mov", pId)!!.isWatched)
        JSONObject(router.handle("POST", "/api/progress", """{"dedupKey":"sync_mov","positionMs":5000,"durationMs":600000,"isWatched":false}""", auth))
        assertFalse(db.getItemByDedupKey("sync_mov", pId)!!.isWatched)

        JSONObject(router.handle("POST", "/api/rate", """{"dedupKey":"sync_mov","rating":5}""", auth))
        assertEquals(5.0, db.getItemByDedupKey("sync_mov", pId)!!.userRating, 0.01)
        JSONObject(router.handle("POST", "/api/rate", """{"dedupKey":"sync_mov","rating":0}""", auth))
        assertEquals(0.0, db.getItemByDedupKey("sync_mov", pId)!!.userRating, 0.01)

        val livePage = JSONObject(router.handle("GET", "/api/live?tab=ALL&limit=2&offset=1", "", auth))
        assertEquals(2, livePage.getJSONArray("channels").length())
        assertEquals(4, livePage.getInt("totalMatched"))
        assertTrue(livePage.getBoolean("hasMore"))

        assertTrue(router.isVersionNewer("2.10.0", "2.9.2"))
        assertFalse(router.isVersionNewer("2.9.2", "2.9.2"))
        assertFalse(router.isVersionNewer("2.9.1", "2.9.2"))
        router.shutdown()
    }

    @Test
    fun testDbBackupAndSafetyNetOnUpgrade() {
        db.upsertMediaBatch(listOf(createTestMediaItem("bak_mov", "Backup Film", "G", false)), markNewIfInserted = false)
        db.onUpgrade(db.writableDatabase, 3, 4)
        val dir = java.io.File(context.filesDir, "db_backups")
        val backups = dir.listFiles()?.filter { it.name.endsWith(".bak") } ?: emptyList()
        assertTrue("Migration must create a backup file", backups.isNotEmpty())
        assertNotNull(db.getItemByDedupKey("bak_mov"))
    }

    @Test
    fun testWholeWordAdultAndTmdbImdbFlags() {
        assertFalse(StreamVaultDatabase.checkIsAdult("Young Adult", "Young Adult (2011)", "Comedy", "Drama"))
        assertFalse(StreamVaultDatabase.checkIsAdult("Naughty or Nice", "Naughty or Nice (2012)", "Holiday", "Comedy"))
        assertTrue(StreamVaultDatabase.checkIsAdult("Innocent Title", "Innocent Title", "Drama", "Drama", tmdbAdult = true))
        assertTrue(StreamVaultDatabase.checkIsAdult("Innocent Title", "Innocent Title", "Drama", "Drama", imdbIsAdult = true))
        assertTrue(StreamVaultDatabase.checkIsAdult("Title", "Title", "Adult 18+", "Drama"))
    }

    @Test
    fun testKidsRegionalCertsAndParentAllowlist() {
        assertEquals("U", ContentCertifications.normalizeAllAgesCertification("FR", "U"))
        assertEquals("G", ContentCertifications.normalizeAllAgesCertification("BR", "L"))
        assertNull(ContentCertifications.normalizeAllAgesCertification("US", "PG"))

        val pg = createTestMediaItem("pg_allow", "Family PG Movie", certification = "PG", isAdult = false)
        val adult = createTestMediaItem("xxx_nope", "Private Adult", certification = "R", isAdult = true)
        db.upsertMediaBatch(listOf(pg, adult), markNewIfInserted = false)

        assertFalse(db.isKidsAllowed("pg_allow"))
        val router = makeRouter()
        val auth = "Bearer tok_test"
        val res = JSONObject(router.handle("POST", "/api/kids/allowlist", """{"dedupKey":"pg_allow","allowed":true}""", auth))
        assertTrue(res.optBoolean("ok", false))
        assertTrue(db.isKidsAllowed("pg_allow"))

        val kids = db.queryMedia(SuperFilterState(), isKids = true)
        assertTrue(kids.any { it.dedupKey == "pg_allow" })
        assertFalse(db.allowTitleForKids("xxx_nope"))
        router.shutdown()
    }

    @Test
    fun testSearchAccentFoldingLikeEscapingAndOnlineSubtitlesFilter() {
        val amelie = createTestMediaItem("amelie_2001", "Amélie", certification = "R", isAdult = false).copy(
            cast = listOf("Audrey_Tautou"),
            director = "100% RealDirector",
            tmdbId = 194,
            hasOnlineSubtitles = false
        )
        val decoy = createTestMediaItem("decoy_1", "Plain Film", certification = "R", isAdult = false).copy(
            cast = listOf("AudreyXTautou"),
            director = "100XYZ RealDirector",
            tmdbId = 550,
            hasOnlineSubtitles = false
        )
        db.upsertMediaBatch(listOf(amelie, decoy), markNewIfInserted = false)

        val accentHits = db.queryMedia(SuperFilterState(searchQuery = "amelie"))
        assertEquals(listOf("amelie_2001"), accentHits.map { it.dedupKey })

        val actorHits = db.queryMedia(SuperFilterState(actorFilter = "Audrey_Tautou"))
        assertEquals(listOf("amelie_2001"), actorHits.map { it.dedupKey })

        val dirHits = db.queryMedia(SuperFilterState(directorFilter = "100%"))
        assertEquals(listOf("amelie_2001"), dirHits.map { it.dedupKey })

        val onlineSubsHits = db.queryMedia(SuperFilterState(subtitleFilterMode = SubtitleFilterMode.ONLINE_AVAILABLE))
        assertTrue("TMDB id alone must not satisfy ONLINE_AVAILABLE", onlineSubsHits.isEmpty())
    }

    @Test
    fun testPerEpisodeProgressProfileLangAndSubtitleOffsetPersistence() {
        val router = makeRouter()
        val auth = "Bearer tok_test"
        val pId = JSONObject(router.handle("GET", "/api/profiles", "", auth)).getString("activeProfileId")

        val ep1 = com.streamvault.tv.data.SeriesEpisode("ep_1", "ser_1", 1, 1, "Pilot", "", 1800, "mkv", "", 100L)
        val ep2 = com.streamvault.tv.data.SeriesEpisode("ep_2", "ser_1", 1, 2, "Second", "", 1800, "mkv", "", 200L)
        val series = createTestMediaItem("ser_show", "Show", "TV-G", false).copy(
            mediaType = com.streamvault.tv.data.MediaType.SERIES,
            primaryStreamId = "ser_1"
        )
        db.upsertMediaBatch(listOf(series), markNewIfInserted = false)
        db.saveSeriesEpisodes("ser_1", listOf(ep1, ep2))

        val saveRes = JSONObject(router.handle(
            "POST",
            "/api/progress",
            """{"dedupKey":"ser_show","episodeId":"ep_2","positionMs":45000,"durationMs":1800000}""",
            auth
        ))
        assertTrue(saveRes.optBoolean("ok", false))
        val det = JSONObject(router.handle("GET", "/api/detail?dedupKey=ser_show", "", auth))
        val detItem = det.getJSONObject("item")
        assertEquals("ep_2", detItem.optString("lastEpisodeId"))
        assertEquals(45000L, detItem.getJSONObject("episodeProgress").getJSONObject("ep_2").getLong("resumePositionMs"))

        // 92% marks watched
        router.handle("POST", "/api/progress", """{"dedupKey":"ser_show","episodeId":"ep_2","positionMs":1660000,"durationMs":1800000}""", auth)
        assertTrue(db.getEpisodeProgressMap(listOf("ep_2"), pId)["ep_2"]!!.isWatched)

        // Per-profile audio/sub prefs & subtitle offset
        router.handle("POST", "/api/profiles/update", """{"id":"$pId","preferredAudioLang":"ur","preferredSubLang":"en","subtitlesDisabled":false}""", auth)
        assertEquals("ur", prefs.getProfilePreferredAudioLang(pId))
        assertEquals("en", prefs.getProfilePreferredSubLang(pId))

        prefs.setSubtitleOffsetMs("ser_show::ep_2", -1500L)
        assertEquals(-1500L, prefs.getSubtitleOffsetMs("ser_show::ep_2"))
        router.shutdown()
    }

    @Test
    fun testPbkdf2PinUpgradeAndZeroHashLeakToUi() {
        val router = makeRouter()
        val auth = "Bearer tok_test"

        // Simulate legacy SHA-256 hash stored on disk
        val salt = prefs.getPinSalt()
        val legacyHash = com.streamvault.tv.data.PinCrypto.hashPinLegacySha256("1234", salt)
        assertTrue(prefs.restorePinHash(legacyHash, salt))
        assertEquals(legacyHash, prefs.getPinHash())

        // Verify once -> succeeds AND transparently upgrades hash to PBKDF2
        assertTrue(prefs.verifyParentalPin("1234"))
        val upgraded = prefs.getPinHash()!!
        assertTrue("Hash must upgrade to pbkdf2:v1", upgraded.startsWith("pbkdf2:v1:100000:"))
        assertTrue(prefs.verifyParentalPin("1234"))

        // /api/parental-pin status/set_pin must never return pinHash or pinSalt to WebView
        val st = JSONObject(router.handle("POST", "/api/parental-pin", """{"action":"status"}""", auth))
        assertTrue(st.optBoolean("hasCustomPin", false))
        assertFalse("UI must never receive pinHash", st.has("pinHash"))
        assertFalse("UI must never receive pinSalt", st.has("pinSalt"))
        router.shutdown()
    }

    // =========================================================================
    // Helper Methods
    // =========================================================================

    private fun createTestMediaItem(
        dedupKey: String,
        title: String,
        certification: String,
        isAdult: Boolean
    ): MediaItem {
        return MediaItem(
            dedupKey = dedupKey,
            primaryStreamId = "stream_$dedupKey",
            cleanTitle = title,
            rawTitle = title,
            certification = certification,
            isAdult = isAdult,
            mediaType = MediaType.MOVIE,
            year = 2024,
            rating = 8.0,
            categoryName = if (isAdult) "Adult 18+" else "Movies"
        )
    }

    private fun getRowCount(sql: String, args: Array<String>): Int {
        db.readableDatabase.rawQuery(sql, args).use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getInt(0)
            }
        }
        return 0
    }
}
