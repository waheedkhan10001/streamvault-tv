package com.streamvault.tv.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * High-performance In-App API Router for StreamVault TV.
 * Serves the identical /api REST contracts that tv-ui.html expects,
 * executing directly on the TCL 55P635 (Android TV 11) using SQLite and memory-safe streaming.
 */
class AppApiRouter(
    private val context: Context,
    private val db: StreamVaultDatabase,
    private val prefs: PreferencesManager,
    private val syncEngine: CatalogSyncEngine
) {

    /** Times every request; anything slower than 400 ms is written to the problem report so lag can be traced to its cause. */
    fun handle(method: String, fullPath: String, bodyStr: String, authHeader: String? = null): String {
        val t0 = System.currentTimeMillis()
        try {
            return handleInner(method, fullPath, bodyStr, authHeader)
        } finally {
            val ms = System.currentTimeMillis() - t0
            val pathOnly = fullPath.substringBefore("?")
            if (!pathOnly.startsWith("/api/pack/poster/")) DiagStats.request(method, pathOnly, ms)
            if (ms >= 400 && pathOnly != "/api/diag/js") DiagLog.add("Slow request: $method ${pathOnly.take(60)} took $ms ms")
        }
    }

    private fun handleInner(method: String, fullPath: String, bodyStr: String, authHeader: String? = null): String {
        val path = if (fullPath.contains("?")) fullPath.substringBefore("?") else fullPath
        val queryString = if (fullPath.contains("?")) fullPath.substringAfter("?") else ""
        val queryParams = parseQueryParams(queryString)

        // Anything the person causes counts as activity; the screen's own status polling does not.
        if (path != "/api/state" && path != "/api/sync/status" && path != "/api/progress" && path != "/api/diag/js") prefs.noteUiActivity()

        val token = authHeader?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
        val hasSession = !token.isNullOrBlank() || prefs.hasActiveSession()

        // 6. Enforce in the native router too:
        // /api/playlists*, /api/save-credentials, /api/sync-now, /api/profiles* return 401 when there is no session.
        val isProtected = path.startsWith("/api/playlists") ||
                path == "/api/save-credentials" ||
                path == "/api/verify-credentials" ||
                path == "/api/sync-now" ||
                path == "/api/clear-playlist" ||
                path.startsWith("/api/kids/allowlist") ||
                path.startsWith("/api/profiles")

        if (isProtected && !hasSession) {
            return """{"error":"Unauthorized - No active session","status":401,"ok":false}"""
        }

        return try {
            when {
                // 0. Session & Cloud Auth endpoints
                method == "POST" && (path == "/api/session" || path == "/api/auth/session") -> handleSetSession(bodyStr)
                (method == "DELETE" && (path == "/api/session" || path == "/api/auth/session")) ||
                    (method == "POST" && path == "/api/auth/signout") -> handleSignOut()

                // 1. App State Endpoint
                method == "GET" && path == "/api/pack/status" -> packStatusJson()
                method == "POST" && path == "/api/pack/start" -> startPackDownload()
                method == "GET" && path == "/api/state" -> handleGetState()

                // 2. Home Catalog Rows
                method == "GET" && path == "/api/home" -> handleGetHome()

                // 3. Super-Filter & Catalog Query
                (method == "POST" || method == "GET") && path == "/api/query" -> handleQuery(bodyStr, queryParams)

                // 4. Watchlist
                method == "GET" && path == "/api/watchlist" -> handleGetWatchlist()
                method == "POST" && (path == "/api/watchlist/toggle" || path == "/api/toggle-item") -> handleToggleWatchlist(bodyStr)

                // 5. Watched Toggle
                method == "POST" && path == "/api/watched/toggle" -> handleToggleWatched(bodyStr)

                // 6. Playback Progress
                method == "POST" && path == "/api/progress" -> handleSaveProgress(bodyStr)

                // 7. Star Rating
                method == "POST" && path == "/api/rate" -> handleSaveRate(bodyStr)

                // 8. Media Details (Movie / Series + Episodes + More Like This)
                method == "GET" && path == "/api/detail" -> handleGetDetail(queryParams)
                method == "GET" && path == "/api/probe-versions" -> handleProbeVersions(queryParams)
                method == "GET" && path == "/api/related" -> handleGetRelated(queryParams)

                // 9. Live TV & EPG (#41)
                method == "GET" && path == "/api/live" -> handleGetLive(queryParams)
                method == "GET" && path == "/api/epg" -> handleGetEpg(queryParams)
                method == "POST" && path == "/api/epg/refresh" -> handleRefreshEpg(bodyStr)
                method == "POST" && path == "/api/diag/js" -> handleDiagFromScreen(bodyStr)
                method == "GET" && path == "/api/latest" -> handleGetLatest()
                method == "POST" && path == "/api/live/favorite" -> handleToggleLiveFavorite(bodyStr)

                // 10. Search History
                method == "GET" && path == "/api/search-history" -> handleGetSearchHistory()
                method == "POST" && path == "/api/search-history" -> handleAddSearchHistory(bodyStr)
                method == "POST" && path == "/api/search-history/delete" -> handleDeleteSearchHistory(bodyStr)
                method == "POST" && path == "/api/search-history/clear" -> handleClearSearchHistory()

                // 11. Parental Controls & PIN
                method == "POST" && (path == "/api/parental-pin" || path == "/api/parental-control") -> handleParentalPin(bodyStr)

                // 12. Save Credentials & Trigger Sync
                method == "POST" && path == "/api/verify-credentials" -> handleVerifyCredentials(bodyStr)
                method == "POST" && path == "/api/save-credentials" -> handleSaveCredentials(bodyStr)

                // 12b. Stream address (built here so the password never leaves the TV engine)
                method == "POST" && path == "/api/stream-url" -> handleStreamUrl(bodyStr)

                // 13. Trigger Sync Now
                method == "POST" && path == "/api/sync-now" -> handleSyncNow()
                method == "POST" && path == "/api/clear-playlist" -> handleClearPlaylist()
                method == "POST" && path == "/api/clear-crash" -> { prefs.lastCrash = null; """{"ok":true}""" }
                method == "POST" && path == "/api/catalog/pull-cloud" -> handlePullCloudCatalog()
                method == "GET" && path == "/api/sync/status" -> handleGetSyncStatus()
                method == "GET" && path == "/api/diag" -> handleGetDiag()
                method == "GET" && path == "/api/check-update" -> handleCheckUpdate()

                // 14. Factory Reset
                method == "POST" && path == "/api/factory-reset" -> handleFactoryReset()

                // 15. Playlists Management
                method == "GET" && path == "/api/playlists" -> handleGetPlaylists()
                method == "POST" && path == "/api/playlists" -> handleAddPlaylist(bodyStr)
                method == "PUT" && path.startsWith("/api/playlists") -> handleUpdatePlaylist(bodyStr)
                method == "DELETE" && path.startsWith("/api/playlists") -> handleDeletePlaylist(path)

                // 16. Profiles Management (Native Room/SQLite + Scoped Data)
                method == "GET" && path == "/api/profiles" -> handleGetProfiles()
                method == "POST" && path == "/api/profiles/create" -> handleCreateProfile(bodyStr)
                method == "POST" && path == "/api/profiles/update" -> handleUpdateProfile(bodyStr)
                method == "POST" && path == "/api/profiles/delete" -> handleDeleteProfile(bodyStr)
                method == "POST" && path == "/api/profiles/switch" -> handleSwitchProfile(bodyStr)
                method == "GET" && path == "/api/kids/allowlist" -> handleGetKidsAllowlist()
                method == "POST" && path == "/api/kids/allowlist" -> handleSetKidsAllowlist(bodyStr)

                else -> """{"error":"Endpoint not found","path":"$path"}"""
            }
        } catch (e: Exception) {
            """{"error":"Internal error: ${e.message}","ok":false}"""
        }
    }

    private fun getActiveUserProfile(): UserProfile {
        val activeId = prefs.getActiveProfileId()
        val profiles = db.getProfiles(prefs.getAccountDisplayName())
        val found = if (activeId.isNotBlank()) profiles.find { it.id == activeId } else null
        if (found != null) return found
        val primary = profiles.find { it.isPrimary } ?: profiles.first()
        prefs.setActiveProfileId(primary.id)
        return primary
    }

    // ---- Enrichments pack: one big download before "Ready" (see PackManager)
    val packManager: PackManager by lazy { PackManager(context, prefs) }
    private val packRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val validExtRegex = Regex("^[A-Za-z0-9]{1,8}$")
    private val seriesPool = java.util.concurrent.Executors.newFixedThreadPool(2) { r -> Thread(r, "sv-series").apply { isDaemon = true } }
    private val seriesRefreshInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun shutdown() {
        seriesPool.shutdownNow()
    }

    private fun blockedReasonFor(flags: StreamVaultDatabase.ItemAccessFlags, activeProf: UserProfile): String? {
        if (activeProf.isKids && !flags.isKidsAllowed) return "This title is not available in Kids mode."
        if (flags.isAdult && (activeProf.isKids || !prefs.isAdultVaultUnlocked())) return "18+ Vault is locked."
        if (flags.isExtra && (activeProf.isKids || !prefs.isExtrasUnlocked())) return "Extras Vault is locked."
        return null
    }

    private fun packStatusJson(): String {
        val st = packManager.currentStatus()
        val installed = packManager.installedVersion()
        val o = st.toJson()
        o.put("ready", installed != null)
        o.put("installedVersion", installed ?: JSONObject.NULL)
        o.put("running", packRunning.get())
        return o.toString()
    }

    private fun startPackDownload(): String {
        if (packRunning.compareAndSet(false, true)) {
            Thread({
                PackSyncForegroundService.start(context, "Downloading catalogue pack...")
                try {
                    if (packManager.downloadAndInstall()) {
                        PackSyncForegroundService.update(context, "Applying catalogue enrichment...")
                        syncEngine.startBackgroundTmdbEnrichment()
                    }
                } finally {
                    packRunning.set(false)
                    PackSyncForegroundService.stop(context)
                }
            }, "pack-download").also { it.isDaemon = true }.start()
        }
        return packStatusJson()
    }

    private fun handleGetState(): String {
        val creds = prefs.loadCredentials()
        val (enriched, total) = db.getEnrichmentCountsCached()
        val syncState = syncEngine.syncState.value
        val activeProf = getActiveUserProfile()
        val allProfiles = db.getProfiles(prefs.getAccountDisplayName())

        val credsObj = JSONObject().apply {
            put("playlistName", creds.playlistName)
            put("serverUrl", creds.serverUrl)
            put("username", creds.username)
            put("hasPassword", creds.password.isNotBlank())
            val primaryDisplayName = prefs.getAccountDisplayName().ifBlank { creds.playlistName.ifBlank { "User" } }
            put("displayName", primaryDisplayName)
        }

        val parentalObj = JSONObject().apply {
            put("isLocked", prefs.isParentalLocked())
            put("showAdult", prefs.isAdultVaultUnlocked())
            put("showExtras", prefs.isExtrasUnlocked())
            put("hasCustomPin", prefs.hasCustomParentalPin())
        }

        val syncObj = buildSyncObj()

        val smartRowsArr = JSONArray()
        for (sr in db.getPinnedSmartRows()) {
            smartRowsArr.put(JSONObject().apply {
                put("id", sr.id)
                put("title", sr.title)
            })
        }

        val profArr = JSONArray()
        for (p in allProfiles) {
            profArr.put(p.toJson())
        }

        return JSONObject().apply {
            put("appVersion", com.streamvault.tv.BuildConfig.VERSION_NAME)
            put("credentials", credsObj)
            put("parentalControl", parentalObj)
            put("syncStatus", syncObj)
            put("remoteSearchQuery", prefs.remoteSearchCommand.value ?: "")
            put("pinnedSmartRows", smartRowsArr)
            put("totalCatalogCount", total)
            put("lastCrash", prefs.lastCrash ?: JSONObject.NULL)
            put("totalLiveCount", db.countLiveChannels())
            put("localIpUrl", "http://127.0.0.1:8765/phone")
            put("activeProfile", activeProf.toJson())
            put("profiles", profArr)
        }.toString()
    }

    private class HomeLists(
        val allMovies: List<MediaItem>, val trending: List<MediaItem>, val hollywood: List<MediaItem>,
        val regional: List<MediaItem>, val action: List<MediaItem>, val acclaimed: List<MediaItem>
    )
    @Volatile private var homeCache: Triple<String, Long, HomeLists>? = null

    /** The Home rows are remembered for a few minutes (they take seconds to work out on the TV); "Continue Watching" stays live. */
    private fun homeLists(prof: UserProfile): HomeLists {
        val (enr, _) = db.getEnrichmentCountsCached()
        val key = "${prof.id}|${prof.isKids}|${enr / 2000}|${prefs.lastFullSyncTimestamp}"
        val c = homeCache
        if (c != null && c.first == key && System.currentTimeMillis() - c.second < 3 * 60 * 1000L) return c.third
        fun q(name: String, f: SuperFilterState, limit: Int): List<MediaItem> {
            val t = System.currentTimeMillis()
            val r = db.queryMedia(filter = f, limit = limit, profileId = prof.id, isKids = prof.isKids, isAdultVaultUnlocked = false, isVaultTab = false)
            DiagStats.homeRow(name, System.currentTimeMillis() - t)
            return r
        }
        val out = HomeLists(
            q("row all-movies 60", SuperFilterState(minRating = 6.0, sortBy = SortOption.RELEASE_YEAR_DESC), 60),
            q("row trending 10", SuperFilterState(minRating = 6.8, sortBy = SortOption.RATING_DESC, minVotes = 100), 10),
            q("row hollywood 28", SuperFilterState(selectedLanguages = setOf("English", "Multi-Audio"), minRating = 6.0, sortBy = SortOption.RELEASE_YEAR_DESC), 28),
            q("row regional 28", SuperFilterState(selectedLanguages = setOf("Hindi", "Urdu", "Punjabi", "Tamil", "Telugu", "Multi-Audio"), sortBy = SortOption.RELEASE_YEAR_DESC), 28),
            q("row action 24", SuperFilterState(includedGenres = setOf("Action", "Thriller"), minRating = 6.5, sortBy = SortOption.RATING_DESC), 24),
            q("row acclaimed 24", SuperFilterState(minRating = 8.0, sortBy = SortOption.RATING_DESC, minVotes = 100), 24)
        )
        homeCache = Triple(key, System.currentTimeMillis(), out)
        return out
    }

    private fun handleGetHome(): String {
        val activeProf = getActiveUserProfile()
        val tc = System.currentTimeMillis()
        val continueWatching = db.getContinueWatchingList(profileId = activeProf.id, isKids = activeProf.isKids, limit = 30)
        DiagStats.homeRow("row continue-watching", System.currentTimeMillis() - tc)
        val lists = homeLists(activeProf)
        val allMovies = lists.allMovies
        val trending = lists.trending
        val hollywood = lists.hollywood
        val regional = lists.regional
        val actionThrillers = lists.action
        val criticallyAcclaimed = lists.acclaimed

        val heroItem = hollywood.firstOrNull { it.backdropUrl.isNotBlank() && it.plot.isNotBlank() }
            ?: trending.firstOrNull { it.backdropUrl.isNotBlank() }
            ?: allMovies.firstOrNull()

        val rowsArr = JSONArray()

        if (continueWatching.isNotEmpty()) {
            rowsArr.put(JSONObject().apply {
                put("title", "Continue Watching")
                put("subtitle", "Resume from your exact timestamp")
                put("items", mediaListToJsonArray(continueWatching))
            })
        }

        if (trending.isNotEmpty()) {
            rowsArr.put(JSONObject().apply {
                put("title", "Top 10 Trending Today")
                put("subtitle", "")
                put("items", mediaListToJsonArray(trending))
            })
        }

        if (hollywood.isNotEmpty()) {
            rowsArr.put(JSONObject().apply {
                put("title", "Hollywood Blockbusters")
                put("subtitle", "")
                put("items", mediaListToJsonArray(hollywood))
            })
        }

        if (regional.isNotEmpty()) {
            rowsArr.put(JSONObject().apply {
                put("title", "Bollywood & Regional Cinema")
                put("subtitle", "")
                put("items", mediaListToJsonArray(regional))
            })
        }

        if (actionThrillers.isNotEmpty()) {
            rowsArr.put(JSONObject().apply {
                put("title", "Action & Thrillers")
                put("subtitle", "")
                put("items", mediaListToJsonArray(actionThrillers))
            })
        }

        if (criticallyAcclaimed.isNotEmpty()) {
            rowsArr.put(JSONObject().apply {
                put("title", "Critically Acclaimed (8.0+)")
                put("subtitle", "")
                put("items", mediaListToJsonArray(criticallyAcclaimed))
            })
        }

        return JSONObject().apply {
            put("hero", heroItem?.let { mediaItemToJson(it) } ?: JSONObject.NULL)
            put("rows", rowsArr)
        }.toString()
    }

    private fun handleQuery(bodyStr: String, queryParams: Map<String, String>): String {
        val parsed = runCatching { JSONObject(bodyStr.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val filterObj = parsed.optJSONObject("filter") ?: parsed

        val searchQuery = filterObj.optString("searchQuery", queryParams["q"] ?: "")
        val mediaTypeStr = filterObj.optString("mediaTypeFilter", queryParams["mediaType"] ?: "")
        val mediaType = when (mediaTypeStr.uppercase(Locale.ROOT)) {
            "SERIES" -> MediaType.SERIES
            "MOVIE" -> MediaType.MOVIE
            else -> null
        }

        val minRating = filterObj.optDouble("minRating", queryParams["minRating"]?.toDoubleOrNull() ?: 0.0)
        val minVotes = filterObj.optInt("minVotes", queryParams["minVotes"]?.toIntOrNull() ?: 0)
        val limit = parsed.optInt("limit", filterObj.optInt("limit", 120)).coerceIn(1, 500)
        val offset = parsed.optInt("offset", filterObj.optInt("offset", 0)).coerceAtLeast(0)

        fun stringSet(key: String): Set<String> {
            val out = linkedSetOf<String>()
            val arr = filterObj.optJSONArray(key)
            if (arr != null) for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it.isNotBlank() }?.let { out.add(it) }
            return out
        }
        fun intOrNull(key: String): Int? = if (filterObj.isNull(key) || !filterObj.has(key)) null else filterObj.optInt(key, 0).takeIf { it > 0 }

        val incGenres = stringSet("includedGenres")
        val excGenres = stringSet("excludedGenres")
        val languages = stringSet("selectedLanguages")
        val matchAll = filterObj.optBoolean("matchAllIncludedGenres", true)
        val quality = filterObj.optString("qualityFilter", "").takeIf { it.isNotBlank() && it != "null" }
        val decade = intOrNull("decade")
        val exactYear = intOrNull("yearFilter")
        // Studio / category chip (18+ Vault) is matched against the title/plot/cast text
        val category = filterObj.optString("categoryFilter", "").takeIf { it.isNotBlank() && it != "null" }
        val fullSearch = listOfNotNull(searchQuery.takeIf { it.isNotBlank() }, category).joinToString(" ")

        val sortStr = filterObj.optString("sortBy", "RELEASE_YEAR_DESC")
        val sortOption = when (sortStr) {
            "RATING_DESC" -> SortOption.RATING_DESC
            "TITLE_ASC" -> SortOption.TITLE_ASC
            "RANDOM" -> SortOption.RANDOM
            "ADDED_DESC", "NEWLY_ADDED" -> SortOption.NEWLY_ADDED
            else -> SortOption.RELEASE_YEAR_DESC
        }

        val filter = SuperFilterState(
            searchQuery = fullSearch,
            mediaTypeFilter = mediaType,
            includedGenres = incGenres,
            excludedGenres = excGenres,
            matchAllIncludedGenres = matchAll,
            selectedLanguages = languages,
            minYear = if (decade == null) exactYear else null,
            maxYear = if (decade == null) exactYear else null,
            decade = decade,
            minRating = minRating,
            qualityFilter = quality,
            sortBy = sortOption,
            minVotes = minVotes
        )

        val activeProf = getActiveUserProfile()
        val isVaultTab = parsed.optBoolean("adultOnly", false) || queryParams["tab"] == "VAULT_18"
        val isExtrasTab = parsed.optBoolean("extrasOnly", false) || queryParams["tab"] == "EXTRAS"

        val total = IntArray(1)
        val items = db.queryMedia(
            filter = filter,
            limit = limit,
            profileId = activeProf.id,
            isKids = activeProf.isKids,
            isAdultVaultUnlocked = prefs.isAdultVaultUnlocked(),
            isVaultTab = isVaultTab,
            isExtrasUnlocked = prefs.isExtrasUnlocked(),
            isExtrasTab = isExtrasTab,
            offset = offset,
            totalOut = total
        )
        return JSONObject().apply {
            put("ok", true)
            put("items", mediaListToJsonArray(items))
            put("totalCount", items.size)
            put("totalMatched", total[0])
            put("hasMore", offset + items.size < total[0])
        }.toString()
    }

    private fun handleGetWatchlist(): String {
        val activeProf = getActiveUserProfile()
        val items = db.getWatchlist(profileId = activeProf.id, isKids = activeProf.isKids)
        return JSONObject().apply {
            put("ok", true)
            put("items", mediaListToJsonArray(items))
        }.toString()
    }

    private fun handleToggleWatchlist(bodyStr: String): String {
        val activeProf = getActiveUserProfile()
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val dedupKey = obj.optString("dedupKey", obj.optString("id", ""))
        val inWatchlist = if (obj.has("inWatchlist") && !obj.isNull("inWatchlist")) {
            db.setWatchlistState(dedupKey = dedupKey, inWatchlist = obj.optBoolean("inWatchlist"), profileId = activeProf.id)
        } else {
            db.toggleWatchlist(dedupKey = dedupKey, profileId = activeProf.id)
        }
        return JSONObject().apply {
            put("ok", true)
            put("inWatchlist", inWatchlist)
        }.toString()
    }

    private fun handleToggleWatched(bodyStr: String): String {
        val activeProf = getActiveUserProfile()
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val dedupKey = obj.optString("dedupKey", obj.optString("id", ""))
        val isWatched = if (obj.has("isWatched") && !obj.isNull("isWatched")) {
            db.setWatchedState(dedupKey = dedupKey, isWatched = obj.optBoolean("isWatched"), profileId = activeProf.id)
        } else {
            db.toggleWatched(dedupKey = dedupKey, profileId = activeProf.id)
        }
        return JSONObject().apply {
            put("ok", true)
            put("isWatched", isWatched)
        }.toString()
    }

    private fun handleSaveProgress(bodyStr: String): String {
        val activeProf = getActiveUserProfile()
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val dedupKey = obj.optString("dedupKey")
        val episodeId = obj.optString("episodeId", "").trim()
        val positionMs = obj.optLong("positionMs", obj.optLong("position", 0L))
        val durationMs = obj.optLong("durationMs", obj.optLong("duration", 0L))
        val explicitWatched = if (obj.has("isWatched") && !obj.isNull("isWatched")) obj.optBoolean("isWatched") else null
        if (dedupKey.isNotBlank()) {
            val ok = db.savePlaybackProgress(
                dedupKey = dedupKey,
                positionMs = positionMs,
                durationMs = durationMs,
                profileId = activeProf.id,
                explicitWatched = explicitWatched
            )
            if (!ok) {
                return """{"ok":false,"error":"Progress recording rejected for adult content"}"""
            }
            if (episodeId.isNotBlank()) {
                db.saveEpisodeProgress(
                    episodeId = episodeId,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    profileId = activeProf.id,
                    explicitWatched = explicitWatched
                )
            }
        }
        return """{"ok":true}"""
    }

    private fun handleSaveRate(bodyStr: String): String {
        val activeProf = getActiveUserProfile()
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val dedupKey = obj.optString("dedupKey")
        val rating = obj.optDouble("rating", obj.optDouble("stars", 0.0))
        if (dedupKey.isNotBlank() && rating >= 0.0) {
            db.setUserStarRating(dedupKey = dedupKey, starRating = rating, profileId = activeProf.id)
        }
        return """{"ok":true}"""
    }

    private fun handleGetDetail(queryParams: Map<String, String>): String {
        val activeProf = getActiveUserProfile()
        val dedupKey = queryParams["dedupKey"] ?: queryParams["id"] ?: ""
        val item = db.getItemByDedupKey(dedupKey, profileId = activeProf.id) ?: return """{"ok":false,"error":"Item not found"}"""
        val accessFlags = db.getItemAccessFlags(dedupKey)
        if (accessFlags != null) {
            blockedReasonFor(accessFlags, activeProf)?.let { reason ->
                return JSONObject().apply { put("ok", false); put("error", reason) }.toString()
            }
        } else if (activeProf.isKids) {
            return """{"ok":false,"error":"This title is not available in Kids mode."}"""
        }
        // fast=1: the screen draws at once; "More Like This" comes from /api/related a moment later
        val mlt = if (queryParams["fast"] == "1") emptyList() else db.getMoreLikeThis(
            item,
            isKids = activeProf.isKids,
            limit = 8,          // only the best few on the detail screen; "Show more" pages through the rest
            matchMode = queryParams["matchMode"] ?: "everything",
            hideWatched = queryParams["hideWatched"] == "true",
            profileId = activeProf.id
        )
        // A series is checked against the provider on a dedicated thread pool with a 10 s limit, one refresh per series, and never while playing.
        val episodes = if (item.mediaType == MediaType.SERIES) {
            val ids = (listOf(item.primaryStreamId) + item.versions.map { it.streamId }).filter { it.isNotBlank() }.distinct().take(8)
            val all = mutableListOf<SeriesEpisode>()
            for (id in ids) all.addAll(db.getSeriesEpisodes(id))
            if (!prefs.isPlaybackActive.get() && ids.isNotEmpty()) {
                fun fetchSeriesWithBudget(budgetMs: Long = 10_000L): List<SeriesEpisode> {
                    val deadline = System.currentTimeMillis() + budgetMs
                    val fetched = mutableListOf<SeriesEpisode>()
                    for (id in ids) {
                        if (prefs.isPlaybackActive.get() || System.currentTimeMillis() >= deadline) break
                        val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                        val asItem = item.copy(primaryStreamId = id)
                        val list = runCatching {
                            kotlinx.coroutines.runBlocking {
                                kotlinx.coroutines.withTimeoutOrNull(rem) { syncEngine.fetchSeriesEpisodesOnDemand(asItem) }
                            }
                        }.getOrNull() ?: db.getSeriesEpisodes(id)
                        fetched.addAll(list)
                    }
                    return fetched
                }
                if (all.isEmpty()) {
                    if (seriesRefreshInFlight.add(item.dedupKey)) {
                        val future = seriesPool.submit<List<SeriesEpisode>> {
                            try { fetchSeriesWithBudget(10_000L) } finally { seriesRefreshInFlight.remove(item.dedupKey) }
                        }
                        val fetched = runCatching { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }
                            .onFailure { future.cancel(true) }
                            .getOrNull()
                        if (fetched != null) all.addAll(fetched)
                    }
                } else if (seriesRefreshInFlight.add(item.dedupKey)) {
                    seriesPool.execute {
                        try { fetchSeriesWithBudget(10_000L) } finally { seriesRefreshInFlight.remove(item.dedupKey) }
                    }
                }
            }
            all.distinctBy { it.seasonNumber to it.episodeNumber }.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        } else emptyList()

        val epIds = episodes.map { it.episodeId }
        val epProgMap = if (epIds.isNotEmpty()) db.getEpisodeProgressMap(epIds, activeProf.id) else emptyMap()
        val epProgJson = JSONObject()
        val epArr = JSONArray()
        for (ep in episodes) {
            val p = epProgMap[ep.episodeId]
            val epResume = p?.resumePositionMs ?: ep.resumePositionMs
            val epWatched = p?.isWatched ?: ep.isWatched
            if (p != null) {
                epProgJson.put(ep.episodeId, JSONObject().apply {
                    put("resumePositionMs", epResume)
                    put("isWatched", epWatched)
                    put("updatedAt", p.updatedAt)
                })
            }
            epArr.put(JSONObject().apply {
                put("id", ep.episodeId)
                put("season", ep.seasonNumber)
                put("episodeNum", ep.episodeNumber)
                put("title", ep.title)
                put("plot", ep.plot)
                put("containerExtension", ep.containerExtension)
                put("durationSecs", ep.durationSecs)
                put("runtimeMins", ep.durationSecs / 60)
                put("resumePositionMs", epResume)
                put("isWatched", epWatched)
            })
        }
        val lastEpId = if (epIds.isNotEmpty()) db.getLastWatchedEpisodeId(epIds, activeProf.id) else null

        // The screen reads item.episodes and "related"; older callers read the top-level names, so both are sent
        val itemJson = mediaItemToJson(item)
        itemJson.put("episodes", epArr)
        itemJson.put("episodeProgress", epProgJson)
        if (!lastEpId.isNullOrBlank()) itemJson.put("lastEpisodeId", lastEpId)
        itemJson.put("parentAllowedForKids", db.isParentAllowedForKids(item.dedupKey))
        val relatedArr = mediaListToJsonArray(mlt)
        return JSONObject().apply {
            put("ok", true)
            put("item", itemJson)
            put("episodes", epArr)
            put("related", relatedArr)
            put("moreLikeThis", relatedArr)
        }.toString()
    }

    // Paged "More Like This": offset/limit, best matches first; hasMore tells the screen whether another page exists
    private fun handleGetKidsAllowlist(): String {
        val activeProf = getActiveUserProfile()
        if (activeProf.isKids) {
            return """{"ok":false,"error":"Allowlist is managed outside Kids Mode"}"""
        }
        return JSONObject().apply {
            put("ok", true)
            put("keys", JSONArray(db.getKidsParentAllowlist().toList()))
        }.toString()
    }

    private fun handleSetKidsAllowlist(bodyStr: String): String {
        val activeProf = getActiveUserProfile()
        if (activeProf.isKids) {
            return """{"ok":false,"error":"Exit Kids Mode with Master PIN to change allowed titles"}"""
        }
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val dedupKey = obj.optString("dedupKey", "").trim()
        val allowed = obj.optBoolean("allowed", true)
        if (dedupKey.isBlank()) return """{"ok":false,"error":"dedupKey required"}"""
        if (allowed) {
            val saved = db.allowTitleForKids(dedupKey)
            if (!saved) return """{"ok":false,"error":"Restricted titles cannot be allowed in Kids Mode"}"""
        } else {
            db.revokeTitleForKids(dedupKey)
        }
        return JSONObject().apply {
            put("ok", true)
            put("allowed", allowed)
        }.toString()
    }

    private fun handleGetRelated(queryParams: Map<String, String>): String {
        val activeProf = getActiveUserProfile()
        val dedupKey = queryParams["dedupKey"] ?: ""
        val item = db.getItemByDedupKey(dedupKey, profileId = activeProf.id) ?: return """{"ok":false,"error":"Item not found"}"""
        val accessFlags = db.getItemAccessFlags(dedupKey)
        if (accessFlags != null) {
            blockedReasonFor(accessFlags, activeProf)?.let { reason ->
                return JSONObject().apply { put("ok", false); put("error", reason); put("items", JSONArray()) }.toString()
            }
        } else if (activeProf.isKids) {
            return """{"ok":false,"error":"This title is not available in Kids mode.","items":[]}"""
        }
        val offset = (queryParams["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val limit = (queryParams["limit"]?.toIntOrNull() ?: 24).coerceIn(1, 60)
        val rows = db.getMoreLikeThis(
            item, isKids = activeProf.isKids, limit = limit + 1, offset = offset,
            matchMode = queryParams["matchMode"] ?: "everything",
            hideWatched = queryParams["hideWatched"] == "true", profileId = activeProf.id
        )
        return JSONObject().apply {
            put("ok", true)
            put("items", mediaListToJsonArray(rows.take(limit)))
            put("hasMore", rows.size > limit)
            put("offset", offset)
        }.toString()
    }

    private fun handleProbeVersions(queryParams: Map<String, String>): String {
        val dedupKey = queryParams["dedupKey"] ?: ""
        if (dedupKey.isBlank()) {
            return JSONObject().apply {
                put("ok", true)
                put("versions", JSONArray())
            }.toString()
        }

        val activeProf = getActiveUserProfile()
        val item = db.getItemByDedupKey(dedupKey, profileId = activeProf.id)
        if (item != null) {
            val accessFlags = db.getItemAccessFlags(dedupKey)
            if (accessFlags != null) {
                blockedReasonFor(accessFlags, activeProf)?.let { reason ->
                    return JSONObject().apply { put("ok", false); put("error", reason); put("versions", JSONArray()) }.toString()
                }
            } else if (activeProf.isKids) {
                return """{"ok":false,"error":"This title is not available in Kids mode.","versions":[]}"""
            }
        }
        if (item == null || item.versions.size <= 1) {
            val vArr = JSONArray()
            item?.versions?.forEach { v ->
                vArr.put(JSONObject().apply {
                    put("streamId", v.streamId)
                    put("rawTitle", v.rawTitle)
                    put("languageTag", v.languageTag)
                    put("qualityTag", v.qualityTag)
                    put("containerExtension", v.containerExtension)
                    put("fileSizeBytes", 0L)
                    put("fileSizeStr", "")
                    put("qualityScore", if (rawTitleIsBadPrint(v.rawTitle)) 1 else printScore(v.rawTitle, v.qualityTag, 0L))
                    put("isCam", rawTitleIsBadPrint(v.rawTitle))
                })
            }
            return JSONObject().apply {
                put("ok", true)
                put("versions", vArr)
            }.toString()
        }

        val creds = prefs.loadCredentials()
        val cachedSizes = db.getCachedProbeSizes(item.dedupKey).toMutableMap()
        val canProbe = !prefs.isPlaybackActive.get() && creds.serverUrl.isNotBlank() && (creds.isM3uUrl || (creds.username.isNotBlank() && creds.password.isNotBlank()))
        val uncached = if (canProbe) item.versions.filter { (cachedSizes[it.streamId] ?: 0L) <= 0L } else emptyList()
        if (uncached.isNotEmpty()) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(3, uncached.size))
            try {
                val futures = uncached.map { v ->
                    pool.submit(java.util.concurrent.Callable {
                        if (prefs.isPlaybackActive.get()) return@Callable v.streamId to 0L
                        val sz = if (creds.isM3uUrl && (v.streamId.startsWith("http://", true) || v.streamId.startsWith("https://", true))) {
                            probeDirectUrlSize(v.streamId)
                        } else {
                            probeStreamSize(creds.serverUrl, creds.username, creds.password, v.streamId, v.containerExtension)
                        }
                        v.streamId to sz
                    })
                }
                for (f in futures) {
                    val (sid, sz) = runCatching { f.get(4500L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                    if (sz > 0L) cachedSizes[sid] = sz
                }
            } finally {
                pool.shutdownNow()
            }
        }

        val updatedVersions = mutableListOf<JSONObject>()
        for (v in item.versions) {
            val fileSizeBytes = cachedSizes[v.streamId] ?: 0L
            val fileSizeStr = if (fileSizeBytes > 0L) formatBytes(fileSizeBytes) else ""
            val isCam = PrintRanker.isCamOrTs(v.rawTitle, v.qualityTag) || rawTitleIsBadPrint(v.rawTitle)
            val bitrateKbps = PrintRanker.bitrateKbps(fileSizeBytes, item.runtimeMins)
            val qualityScore = if (isCam) 1 else PrintRanker.scoreVersion(v, fileSizeBytes, item.runtimeMins)
            if (fileSizeBytes > 0L) {
                db.saveProbeSize(item.dedupKey, v.streamId, fileSizeBytes, bitrateKbps, qualityScore)
            }
            val obj = JSONObject().apply {
                put("streamId", v.streamId)
                put("rawTitle", v.rawTitle)
                put("languageTag", v.languageTag)
                put("qualityTag", v.qualityTag)
                put("containerExtension", v.containerExtension)
                put("fileSizeBytes", fileSizeBytes)
                put("fileSizeStr", fileSizeStr)
                put("bitrateKbps", bitrateKbps)
                put("qualityScore", qualityScore)
                put("isCam", isCam)
            }
            updatedVersions.add(obj)
        }

        updatedVersions.sortByDescending { it.optInt("qualityScore", 0) }

        val resArr = JSONArray()
        for (uv in updatedVersions) {
            resArr.put(uv)
        }

        return JSONObject().apply {
            put("ok", true)
            put("versions", resArr)
        }.toString()
    }

    private fun probeDirectUrlSize(urlStr: String): Long {
        return try {
            val conn = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-10")
                setRequestProperty("User-Agent", "IPTVSmartersPlayer/1.0")
                connectTimeout = 3000
                readTimeout = 3000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode in 200..299) {
                    val cr = conn.getHeaderField("Content-Range") ?: ""
                    val m = Regex("""/(\d+)$""").find(cr)
                    m?.groupValues?.get(1)?.toLongOrNull() ?: conn.contentLengthLong.takeIf { it > 1000L } ?: 0L
                } else 0L
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) { 0L }
    }

    private fun handleGetEpg(queryParams: Map<String, String>): String {
        val streamId = queryParams["streamId"].orEmpty().trim()
        val epgId = queryParams["epgChannelId"].orEmpty().trim()
        if (streamId.isBlank() && epgId.isBlank()) {
            return """{"ok":false,"error":"streamId or epgChannelId is required"}"""
        }
        val activeProf = getActiveUserProfile()
        if (activeProf.isKids) return """{"ok":true,"listings":[]}"""
        val out = JSONArray()
        val creds = prefs.loadCredentials()
        if (creds.isConfigured && !creds.isM3uUrl && !prefs.isPlaybackActive.get() && streamId.isNotBlank()) {
            runCatching {
                fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
                val u = "${creds.normalizedServerUrl}/player_api.php?username=${enc(creds.username)}&password=${enc(creds.password)}&action=get_short_epg&stream_id=${enc(streamId)}&limit=4"
                val conn = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 5000; readTimeout = 5000
                }
                val body = try {
                    if (conn.responseCode in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
                } finally { conn.disconnect() }
                val listings = JSONObject(body.ifBlank { "{}" }).optJSONArray("epg_listings")
                if (listings != null) {
                    for (i in 0 until listings.length()) {
                        val o = listings.getJSONObject(i)
                        out.put(JSONObject().apply {
                            put("title", o.optString("title"))
                            put("start", o.optString("start"))
                            put("stop", o.optString("end").ifBlank { o.optString("stop") })
                            put("description", o.optString("description"))
                        })
                    }
                }
            }
        }
        return JSONObject().apply { put("ok", true); put("listings", out) }.toString()
    }

    private fun handleRefreshEpg(bodyStr: String): String {
        val obj = runCatching { JSONObject(bodyStr.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val xmltvUrl = obj.optString("xmltvUrl").trim().ifBlank {
            val creds = prefs.loadCredentials()
            if (creds.isConfigured && !creds.isM3uUrl) {
                fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
                "${creds.normalizedServerUrl}/xmltv.php?username=${enc(creds.username)}&password=${enc(creds.password)}"
            } else ""
        }
        if (xmltvUrl.isBlank()) return """{"ok":false,"error":"No XMLTV URL configured"}"""
        val visibleIds = db.getVisibleLiveChannelEpgIds(200)
        return try {
            val conn = (java.net.URL(xmltvUrl).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = 10000; readTimeout = 20000; instanceFollowRedirects = true
            }
            val updates = try {
                if (conn.responseCode !in 200..299) return """{"ok":false,"error":"XMLTV HTTP ${conn.responseCode}"}"""
                conn.inputStream.buffered(65536).use { ins ->
                    M3uAndEpgImporter.parseXmltvNowNext(ins, visibleIds, System.currentTimeMillis(), 24, 5000)
                }
            } finally { conn.disconnect() }
            val rows = db.updateLiveChannelEpg(updates)
            JSONObject().apply { put("ok", true); put("channelsUpdated", rows); put("epgMatched", updates.size) }.toString()
        } catch (e: Exception) {
            JSONObject().apply { put("ok", false); put("error", e.localizedMessage ?: "EPG refresh failed") }.toString()
        }
    }

    private fun probeStreamSize(
        serverUrl: String,
        username: String,
        pass: String,
        streamId: String,
        ext: String
    ): Long {
        return try {
            val base = serverUrl.trimEnd('/')
            val safeBase = if (!base.startsWith("http://", ignoreCase = true) && !base.startsWith("https://", ignoreCase = true)) {
                "http://$base"
            } else base
            val rawExt = ext.trim().trimStart('.')
            val safeExt = if (rawExt.isBlank()) "mp4" else rawExt
            if (!validExtRegex.matches(safeExt)) return 0L
            val urlStr = "$safeBase/movie/${android.net.Uri.encode(username)}/${android.net.Uri.encode(pass)}/${android.net.Uri.encode(streamId)}.$safeExt"
            val url = java.net.URL(urlStr)
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-10")
                setRequestProperty("User-Agent", "IPTVSmartersPlayer/1.0")
                connectTimeout = 3000
                readTimeout = 3000
                instanceFollowRedirects = true
            }
            try {
                val code = conn.responseCode
                if (code in 200..299) {
                    val cr = conn.getHeaderField("Content-Range") ?: ""
                    val m = Regex("""/(\d+)$""").find(cr)
                    if (m != null) {
                        m.groupValues[1].toLongOrNull() ?: 0L
                    } else {
                        val cl = conn.contentLengthLong
                        if (cl > 1000L) cl else 0L
                    }
                } else 0L
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            0L
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        if (gb >= 1.0) {
            return String.format(Locale.US, "%.1f GB", gb)
        }
        val mb = bytes / (1024L * 1024L)
        if (mb >= 1L) {
            return "$mb MB"
        }
        val kb = bytes / 1024L
        return "$kb KB"
    }

    // Whole-word match only: "American Gangster" or "Camelot" must not be flagged as a CAM copy.
    private fun rawTitleMatchesCam(rawTitle: String): Boolean =
        Regex("""(?<![A-Za-z0-9])(cam|camrip|hdcam|hd-cam|telesync|hdts|ts)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE).containsMatchIn(rawTitle)

    // Cinema recordings and prints carrying a watermark / betting-site advert are always ranked last.
    private val badPrintRegex = Regex(
        """(?<![A-Za-z0-9])(cam|camrip|hdcam|hd-cam|telesync|hdts|ts|tc|telecine|screener|scr|dvdscr|workprint|1xbet|betwinner|linebet|dragon\s*money|sponsored|watermark(ed)?)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE
    )
    private fun rawTitleIsBadPrint(rawTitle: String): Boolean = badPrintRegex.containsMatchIn(rawTitle)

    private fun printScore(rawTitle: String, qualityTag: String, sizeMb: Long): Int {
        val t = "$rawTitle $qualityTag".uppercase(java.util.Locale.ROOT)
        fun has(re: String) = Regex(re).containsMatchIn(t)
        var score = 10
        score += when {
            has("(?<![A-Z0-9])(4K|UHD|2160P?)(?![A-Z0-9])") -> 40
            has("(?<![A-Z0-9])(BLURAY|BD-?RIP|BRRIP|REMUX)(?![A-Z0-9])") -> 30
            has("(?<![A-Z0-9])(WEB-?DL|WEBRIP)(?![A-Z0-9])") -> 25
            has("(?<![A-Z0-9])(1080P?|FHD)(?![A-Z0-9])") -> 15
            has("(?<![A-Z0-9])720P?(?![A-Z0-9])") -> 5
            else -> 0
        }
        if (has("(?<![A-Z0-9])(HDR10?|DOLBY\\s*VISION)(?![A-Z0-9])")) score += 3
        if (has("(?<![A-Z0-9])(HEVC|X265|H\\.?265)(?![A-Z0-9])")) score += 5
        if (has("(?<![A-Z0-9])(DUAL[\\s-]*AUDIO|MULTI[\\s-]*AUDIO)(?![A-Z0-9])")) score += 4
        // A trailing "*" on this provider marks the clean Hindi-dubbed / dual-audio print
        if (rawTitle.trimEnd().endsWith("*")) score += 15
        // File size is only a small extra so a big recording can never beat a clean print
        score += when {
            sizeMb > 2500 -> 8
            sizeMb > 1500 -> 6
            sizeMb > 800 -> 4
            sizeMb > 0 -> 1
            else -> 0
        }
        return score
    }

    private fun handleGetLive(queryParams: Map<String, String>): String {
        val activeProf = getActiveUserProfile()
        // The screen sends tab=<id>&q=<text>; older callers used category= and search=
        val tab = (queryParams["tab"] ?: "ALL").uppercase()
        val search = (queryParams["q"] ?: queryParams["search"] ?: "").trim()
        val legacyCat = queryParams["category"]

        // Live TV: hidden completely in Kids mode; adult / extras channels only in their own unlocked tab.
        val group = when {
            activeProf.isKids -> "normal"
            queryParams["group"] == "adult" && prefs.isAdultVaultUnlocked() -> "adult"
            queryParams["group"] == "extras" && prefs.isExtrasUnlocked() -> "extras"
            else -> "normal"
        }

        val tabKeywords = mapOf(
            "SPORTS" to listOf("sport", "cricket", "football", "soccer", "golf", "wwe", "ufc", "f1", "racing", "tennis", "nba", "espn"),
            "NEWS" to listOf("news"),
            "MOVIES" to listOf("cinema", "movie", "film", "hbo", "box office"),
            "ENTERTAINMENT" to listOf("entertain", "drama", "series", "shows", "comedy"),
            "KIDS" to listOf("kids", "cartoon", "disney", "nick", "pogo", "anime"),
            "PAKISTAN" to listOf("pak", "urdu"),
            "INDIA" to listOf("india", "hindi", "ind |", "in |"),
            "UK" to listOf("uk"),
            "US" to listOf("usa", "us |")
        )

        val channels = if (activeProf.isKids) emptyList() else db.getLiveChannels(
            categoryName = if (tab == "FAVORITES") "★ Favorites" else legacyCat,
            searchQuery = search,
            profileId = activeProf.id,
            isKids = false,
            group = group,
            keywords = if (group == "normal") tabKeywords[tab] ?: emptyList() else emptyList()
        )

        // Favourites are never kept for adult / extras channels
        val tabsArr = JSONArray()
        tabsArr.put(JSONObject().put("id", "ALL").put("label", "All"))
        if (group == "normal") {
            tabsArr.put(JSONObject().put("id", "FAVORITES").put("label", "★ Favorites"))
            listOf("SPORTS" to "Sports", "NEWS" to "News", "MOVIES" to "Movies", "ENTERTAINMENT" to "Entertainment",
                "KIDS" to "Kids", "PAKISTAN" to "Pakistan", "INDIA" to "India", "UK" to "UK", "US" to "US")
                .forEach { tabsArr.put(JSONObject().put("id", it.first).put("label", it.second)) }
        }

        val totalMatched = channels.size
        val limitParam = queryParams["limit"]?.toIntOrNull()
        val offsetParam = (queryParams["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val pagedChannels = if (limitParam != null && limitParam > 0) {
            channels.drop(offsetParam).take(limitParam)
        } else {
            channels
        }
        val hasMore = limitParam != null && limitParam > 0 && (offsetParam + pagedChannels.size) < totalMatched

        val chArr = JSONArray()
        for (ch in pagedChannels) {
            chArr.put(JSONObject().apply {
                put("streamId", ch.streamId)
                put("name", ch.name)
                put("logoUrl", ch.logoUrl)
                put("categoryName", ch.categoryName)
                put("isFavorite", ch.isFavorite && group == "normal")
                put("currentProgram", ch.currentProgramTitle)
                put("currentProgramTime", ch.currentProgramTime)
                put("nextProgram", ch.nextProgramTitle)
            })
        }

        return JSONObject().apply {
            put("ok", true)
            put("tabs", tabsArr)
            put("currentTab", tab)
            put("channels", chArr)
            put("matchedCount", totalMatched)
            put("totalMatched", totalMatched)
            put("hasMore", hasMore)
        }.toString()
    }

    // "Latest added": last 14 days, newest first, max 50 per list (Movies, Series, Live TV)
    private fun liveToJson(live: List<LiveChannel>): JSONArray {
        val arr = JSONArray()
        for (ch in live) {
            arr.put(JSONObject().apply {
                put("streamId", ch.streamId)
                put("name", ch.name)
                put("logoUrl", ch.logoUrl)
                put("categoryName", ch.categoryName)
                put("addedTimestamp", ch.addedTimestamp)
            })
        }
        return arr
    }

    // Adult / Extras lists are only included while that area is unlocked (and never for Kids profiles)
    private fun latestGroupJson(group: String): JSONObject = JSONObject().apply {
        put("movies", mediaListToJsonArray(db.getLatestAdded("MOVIE", false, group = group)))
        put("series", mediaListToJsonArray(db.getLatestAdded("SERIES", false, group = group)))
        put("live", liveToJson(db.getLatestLiveChannels(group = group)))
    }

    private fun handleGetLatest(): String {
        val activeProf = getActiveUserProfile()
        val kids = activeProf.isKids
        val movies = db.getLatestAdded("MOVIE", kids)
        val series = db.getLatestAdded("SERIES", kids)
        val live = if (kids) emptyList() else db.getLatestLiveChannels()
        return JSONObject().apply {
            put("ok", true)
            put("movies", mediaListToJsonArray(movies))
            put("series", mediaListToJsonArray(series))
            put("live", liveToJson(live))
            put("days", 14)
            if (!kids && prefs.isAdultVaultUnlocked()) put("adult", latestGroupJson("adult"))
            if (!kids && prefs.isExtrasUnlocked()) put("extras", latestGroupJson("extras"))
        }.toString()
    }

    private fun handleToggleLiveFavorite(bodyStr: String): String {
        val activeProf = getActiveUserProfile()
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val streamId = obj.optString("streamId")
        val isFav = db.toggleFavoriteChannel(streamId = streamId, profileId = activeProf.id)
        return JSONObject().apply {
            put("ok", true)
            put("isFavorite", isFav)
        }.toString()
    }

    private fun handleGetSearchHistory(): String {
        val activeProf = getActiveUserProfile()
        val history = prefs.getRecentSearches(activeProf.id)
        return JSONObject().apply {
            put("ok", true)
            put("history", JSONArray(history))
        }.toString()
    }

    private fun handleAddSearchHistory(bodyStr: String): String {
        val activeProf = getActiveUserProfile()
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val query = obj.optString("query")
        val isVault = obj.optBoolean("isVault", false)
        // Phase B Rule: Never record search-history entry for adult titles
        if (query.isNotBlank() && !isVault && !StreamVaultDatabase.checkIsAdult(query, "", "", "")) {
            prefs.addRecentSearch(query = query, profileId = activeProf.id)
        }
        return """{"ok":true}"""
    }

    private fun handleDeleteSearchHistory(bodyStr: String): String {
        val activeProf = getActiveUserProfile()
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val query = obj.optString("query")
        if (query.isNotBlank()) {
            prefs.removeRecentSearch(query = query, profileId = activeProf.id)
        }
        return """{"ok":true}"""
    }

    private fun handleClearSearchHistory(): String {
        val activeProf = getActiveUserProfile()
        prefs.clearRecentSearches(activeProf.id)
        return """{"ok":true}"""
    }

    private fun handleParentalPin(bodyStr: String): String {
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val action = obj.optString("action", "status")
        val pin = obj.optString("pin")
        val newPin = obj.optString("newPin")
        val password = obj.optString("password", "")
        val code = obj.optString("code", "")

        return when (action) {
            "status" -> {
                JSONObject().apply {
                    put("success", true)
                    put("isLocked", !prefs.isAdultVaultUnlocked())
                    put("showAdult", prefs.isAdultVaultUnlocked())
                    put("showExtras", prefs.isExtrasUnlocked())
                    put("hasCustomPin", prefs.hasCustomParentalPin())
                    put("hasPin", prefs.hasCustomParentalPin())
                    put("isLockedOut", prefs.isPinLockedOut())
                }.toString()
            }
            "lock" -> {
                // target: "adult", "extras" or (default) both
                when (obj.optString("target", "all")) {
                    "adult" -> prefs.setAdultVaultUnlocked(false)
                    "extras" -> prefs.setExtrasUnlocked(false)
                    else -> prefs.lockAllVaults()
                }
                JSONObject().apply {
                    put("success", true)
                    put("isLocked", !prefs.isAdultVaultUnlocked())
                    put("showAdult", prefs.isAdultVaultUnlocked())
                    put("showExtras", prefs.isExtrasUnlocked())
                }.toString()
            }
            "unlock" -> {
                // Kids mode can never open Adult or Extras; the profile must leave Kids mode first (needs the PIN).
                if (getActiveUserProfile().isKids) {
                    return """{"success":false,"error":"Not available in Kids mode"}"""
                }
                if (!prefs.hasCustomParentalPin()) {
                    return """{"success":false,"requireSetPin":true,"error":"Master PIN must be set before accessing 18+ Vault"}"""
                }
                if (prefs.isPinLockedOut()) {
                    return """{"success":false,"isLockedOut":true,"error":"Too many failed attempts. Try again later."}"""
                }
                val ok = prefs.verifyParentalPin(pin)
                if (ok) {
                    val target = obj.optString("target", "adult")
                    if (target == "extras") prefs.setExtrasUnlocked(true) else prefs.setAdultVaultUnlocked(true)
                    JSONObject().apply {
                        put("success", true)
                        put("isLocked", !prefs.isAdultVaultUnlocked())
                        put("showAdult", prefs.isAdultVaultUnlocked())
                        put("showExtras", prefs.isExtrasUnlocked())
                    }.toString()
                } else {
                    val lockedOut = prefs.isPinLockedOut()
                    val err = if (lockedOut) "Too many failed attempts. Locked for 60 seconds." else "Incorrect Master PIN"
                    JSONObject().apply {
                        put("success", false)
                        put("error", err)
                        put("isLockedOut", lockedOut)
                    }.toString()
                }
            }
            "verify" -> {
                if (!prefs.hasCustomParentalPin()) {
                    return """{"success":false,"requireSetPin":true,"error":"Master PIN must be set first"}"""
                }
                if (prefs.isPinLockedOut()) {
                    return """{"success":false,"isLockedOut":true,"error":"Too many failed attempts. Try again later."}"""
                }
                val ok = prefs.verifyParentalPin(pin)
                if (ok) {
                    """{"success":true,"ok":true}"""
                } else {
                    val lockedOut = prefs.isPinLockedOut()
                    val err = if (lockedOut) "Too many failed attempts. Locked for 60 seconds." else "Incorrect Master PIN"
                    JSONObject().apply {
                        put("success", false)
                        put("error", err)
                        put("isLockedOut", lockedOut)
                    }.toString()
                }
            }
            "set_pin" -> {
                val currentPin = pin.takeIf { it.isNotBlank() }
                val ok = prefs.setParentalPin(currentPin, newPin)
                if (ok) {
                    JSONObject().apply {
                        put("success", true)
                        put("message", "PIN updated")
                        put("hasCustomPin", true)
                        put("hasPin", true)
                    }.toString()
                } else {
                    val err = if (prefs.hasCustomParentalPin()) "Current PIN incorrect or new PIN invalid" else "New PIN must be exactly 4 digits"
                    """{"success":false,"error":"$err"}"""
                }
            }
            "reset_pin" -> {
                if (newPin.trim().length != 4) {
                    return """{"success":false,"error":"New PIN must be exactly 4 digits"}"""
                }
                val (verified, msg) = verifyResetPinWithWorker(accountPassword = password, code = code, newPin = newPin)
                if (verified) {
                    JSONObject().apply {
                        put("success", true)
                        put("message", msg)
                        put("hasCustomPin", true)
                        put("hasPin", true)
                    }.toString()
                } else {
                    JSONObject().apply {
                        put("success", false)
                        put("error", msg)
                    }.toString()
                }
            }
            "restore" -> {
                if (prefs.hasCustomParentalPin()) {
                    return """{"success":false,"error":"PIN already configured"}"""
                }
                val pinHash = obj.optString("pinHash")
                val pinSalt = obj.optString("pinSalt")
                val restored = if (pinHash.isNotBlank()) prefs.restorePinHash(pinHash, pinSalt) else false
                if (restored) """{"success":true}""" else """{"success":false,"error":"Missing PIN hash"}"""
            }
            "sync_cloud" -> {
                val pushed = pushPinToWorker(currentPin = obj.optString("currentPin", ""), accountPassword = password)
                JSONObject().apply { put("success", pushed) }.toString()
            }
            "restore_from_cloud" -> {
                if (prefs.hasCustomParentalPin()) {
                    return """{"success":false,"error":"PIN already configured"}"""
                }
                val restored = pullPinFromWorker()
                JSONObject().apply { put("success", restored) }.toString()
            }
            "signout" -> {
                prefs.clearAuthSession()
                """{"success":true}"""
            }
            else -> """{"success":false,"error":"Unknown action"}"""
        }
    }

    private fun verifyResetPinWithWorker(accountPassword: String, code: String, newPin: String): Pair<Boolean, String> {
        val token = prefs.getAuthToken()
        if (token.isNullOrBlank()) {
            return Pair(false, "Cloud session required to reset PIN. Please sign in.")
        }
        return try {
            val baseUrl = prefs.getCloudSyncBaseUrl()
            val url = java.net.URL("$baseUrl/api/account/reset-pin")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.doOutput = true

            val salt = prefs.getPinSalt()
            val newHash = PinCrypto.hashPinPbkdf2(newPin.trim(), salt)
            val payload = JSONObject().apply {
                if (accountPassword.isNotBlank()) put("password", accountPassword)
                if (code.isNotBlank()) put("code", code)
                put("newPinHash", newHash)
                put("newPinSalt", salt)
            }

            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val codeResp = conn.responseCode
            val respStr = if (codeResp in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            }
            conn.disconnect()

            if (codeResp in 200..299) {
                prefs.resetParentalPinWithAuth(newPin)
                Pair(true, "PIN reset successfully")
            } else {
                val err = try { JSONObject(respStr).optString("error", "Verification failed") } catch (_: Exception) { "Verification failed" }
                Pair(false, err)
            }
        } catch (e: Exception) {
            Pair(false, "Network error: ${e.message}")
        }
    }

    private fun handleGetProfiles(): String {
        val profiles = db.getProfiles(prefs.getAccountDisplayName())
        val activeId = prefs.getActiveProfileId().ifBlank { profiles.first().id }
        val arr = JSONArray()
        for (p in profiles) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("avatarColor", p.avatarColor)
                put("isKids", p.isKids)
                put("theme", p.theme)
                put("isPrimary", p.isPrimary)
                put("updatedAt", p.updatedAt)
                put("preferredAudioLang", prefs.getProfilePreferredAudioLang(p.id))
                put("preferredSubLang", prefs.getProfilePreferredSubLang(p.id))
                put("subtitlesDisabled", prefs.getProfileSubtitlesDisabled(p.id))
            })
        }
        return JSONObject().apply {
            put("success", true)
            put("ok", true)
            put("activeProfileId", activeId)
            put("profiles", arr)
        }.toString()
    }

    private fun handleCreateProfile(bodyStr: String): String {
        val json = JSONObject(bodyStr.ifBlank { "{}" })
        val requestedId = json.optString("id", json.optString("profileId", "")).trim().takeIf { it.isNotBlank() }
        val name = json.optString("name", json.optString("displayName", "")).trim()
        val avatarColor = json.optString("avatarColor", "#8B5CF6")
        val theme = json.optString("theme", "purple")
        val isKids = json.optBoolean("isKids", false)

        if (name.isBlank()) {
            return """{"ok":false,"error":"Profile name required"}"""
        }

        val prof = db.createProfile(name, avatarColor, theme, isKids, requestedId)
            ?: return """{"ok":false,"error":"Maximum 5 profiles allowed"}"""

        return JSONObject().apply {
            put("success", true)
            put("ok", true)
            put("profile", prof.toJson())
        }.toString()
    }

    private fun handleUpdateProfile(bodyStr: String): String {
        val json = JSONObject(bodyStr.ifBlank { "{}" })
        val id = json.optString("id", json.optString("profileId", ""))
        val name = json.optString("name", json.optString("displayName", "")).trim()
        val avatarColor = json.optString("avatarColor", "")
        val theme = json.optString("theme", "")
        val targetIsKids = json.optBoolean("isKids", false)
        val pin = json.optString("pin", "")

        val existing = db.getProfileById(id) ?: return """{"ok":false,"error":"Profile not found"}"""

        // Phase B Rule: Turning Kids Mode OFF requires Master PIN!
        if (existing.isKids && !targetIsKids) {
            if (!prefs.hasCustomParentalPin()) {
                return """{"ok":false,"requireSetPin":true,"error":"Master PIN must be set before disabling Kids Mode"}"""
            }
            if (!prefs.verifyParentalPin(pin)) {
                return """{"ok":false,"error":"Master PIN required to disable Kids Mode"}"""
            }
        }

        val ok = db.updateProfile(
            id = id,
            name = if (name.isNotBlank()) name else existing.name,
            avatarColor = if (avatarColor.isNotBlank()) avatarColor else existing.avatarColor,
            theme = if (theme.isNotBlank()) theme else existing.theme,
            isKids = targetIsKids
        )
        if (ok) {
            if (json.has("preferredAudioLang")) {
                prefs.setProfilePreferredAudioLang(id, json.optString("preferredAudioLang", ""))
            }
            if (json.has("preferredSubLang")) {
                prefs.setProfilePreferredSubLang(id, json.optString("preferredSubLang", ""))
            }
            if (json.has("subtitlesDisabled")) {
                prefs.setProfileSubtitlesDisabled(id, json.optBoolean("subtitlesDisabled", false))
            }
        }

        return if (ok) {
            val updated = db.getProfileById(id) ?: existing
            JSONObject().apply {
                put("success", true)
                put("ok", true)
                put("profile", updated.toJson())
            }.toString()
        } else {
            """{"ok":false,"error":"Failed to update profile"}"""
        }
    }

    private fun handleDeleteProfile(bodyStr: String): String {
        val json = JSONObject(bodyStr.ifBlank { "{}" })
        val id = json.optString("id", json.optString("profileId", ""))
        if (id.isBlank()) return """{"ok":false,"error":"Profile ID required"}"""

        val prof = db.getProfileById(id) ?: return """{"ok":false,"error":"Profile not found"}"""
        if (prof.isPrimary) {
            return """{"ok":false,"error":"Primary profile cannot be deleted"}"""
        }
        val active = getActiveUserProfile()
        if (active.isKids && prof.id == active.id) {
            if (!prefs.hasCustomParentalPin()) {
                return """{"ok":false,"success":false,"requireSetPin":true,"error":"Master PIN must be set before deleting the active Kids profile"}"""
            }
            if (!prefs.verifyParentalPin(json.optString("pin", ""))) {
                return """{"ok":false,"success":false,"requirePin":true,"error":"Master PIN required to delete the active Kids profile"}"""
            }
        }

        val ok = db.deleteProfile(id)
        if (ok) {
            if (prefs.getActiveProfileId() == id) {
                val primary = db.getPrimaryProfile()
                prefs.setActiveProfileId(primary.id)
                prefs.lockAllVaults()
            }
            return """{"success":true,"ok":true}"""
        }
        return """{"ok":false,"error":"Could not delete profile"}"""
    }

    private fun handleSwitchProfile(bodyStr: String): String {
        val json = JSONObject(bodyStr.ifBlank { "{}" })
        val id = json.optString("id", json.optString("profileId", ""))
        val prof = db.getProfileById(id) ?: return """{"ok":false,"error":"Profile not found"}"""
        val active = getActiveUserProfile()
        if (active.isKids && prof.id != active.id && !prof.isKids) {
            if (!prefs.hasCustomParentalPin()) {
                return """{"ok":false,"success":false,"requireSetPin":true,"error":"Master PIN must be set before leaving Kids mode"}"""
            }
            if (!prefs.verifyParentalPin(json.optString("pin", ""))) {
                return """{"ok":false,"success":false,"requirePin":true,"error":"Master PIN required to leave Kids mode"}"""
            }
        }

        prefs.setActiveProfileId(prof.id)
        // Phase B Rule: Re-lock 18+ Vault in memory on profile switch!
        prefs.lockAllVaults()

        return JSONObject().apply {
            put("success", true)
            put("ok", true)
            put("activeProfileId", prof.id)
            put("profile", prof.toJson())
        }.toString()
    }

    private fun pushPinToWorker(currentPin: String = "", accountPassword: String = ""): Boolean {
        val token = prefs.getAuthToken()?.takeIf { it.isNotBlank() } ?: return false
        val hash = prefs.getPinHash()?.takeIf { it.isNotBlank() } ?: return false
        val salt = prefs.getPinSalt()
        return runCatching {
            val url = java.net.URL("${prefs.getCloudSyncBaseUrl()}/api/account/pin")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.doOutput = true
            val payload = JSONObject().apply {
                put("pinHash", hash)
                put("pinSalt", salt)
                if (currentPin.isNotBlank()) put("currentPin", currentPin)
                if (accountPassword.isNotBlank()) put("password", accountPassword)
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        }.getOrDefault(false)
    }

    private fun pullPinFromWorker(): Boolean {
        if (prefs.hasCustomParentalPin()) return false
        val token = prefs.getAuthToken()?.takeIf { it.isNotBlank() } ?: return false
        return runCatching {
            val url = java.net.URL("${prefs.getCloudSyncBaseUrl()}/api/account/pin-sync")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            val code = conn.responseCode
            val body = if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
            conn.disconnect()
            if (code !in 200..299 || body.isBlank()) return@runCatching false
            val o = JSONObject(body)
            val hash = o.optString("pinHash")
            val salt = o.optString("pinSalt")
            if (hash.isNotBlank()) prefs.restorePinHash(hash, salt) else false
        }.getOrDefault(false)
    }

    private fun handleVerifyCredentials(bodyStr: String): String {
        val obj = runCatching { JSONObject(bodyStr.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        var serverUrl = obj.optString("serverUrl").trim().removeSuffix("/")
        val username = obj.optString("username").trim()
        val password = obj.optString("password").trim()
        val lowerUrl = serverUrl.lowercase(Locale.ROOT)
        val looksM3u = lowerUrl.endsWith(".m3u") || lowerUrl.endsWith(".m3u8") || lowerUrl.contains("type=m3u")
        if (serverUrl.isBlank() || (!looksM3u && (username.isBlank() || password.isBlank()))) {
            return """{"ok":false,"error":"Server URL, username, and password are required"}"""
        }
        if (!serverUrl.startsWith("http://", ignoreCase = true) && !serverUrl.startsWith("https://", ignoreCase = true)) {
            serverUrl = "http://$serverUrl"
        }
        val parsedUri = runCatching { java.net.URI(serverUrl) }.getOrNull()
        val scheme = parsedUri?.scheme?.lowercase(Locale.ROOT) ?: ""
        if ((scheme != "http" && scheme != "https") || parsedUri?.host.isNullOrBlank()) {
            return """{"ok":false,"error":"Invalid IPTV Server URL"}"""
        }
        if (looksM3u) {
            return try {
                val conn = (java.net.URL(serverUrl).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 8000; readTimeout = 8000; instanceFollowRedirects = true
                }
                val head = try {
                    if (conn.responseCode !in 200..299) return JSONObject().apply { put("ok", false); put("error", "M3U server answered HTTP ${conn.responseCode}") }.toString()
                    conn.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(512); val n = r.read(buf); if (n > 0) String(buf, 0, n) else ""
                    }
                } finally { conn.disconnect() }
                if (!head.contains("#EXTM3U", ignoreCase = true) && !head.contains("#EXTINF", ignoreCase = true)) {
                    """{"ok":false,"error":"The M3U address did not return a valid #EXTM3U playlist"}"""
                } else """{"ok":true}"""
            } catch (e: Exception) {
                JSONObject().apply { put("ok", false); put("error", e.localizedMessage ?: "Could not open M3U playlist") }.toString()
            }
        }
        return try {
            fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
            val checkUrl = "$serverUrl/player_api.php?username=${enc(username)}&password=${enc(password)}"
            val conn = (java.net.URL(checkUrl).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "StreamVaultTV/1.0")
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            val respBody = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            } finally {
                conn.disconnect()
            }
            if (code !in 200..299) {
                val msg = when (code) {
                    401, 403, 512 -> "The IPTV server refused the login (HTTP $code). Check username and password"
                    404 -> "The IPTV server address is wrong (HTTP 404). Check the Server URL"
                    else -> "The IPTV server answered HTTP $code"
                }
                return JSONObject().apply { put("ok", false); put("error", msg) }.toString()
            }
            val respJson = runCatching { JSONObject(respBody) }.getOrNull()
            val userInfo = respJson?.optJSONObject("user_info")
            val authVal = userInfo?.opt("auth")?.toString()?.trim()?.lowercase(Locale.ROOT)
            val statusVal = userInfo?.optString("status", "")?.trim() ?: ""
            if (userInfo == null || (authVal != "1" && authVal != "true")) {
                return """{"ok":false,"error":"The IPTV server did not accept this username and password"}"""
            }
            if (statusVal.equals("Expired", true) || statusVal.equals("Disabled", true) || statusVal.equals("Banned", true)) {
                return JSONObject().apply { put("ok", false); put("error", "This IPTV account status is $statusVal") }.toString()
            }
            """{"ok":true}"""
        } catch (_: java.net.UnknownHostException) {
            """{"ok":false,"error":"Cannot find the IPTV server address. Check the Server URL"}"""
        } catch (_: java.net.SocketTimeoutException) {
            """{"ok":false,"error":"The IPTV server took too long to answer"}"""
        } catch (e: Exception) {
            JSONObject().apply {
                put("ok", false)
                put("error", e.localizedMessage ?: "Could not connect to the IPTV server")
            }.toString()
        }
    }

    private fun handleSaveCredentials(bodyStr: String): String {
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val serverUrl = obj.optString("serverUrl")
        val username = obj.optString("username")
        val password = obj.optString("password")
        val playlistName = obj.optString("playlistName", obj.optString("name", "My IPTV"))
        val replaceExisting = obj.optBoolean("replaceExisting", false)

        val current = prefs.loadCredentials()
        val switchingProvider = replaceExisting && current.isConfigured &&
            (!current.serverUrl.equals(serverUrl.trim(), ignoreCase = true) || current.username != username.trim())
        val updated = current.copy(
            playlistName = playlistName.ifBlank { "My IPTV" },
            serverUrl = serverUrl.ifBlank { current.serverUrl },
            username = username.ifBlank { current.username },
            password = if (password.isNotBlank()) password else current.password
        )
        prefs.saveCredentials(updated)
        if (switchingProvider) {
            db.clearTitlesOnly()
            prefs.lastFullSyncTimestamp = 0L
        }
        syncEngine.triggerSync(isManual = true)
        return """{"ok":true}"""
    }

    /**
     * Builds the playable address for a movie, an episode or a live channel.
     * Body: { kind: "movie" | "series" | "live", id, ext }. The screen never sees the IPTV password.
     */
    private fun handleStreamUrl(bodyStr: String): String {
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        val creds = prefs.loadCredentials()
        if (!creds.isConfigured) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "no_login")
                put("message", "Your IPTV login is not on this TV yet. Open Settings, then IPTV Playlists.")
            }.toString()
        }
        val activeProf = getActiveUserProfile()
        val kind = when (obj.optString("kind")) { "series" -> "series"; "live" -> "live"; else -> "movie" }
        if (kind == "live" && activeProf.isKids) {
            return JSONObject().apply { put("ok", false); put("error", "kids"); put("message", "Live TV is not available in Kids mode.") }.toString()
        }
        val id = obj.optString("id").trim()
        if (id.isBlank()) {
            return JSONObject().apply { put("ok", false); put("error", "no_id"); put("message", "This title has no playable stream.") }.toString()
        }
        val rawExt = obj.optString("ext").trim().trimStart('.')
        val ext = if (kind == "live") "m3u8" else if (rawExt.isBlank()) "mp4" else rawExt
        if (!validExtRegex.matches(ext)) {
            return JSONObject().apply { put("ok", false); put("error", "invalid_ext"); put("message", "Invalid stream file type.") }.toString()
        }
        if (kind == "live") {
            val liveGroup = db.getLiveChannelGroup(id)
            if (liveGroup == "adult" && !prefs.isAdultVaultUnlocked()) {
                return JSONObject().apply { put("ok", false); put("error", "locked"); put("message", "18+ Vault is locked.") }.toString()
            }
            if (liveGroup == "extras" && !prefs.isExtrasUnlocked()) {
                return JSONObject().apply { put("ok", false); put("error", "locked"); put("message", "Extras Vault is locked.") }.toString()
            }
        } else {
            val dedupKey = obj.optString("dedupKey").trim()
            val flags = (if (dedupKey.isNotBlank()) db.getItemAccessFlags(dedupKey) else null)
                ?: db.getMediaAccessFlagsByStreamId(id)
            if (flags != null) {
                blockedReasonFor(flags, activeProf)?.let { reason ->
                    return JSONObject().apply { put("ok", false); put("error", "locked"); put("message", reason) }.toString()
                }
            } else if (activeProf.isKids) {
                return JSONObject().apply { put("ok", false); put("error", "kids"); put("message", "This title is not available in Kids mode.") }.toString()
            }
        }
        if (id.startsWith("http://", ignoreCase = true) || id.startsWith("https://", ignoreCase = true)) {
            return JSONObject().apply { put("ok", true); put("url", id) }.toString()
        }
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        val url = "${creds.normalizedServerUrl}/$kind/${enc(creds.username)}/${enc(creds.password)}/${enc(id)}.$ext"
        return JSONObject().apply { put("ok", true); put("url", url) }.toString()
    }

    private fun handleSyncNow(): String {
        if (!prefs.loadCredentials().isConfigured) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "No working IPTV playlist to check. Add one under IPTV Playlists first.")
            }.toString()
        }
        syncEngine.triggerSync(isManual = true)
        return """{"ok":true}"""
    }

    private fun handlePullCloudCatalog(): String {
        val count = syncEngine.pullCatalogFromCloud()
        return JSONObject().apply {
            put("ok", true)
            put("count", count)
            put("message", "Catalog pulled from cloud ($count titles)")
        }.toString()
    }

    /** Facts for the "Report a problem" screen. Contains no passwords, tokens or stream addresses. */
    private fun handleGetDiag(): String {
        val (enriched, total) = db.getEnrichmentCountsCached()
        return JSONObject().apply {
            put("ok", true)
            put("appVersion", com.streamvault.tv.BuildConfig.VERSION_NAME)
            put("device", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
            put("titles", total)
            put("enriched", enriched)
            put("cloudPending", db.countCloudPending())
            put("cloudPausedUntil", syncEngine.cloudPausedUntilMs())
            put("signedIn", !prefs.getAuthToken().isNullOrBlank())
            put("lastCrash", prefs.lastCrash ?: JSONObject.NULL)
            put("lines", JSONArray(DiagLog.recent(40)))
            put("report", JSONArray(buildFullReport(enriched, total)))
        }.toString()
    }

    /** Everything needed to find a problem without guessing. Also saved as a text file on the TV (see the last line of the report). */
    private fun buildFullReport(enriched: Int, total: Int): List<String> {
        val out = mutableListOf<String>()
        val until = syncEngine.cloudPausedUntilMs()
        out += "=== SUMMARY ==="
        out += "StreamVault ${com.streamvault.tv.BuildConfig.VERSION_NAME} | ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}"
        out += "Titles: $total | with details: $enriched | waiting for the cloud: ${db.countCloudPending()} | cloud paused: ${if (until > System.currentTimeMillis()) "yes" else "no"} | signed in: ${if (prefs.getAuthToken().isNullOrBlank()) "no" else "yes"}"
        run { val ap = getActiveUserProfile(); out += "Active profile: ${ap.name} | Kids mode (saved): ${if (ap.isKids) "ON" else "off"} | 18+ visible: ${prefs.isAdultVaultUnlocked()} | Extras visible: ${prefs.isExtrasUnlocked()}" }
        out += if (prefs.lastCrash != null) "Last crash: ${String(prefs.lastCrash!!.toByteArray()).take(300)}" else "No crash recorded."
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
            val rt = Runtime.getRuntime()
            out += "Memory: TV free ${mi.availMem / 1048576} of ${mi.totalMem / 1048576} MB (low-memory: ${mi.lowMemory}) | app heap ${(rt.totalMemory() - rt.freeMemory()) / 1048576} of ${rt.maxMemory() / 1048576} MB | threads ${Thread.activeCount()}"
        }
        runCatching { out += "CPU load (1/5/15 min): " + java.io.File("/proc/loadavg").readText().trim().split(" ").take(3).joinToString(" / ") }
        out += "Last full catalogue refresh: ${if (prefs.lastFullSyncTimestamp > 0) java.util.Date(prefs.lastFullSyncTimestamp).toString() else "never"} | last started: ${if (prefs.lastSyncAttemptTimestamp > 0) java.util.Date(prefs.lastSyncAttemptTimestamp).toString() else "never"}"
        out += "Sync state now: ${syncEngine.syncState.value.phase}"
        out += "=== FILL AND IMPORT ==="
        out += DiagStats.fillLine()
        out += "=== SLOWEST REQUEST TYPES (since the app started) ==="
        out += DiagStats.endpointLines().ifEmpty { listOf("(none yet)") }
        out += "=== HOME ROWS (ms each time they were worked out) ==="
        out += DiagStats.homeRowLines().ifEmpty { listOf("(not opened yet)") }
        out += "=== DETAILS COVERAGE (normal titles only; Adult and Extras not counted) ==="
        out += runCatching { db.coverageLines() }.getOrElse { listOf("coverage failed: ${it.message}") }
        out += "Recently merged listings: " + (db.mergedTitleLines(8).ifEmpty { listOf("none") }).joinToString("  ||  ")
        out += "=== DATABASE ==="
        out += runCatching { db.diagFacts() }.getOrElse { listOf("database facts failed: ${it.message}") }
        out += "=== SCREEN (freezes over 200 ms, errors, tab opening times) ==="
        out += DiagStats.jsRecent(30).ifEmpty { listOf("(nothing reported yet)") }
        out += "=== LATEST EVENTS ==="
        out += DiagLog.recent(45)
        runCatching {
            val dir = context.getExternalFilesDir(null)
            if (dir != null) {
                java.io.File(dir, "streamvault-report.txt").writeText(out.joinToString("\n"))
                out += "(Full text copy saved on the TV: Android/data/com.streamvault.tv/files/streamvault-report.txt)"
            }
        }
        return out
    }

    private fun handleDiagFromScreen(bodyStr: String): String {
        runCatching {
            val arr = JSONObject(bodyStr.ifBlank { "{}" }).optJSONArray("events") ?: return@runCatching
            DiagStats.js((0 until minOf(arr.length(), 40)).map { arr.optString(it, "") })
        }
        return """{"ok":true}"""
    }

    private fun buildSyncObj(): JSONObject {
        val (enriched, total) = db.getEnrichmentCountsCached()
        val syncState = syncEngine.syncState.value
        return JSONObject().apply {
            put("isSyncing", syncState.isSyncing)
            put("phase", syncState.phase)
            put("newlyAddedCount", syncState.newlyAddedCount)
            put("totalMovies", total)
            put("totalSeries", 0)
            put("enrichedCount", enriched)
            put("totalToEnrich", total)
            put("percentComplete", if (total > 0) (enriched * 100) / total else 100)
            put("stage", syncState.stage)
            put("processedItems", syncState.processedItems)
            put("estimatedTotal", syncState.estimatedTotal)
            put("removedCount", syncState.removedCount)
            put("note", syncState.note ?: JSONObject.NULL)
            put("error", syncState.errorMessage ?: JSONObject.NULL)
            put("lastSyncTimestamp", prefs.lastFullSyncTimestamp)
                }
    }

    private fun handleGetSyncStatus(): String {
        return JSONObject().apply {
            put("ok", true)
            put("syncStatus", buildSyncObj())
            put("lastSyncTimestamp", prefs.lastFullSyncTimestamp)
            put("syncState", syncEngine.syncState.value.phase)
        }.toString()
    }

    private fun handleFactoryReset(): String {
        prefs.clearAuthSession()
        prefs.saveCredentials(XtreamCredentials())
        prefs.clearRecentSearches()
        prefs.lockAllVaults()
        db.clearCatalog()
        return """{"ok":true,"message":"Factory reset complete"}"""
    }

    private fun handleSignOut(): String {
        prefs.clearAuthSession()
        prefs.saveCredentials(XtreamCredentials())
        prefs.clearRecentSearches()
        prefs.lockAllVaults()
        db.clearCatalog()
        return """{"ok":true,"message":"Signed out successfully"}"""
    }

    private fun handleSetSession(bodyStr: String): String {
        return try {
            val json = JSONObject(bodyStr)
            val token = json.optString("token", "").ifBlank { json.optString("authToken", "") }
            val email = json.optString("email", "")
            val displayName = json.optString("displayName", "")
            if (token.isNotBlank()) {
                prefs.setAuthToken(token)
                if (email.isNotBlank()) prefs.setAccountEmail(email)
                if (displayName.isNotBlank()) prefs.setAccountDisplayName(displayName)
                """{"ok":true,"authenticated":true}"""
            } else {
                """{"ok":false,"error":"Token missing"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.message}"}"""
        }
    }

    private fun handleGetPlaylists(): String {
        val creds = prefs.loadCredentials()
        val (enriched, total) = db.getEnrichmentCountsCached()
        val syncState = syncEngine.syncState.value
        val playlistsArr = JSONArray()

        if (creds.serverUrl.isNotBlank() && creds.username.isNotBlank()) {
            val pl = JSONObject().apply {
                put("playlist_id", "local_pl_primary")
                put("name", creds.playlistName.ifBlank { "Primary IPTV" })
                put("server_url", creds.serverUrl)
                put("username", creds.username)
                put("is_enabled", 1)
                put("status", when {
                    syncState.isSyncing -> "syncing"
                    syncState.errorMessage != null -> "failed"
                    else -> "working"
                })
                put("total_titles", total)
                put("enriched_titles", enriched)
                put("last_sync_at", System.currentTimeMillis())
            }
            playlistsArr.put(pl)
        }

        return JSONObject().apply {
            put("success", true)
            put("playlists", playlistsArr)
        }.toString()
    }

    private fun handleAddPlaylist(bodyStr: String): String {
        handleSaveCredentials(bodyStr)
        return JSONObject().apply {
            put("success", true)
            put("message", "Playlist added")
        }.toString()
    }

    private fun handleUpdatePlaylist(bodyStr: String): String {
        val obj = JSONObject(bodyStr.ifBlank { "{}" })
        // Switching a playlist on/off only changes the cloud record: nothing to re-download
        if (obj.has("isEnabled") && !obj.has("serverUrl")) {
            return JSONObject().apply { put("success", true); put("message", "Playlist updated") }.toString()
        }
        handleSaveCredentials(bodyStr)
        return JSONObject().apply {
            put("success", true)
            put("message", "Playlist updated")
        }.toString()
    }

    /** Stops using the playlist on this TV: forgets the login and removes its titles. Watch progress is kept. */
    private fun handleClearPlaylist(): String {
        val current = prefs.loadCredentials()
        prefs.saveCredentials(current.copy(serverUrl = "", username = "", password = ""))
        db.clearTitlesOnly()
        prefs.lastFullSyncTimestamp = 0L
        return JSONObject().apply {
            put("success", true)
            put("message", "Playlist removed")
        }.toString()
    }

    private fun handleDeletePlaylist(@Suppress("UNUSED_PARAMETER") path: String): String = handleClearPlaylist()

    // --- Helpers ---

    private fun mediaItemToJson(item: MediaItem): JSONObject {
        return JSONObject().apply {
            put("dedupKey", item.dedupKey)
            put("primaryStreamId", item.primaryStreamId)
            put("tmdbId", item.tmdbId)
            put("imdbId", item.imdbId)
            put("mediaType", item.mediaType.name)
            put("cleanTitle", item.cleanTitle)
            put("rawTitle", item.rawTitle)
            put("year", item.year)
            put("rating", item.rating)
            put("voteCount", item.voteCount)
            put("genres", JSONArray(item.genres))
            put("plot", item.plot)
            put("cast", JSONArray(item.cast))
            put("director", item.director)
            put("runtimeMins", item.runtimeMins)
            put("posterUrl", item.posterUrl)
            put("backdropUrl", item.backdropUrl)
            put("language", item.language)
            put("qualityBadges", JSONArray(item.qualityBadges))
            put("inWatchlist", item.inWatchlist)
            put("isWatched", item.isWatched)
            put("resumePositionMs", item.resumePositionMs)
            put("durationMs", item.durationMs)
            put("isAdult", item.isAdult)
            put("isExtra", item.isExtra)
            put("certification", item.certification)
            put("ratingSource", item.ratingSource)
            put("userRating", item.userRating)
            put("versions", JSONArray(item.versions.map { v ->
                JSONObject().apply {
                    put("streamId", v.streamId)
                    put("rawTitle", v.rawTitle)
                    put("languageTag", v.languageTag)
                    put("qualityTag", v.qualityTag)
                    put("containerExtension", v.containerExtension)
                }
            }))
        }
    }

    private fun mediaListToJsonArray(items: List<MediaItem>): JSONArray {
        val arr = JSONArray()
        val seasonCounts = db.seasonCountsFor(items.filter { it.mediaType == MediaType.SERIES }.map { it.primaryStreamId })
        for (item in items) {
            val json = mediaItemToJson(item)
            val n = seasonCounts[item.primaryStreamId] ?: 0
            if (item.mediaType == MediaType.SERIES && n > 0) json.put("seasonTag", if (n == 1) "S1" else "$n Seasons")
            arr.put(json)
        }
        return arr
    }

    internal fun isVersionNewer(latest: String, current: String): Boolean {
        fun parts(v: String): List<Int> {
            val core = v.trim().removePrefix("v").removePrefix("V").substringBefore("-")
            if (core.isBlank()) return emptyList()
            return core.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        }
        val a = parts(latest)
        val b = parts(current)
        if (a.isEmpty() || b.isEmpty()) return false
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }

    private fun handleCheckUpdate(): String {
        val currentVersion = com.streamvault.tv.BuildConfig.VERSION_NAME
        val defaultUrl = "https://github.com/waheedkhan10001/streamvault-tv/releases"
        return try {
            val conn = (java.net.URL("https://api.github.com/repos/waheedkhan10001/streamvault-tv/releases/latest").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "StreamVaultTV/$currentVersion")
                connectTimeout = 5000
                readTimeout = 5000
            }
            val code = conn.responseCode
            val body = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            } finally {
                conn.disconnect()
            }
            if (code !in 200..299) {
                return JSONObject().apply {
                    put("ok", false)
                    put("currentVersion", currentVersion)
                    put("updateAvailable", false)
                    put("releaseUrl", defaultUrl)
                    put("error", if (code == 404) "No published releases found" else "GitHub returned HTTP $code")
                }.toString()
            }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            val cleanLatest = tag.removePrefix("v").removePrefix("V")
            val releaseUrl = json.optString("html_url", defaultUrl).ifBlank { defaultUrl }
            val available = cleanLatest.isNotBlank() && isVersionNewer(cleanLatest, currentVersion)
            JSONObject().apply {
                put("ok", true)
                put("currentVersion", currentVersion)
                put("latestVersion", cleanLatest.ifBlank { currentVersion })
                put("updateAvailable", available)
                put("releaseUrl", releaseUrl)
            }.toString()
        } catch (e: Exception) {
            JSONObject().apply {
                put("ok", false)
                put("currentVersion", currentVersion)
                put("updateAvailable", false)
                put("releaseUrl", defaultUrl)
                put("error", e.message ?: "Offline")
            }.toString()
        }
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            val parts = pair.split("=", limit = 2)
            if (parts.size == 2) {
                map[java.net.URLDecoder.decode(parts[0], "UTF-8")] =
                    java.net.URLDecoder.decode(parts[1], "UTF-8")
            }
        }
        return map
    }
}
