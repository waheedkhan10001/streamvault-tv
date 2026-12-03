package com.streamvault.tv.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Built-in Online Multi-Language Subtitle Downloader (#17-#20).
 * Queries Wyzie Subs + Stremio OpenSubtitles fallback in parallel, ranks results by
 * language preference, release-name match, non-hearing-impaired preference, and download count,
 * remembers per-title timing offsets, and prunes old cached files.
 */
class SubtitleService(private val context: Context) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val subtitleCacheDir = File(context.cacheDir, "downloaded_subs").apply { mkdirs() }

    private val langCodeToName = mapOf(
        "en" to "English",
        "ur" to "Urdu",
        "hi" to "Hindi",
        "ar" to "Arabic",
        "es" to "Spanish",
        "fr" to "French",
        "de" to "German",
        "tr" to "Turkish",
        "ko" to "Korean",
        "ja" to "Japanese",
        "pt" to "Portuguese",
        "ru" to "Russian",
        "it" to "Italian",
        "fa" to "Persian"
    )

    companion object {
        private val NON_ALNUM_UNICODE = Regex("""[^\p{L}\p{N}]+""")
        private val TOKEN_SPLIT_REGEX = Regex("""[^\p{L}\p{N}]+""")
        private val ISO3_TO_ISO2 = mapOf(
            "eng" to "en",
            "urd" to "ur",
            "hin" to "hi",
            "ara" to "ar",
            "spa" to "es",
            "fre" to "fr",
            "fra" to "fr",
            "deu" to "de",
            "ger" to "de",
            "tur" to "tr",
            "kor" to "ko",
            "jpn" to "ja",
            "por" to "pt",
            "pob" to "pt",
            "rus" to "ru",
            "ita" to "it",
            "per" to "fa",
            "fas" to "fa"
        )
        private val RELEASE_TAGS = setOf(
            "4k", "2160p", "1080p", "720p", "480p", "bluray", "bdrip", "brrip", "remux",
            "webdl", "web", "webrip", "hdrip", "hevc", "x265", "h265", "x264", "h264",
            "av1", "hdr", "hdr10", "atmos", "ddp5", "ac3", "dts", "dual", "yts", "rarbg"
        )

        /**
         * Unicode-aware title normalization (#18): keeps letters and digits from Urdu, Hindi, Arabic,
         * accented Latin, etc. while stripping punctuation and collapsing whitespace.
         */
        fun normalizeTitle(t: String): String =
            Normalizer.normalize(t, Normalizer.Form.NFKC)
                .lowercase(Locale.ROOT)
                .replace(NON_ALNUM_UNICODE, "")

        fun normalizeLanguageCode(raw: String): String {
            val clean = raw.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
            return ISO3_TO_ISO2[clean] ?: clean
        }

        /**
         * Ranks subtitles by:
         * 1) Preferred language order
         * 2) Release-name match against [releaseHint]
         * 3) Non-hearing-impaired before HI
         * 4) Higher download count
         */
        fun rankSubtitles(
            tracks: List<SubtitleTrackItem>,
            preferredLangs: List<String>,
            releaseHint: String = ""
        ): List<SubtitleTrackItem> {
            val normPrefs = preferredLangs.map { normalizeLanguageCode(it) }
            val hintTokens = tokenizeRelease(releaseHint)
            return tracks.sortedWith(
                compareBy<SubtitleTrackItem> { item ->
                    val idx = normPrefs.indexOf(normalizeLanguageCode(item.languageCode))
                    if (idx >= 0) idx else 999
                }.thenByDescending { item ->
                    releaseMatchScore(item.releaseName, hintTokens)
                }.thenBy { item ->
                    if (item.isHearingImpaired) 1 else 0
                }.thenByDescending { item ->
                    item.downloadCount
                }.thenBy { item ->
                    item.languageName
                }
            )
        }

        private fun tokenizeRelease(text: String): Set<String> {
            if (text.isBlank()) return emptySet()
            return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .lowercase(Locale.ROOT)
                .split(TOKEN_SPLIT_REGEX)
                .filter { it.length >= 2 }
                .toSet()
        }

        private fun releaseMatchScore(releaseName: String, hintTokens: Set<String>): Int {
            if (releaseName.isBlank() || hintTokens.isEmpty()) return 0
            val relTokens = tokenizeRelease(releaseName)
            var score = 0
            for (tok in relTokens) {
                if (tok in hintTokens) {
                    score += if (tok in RELEASE_TAGS) 3 else 1
                }
            }
            return score
        }

        /**
         * Picks the TMDB id out of a search answer, but ONLY when it is certainly the same title:
         * the name must match exactly (ignoring punctuation/case) and, for movies, the year must match exactly.
         * Anything less sure returns 0 (no subtitles are better than another film's subtitles).
         */
        fun pickExactMatch(searchJson: String, title: String, year: Int, isSeries: Boolean): Int {
            val results = runCatching { JSONObject(searchJson).optJSONArray("results") }.getOrNull() ?: return 0
            val want = normalizeTitle(title)
            if (want.isEmpty()) return 0
            for (i in 0 until results.length()) {
                val o = results.optJSONObject(i) ?: continue
                val name = if (isSeries) o.optString("name") else o.optString("title")
                val original = if (isSeries) o.optString("original_name") else o.optString("original_title")
                if (normalizeTitle(name) != want && normalizeTitle(original) != want) continue
                if (!isSeries) {
                    val y = o.optString("release_date").take(4).toIntOrNull() ?: 0
                    if (year <= 1900 || y != year) continue
                }
                val id = o.optInt("id", 0)
                if (id > 0) return id
            }
            return 0
        }
    }

    /** For a title the app never found a TMDB/IMDb id for: asks TMDB (through the cloud) once, at play time, and accepts only an exact match. */
    suspend fun resolveTmdbIdByTitle(cloudBase: String, token: String, title: String, year: Int, isSeries: Boolean): Int = withContext(Dispatchers.IO) {
        if (token.isBlank() || title.isBlank()) return@withContext 0
        runCatching {
            val type = if (isSeries) "tv" else "movie"
            val q = java.net.URLEncoder.encode(title, "UTF-8")
            val yearParam = if (!isSeries && year > 1900) "&year=$year" else ""
            val req = Request.Builder().url("$cloudBase/api/tmdb/search/$type?query=$q$yearParam")
                .header("Authorization", "Bearer $token").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) 0 else pickExactMatch(resp.body?.string().orEmpty(), title, year, isSeries)
            }
        }.getOrDefault(0)
    }

    /**
     * Searches online subtitle providers (Wyzie + OpenSubtitles Stremio addon fallback) in parallel,
     * then ranks matches by preferred languages, release similarity, non-HI, and download count.
     */
    suspend fun searchOnlineSubtitles(
        tmdbId: Int,
        imdbId: String,
        season: Int? = null,
        episode: Int? = null,
        preferredLangs: List<String> = listOf("en", "ur", "hi", "ar"),
        releaseHint: String = ""
    ): List<SubtitleTrackItem> = withContext(Dispatchers.IO) {
        val lookupId = when {
            tmdbId > 0 -> tmdbId.toString()
            imdbId.isNotBlank() -> imdbId
            else -> return@withContext emptyList()
        }

        val combined = coroutineScope {
            val wyzieDeferred = async { fetchFromWyzie(lookupId, season, episode) }
            val fallbackDeferred = async {
                if (imdbId.startsWith("tt", ignoreCase = true)) {
                    fetchFromOpenSubtitlesFallback(imdbId, season, episode)
                } else {
                    emptyList()
                }
            }
            val primary = wyzieDeferred.await()
            val backup = fallbackDeferred.await()
            (primary + backup).distinctBy { it.downloadUrl }
        }

        rankSubtitles(combined, preferredLangs, releaseHint)
    }

    private fun fetchFromWyzie(lookupId: String, season: Int?, episode: Int?): List<SubtitleTrackItem> {
        val list = mutableListOf<SubtitleTrackItem>()
        runCatching {
            val epParams = if (season != null && episode != null) "&season=$season&episode=$episode" else ""
            val url = "https://sub.wyzie.ru/search?id=$lookupId$epParams"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "StreamVaultTV/1.0")
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val body = resp.body?.string() ?: return@use
                val arr = JSONArray(body)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = obj.optString("id", "sub_$i")
                    val subUrl = obj.optString("url")
                    val langCode = normalizeLanguageCode(obj.optString("language", "en"))
                    val displayLang = obj.optString("display", langCodeToName[langCode] ?: langCode.uppercase(Locale.ROOT))
                    val format = obj.optString("format", "srt")
                    val relName = obj.optString("release", obj.optString("fileName", ""))
                    val isHi = obj.optBoolean("isHearingImpaired", obj.optBoolean("hearingImpaired", obj.optBoolean("hi", false)))
                    val downloads = obj.optInt("downloadCount", obj.optInt("downloads", 0))
                    if (subUrl.isNotBlank()) {
                        list.add(
                            SubtitleTrackItem(
                                id = id,
                                label = "Online: $displayLang (${format.uppercase(Locale.ROOT)})",
                                languageCode = langCode,
                                languageName = displayLang,
                                isEmbedded = false,
                                downloadUrl = subUrl,
                                format = format,
                                releaseName = relName,
                                isHearingImpaired = isHi,
                                downloadCount = downloads,
                                sourceProvider = "wyzie"
                            )
                        )
                    }
                }
            }
        }
        return list
    }

    private fun fetchFromOpenSubtitlesFallback(imdbId: String, season: Int?, episode: Int?): List<SubtitleTrackItem> {
        val list = mutableListOf<SubtitleTrackItem>()
        runCatching {
            val endpoint = if (season != null && episode != null) {
                "https://opensubtitles-v3.strem.io/subtitles/series/${imdbId}:${season}:${episode}.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/${imdbId}.json"
            }
            val req = Request.Builder()
                .url(endpoint)
                .header("User-Agent", "StreamVaultTV/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val body = resp.body?.string() ?: return@use
                val arr = JSONObject(body).optJSONArray("subtitles") ?: return@use
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val subUrl = obj.optString("url")
                    val rawLang = obj.optString("lang", "en")
                    val langCode = normalizeLanguageCode(rawLang)
                    val displayLang = langCodeToName[langCode] ?: langCode.uppercase(Locale.ROOT)
                    val id = obj.optString("id", "os_$i")
                    val relName = obj.optString("SubFileName", obj.optString("release", ""))
                    val isHi = obj.optBoolean("SubHearingImpaired", false)
                    val downloads = obj.optInt("SubDownloadsCnt", 0)
                    val format = if (subUrl.contains(".vtt", ignoreCase = true)) "vtt" else "srt"
                    if (subUrl.isNotBlank()) {
                        list.add(
                            SubtitleTrackItem(
                                id = "os_$id",
                                label = "Online: $displayLang (${format.uppercase(Locale.ROOT)})",
                                languageCode = langCode,
                                languageName = displayLang,
                                isEmbedded = false,
                                downloadUrl = subUrl,
                                format = format,
                                releaseName = relName,
                                isHearingImpaired = isHi,
                                downloadCount = downloads,
                                sourceProvider = "opensubtitles"
                            )
                        )
                    }
                }
            }
        }
        return list
    }

    /**
     * Downloads an online subtitle file (.srt / .vtt) and optionally applies a timing offset
     * (e.g. +1.5s or -1.0s) so the user can fix out-of-sync IPTV subtitles on the fly!
     */
    suspend fun downloadAndPrepareSubtitleFile(
        track: SubtitleTrackItem,
        offsetMs: Long = 0L
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val safeId = track.id.replace(Regex("""[^a-zA-Z0-9_-]"""), "_")
            val ext = if (track.format.equals("vtt", true)) "vtt" else "srt"
            val rawFile = File(subtitleCacheDir, "raw_${safeId}.$ext")
            if (!rawFile.exists() || rawFile.length() == 0L) {
                val req = Request.Builder().url(track.downloadUrl).header("User-Agent", "StreamVaultTV/1.0").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val bytes = resp.body?.bytes() ?: return@withContext null
                    val decoded = decodeSubtitleBytes(bytes)
                    rawFile.writeText(decoded, Charsets.UTF_8)
                }
            }
            if (offsetMs == 0L) {
                return@withContext rawFile
            }
            val shiftedFile = File(subtitleCacheDir, "shifted_${offsetMs}_${rawFile.name}")
            val shiftedContent = shiftSrtTimestamps(rawFile.readText(Charsets.UTF_8), offsetMs)
            shiftedFile.writeText(shiftedContent, Charsets.UTF_8)
            shiftedFile
        }.getOrNull()
    }

    /**
     * Prunes downloaded subtitle files and metadata caches older than [maxAgeDays]
     * or exceeding [maxTotalBytes] total disk usage (#20).
     */
    fun pruneSubtitleCache(
        maxAgeDays: Int = 30,
        maxTotalBytes: Long = 50L * 1024L * 1024L,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        var deleted = 0
        val maxAgeMs = maxAgeDays.toLong() * 86_400_000L
        val dirsFiles = mutableListOf<File>()
        subtitleCacheDir.listFiles()?.forEach { dirsFiles.add(it) }
        context.cacheDir.listFiles { f -> f.name.startsWith("subs_") && f.name.endsWith(".json") }
            ?.forEach { dirsFiles.add(it) }

        val remaining = mutableListOf<File>()
        for (f in dirsFiles) {
            if (!f.isFile) continue
            if (nowMs - f.lastModified() > maxAgeMs) {
                if (f.delete()) deleted++
            } else {
                remaining.add(f)
            }
        }

        var totalBytes = remaining.sumOf { it.length() }
        if (totalBytes > maxTotalBytes) {
            val oldestFirst = remaining.sortedBy { it.lastModified() }
            for (f in oldestFirst) {
                if (totalBytes <= maxTotalBytes) break
                val len = f.length()
                if (f.delete()) {
                    totalBytes -= len
                    deleted++
                }
            }
        }
        return deleted
    }

    private val SRT_TIME_LINE_REGEX = Regex(
        """(\d{2}):(\d{2}):(\d{2})[,.](\d{3})\s*-->\s*(\d{2}):(\d{2}):(\d{2})[,.](\d{3})"""
    )

    private fun shiftSrtTimestamps(srtText: String, offsetMs: Long): String {
        return SRT_TIME_LINE_REGEX.replace(srtText) { match ->
            val startMs = parseSrtTime(
                match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4]
            )
            val endMs = parseSrtTime(
                match.groupValues[5], match.groupValues[6], match.groupValues[7], match.groupValues[8]
            )
            val newStart = (startMs + offsetMs).coerceAtLeast(0L)
            val newEnd = (endMs + offsetMs).coerceAtLeast(newStart + 100L)
            "${formatSrtTime(newStart)} --> ${formatSrtTime(newEnd)}"
        }
    }

    private fun decodeSubtitleBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) {
            return utf8
        }
        return runCatching {
            String(bytes, Charset.forName("windows-1256"))
        }.getOrElse {
            String(bytes, Charsets.ISO_8859_1)
        }
    }

    private fun parseSrtTime(h: String, m: String, s: String, ms: String): Long {
        return h.toLong() * 3600_000L + m.toLong() * 60_000L + s.toLong() * 1000L + ms.toLong()
    }

    private fun formatSrtTime(totalMs: Long): String {
        val h = totalMs / 3600_000L
        val rem1 = totalMs % 3600_000L
        val m = rem1 / 60_000L
        val rem2 = rem1 % 60_000L
        val s = rem2 / 1000L
        val ms = rem2 % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, ms)
    }
}
