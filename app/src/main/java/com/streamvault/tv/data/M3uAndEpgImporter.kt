package com.streamvault.tv.data

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Streaming M3U playlist & XMLTV EPG parsers built for low-RAM Android TV devices (#40, #41).
 */
object M3uAndEpgImporter {
    private val EXTINF_ATTR_REGEX = Regex("""([A-Za-z0-9_-]+)="([^"]*)"""")
    private val SEASON_EP_REGEX = Regex("""(?i)(?:^|[\s._-])S(\d{1,2})[\s._-]?E(\d{1,3})(?:$|[\s._-])""")
    private val ALT_SEASON_EP_REGEX = Regex("""(?i)(?:^|[\s._-])(\d{1,2})x(\d{1,3})(?:$|[\s._-])""")
    private val VOD_EXT_REGEX = Regex("""(?i)\.(mp4|mkv|avi|mov|m4v|wmv|flv|webm)(\?.*)?$""")
    private val VOD_GROUP_HINT_REGEX = Regex("""(?i)(movie|film|vod|series|season|episode|cinema)""")

    data class M3uEntry(
        val title: String,
        val streamUrl: String,
        val groupTitle: String = "",
        val tvgId: String = "",
        val tvgName: String = "",
        val tvgLogo: String = "",
        val isSeries: Boolean = false,
        val seriesName: String = "",
        val seasonNumber: Int = 0,
        val episodeNumber: Int = 0,
        val isVod: Boolean = false
    )

    data class EpgProgram(
        val channelId: String,
        val title: String,
        val startMs: Long,
        val stopMs: Long,
        val description: String = ""
    )

    fun parseM3uStream(input: InputStream, onEntry: (M3uEntry) -> Unit): Int {
        var count = 0
        var pendingMeta: String? = null
        BufferedReader(InputStreamReader(input, Charsets.UTF_8), 65536).use { reader ->
            var line = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    if (trimmed.startsWith("#EXTINF", ignoreCase = true)) {
                        pendingMeta = trimmed
                    } else if (!trimmed.startsWith("#") && pendingMeta != null) {
                        val entry = buildM3uEntry(pendingMeta!!, trimmed)
                        pendingMeta = null
                        if (entry != null) {
                            onEntry(entry)
                            count++
                        }
                    }
                }
                line = reader.readLine()
            }
        }
        return count
    }

    private fun buildM3uEntry(extinf: String, url: String): M3uEntry? {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return null
        }
        val attrs = HashMap<String, String>(8)
        for (m in EXTINF_ATTR_REGEX.findAll(extinf)) {
            attrs[m.groupValues[1].lowercase(Locale.ROOT)] = m.groupValues[2].trim()
        }
        val commaIdx = extinf.lastIndexOf(',')
        val displayTitle = if (commaIdx >= 0 && commaIdx + 1 < extinf.length) {
            extinf.substring(commaIdx + 1).trim()
        } else {
            attrs["tvg-name"].orEmpty()
        }
        if (displayTitle.isBlank()) return null

        val groupTitle = attrs["group-title"].orEmpty()
        val seMatch = SEASON_EP_REGEX.find(displayTitle) ?: ALT_SEASON_EP_REGEX.find(displayTitle)
        val isSeries = seMatch != null || url.contains("/series/", ignoreCase = true)
        val seasonNum = seMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val episodeNum = seMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val seriesName = if (seMatch != null) {
            displayTitle.substring(0, seMatch.range.first).trim(' ', '-', '.', '_')
                .ifBlank { displayTitle }
        } else ""

        val hasVodExt = VOD_EXT_REGEX.containsMatchIn(url)
        val hasVodPath = url.contains("/movie/", ignoreCase = true) || url.contains("/vod/", ignoreCase = true)
        val isVod = isSeries || hasVodExt || hasVodPath ||
            (!url.endsWith(".ts", ignoreCase = true) && !url.endsWith(".m3u8", ignoreCase = true) && VOD_GROUP_HINT_REGEX.containsMatchIn(groupTitle))

        return M3uEntry(
            title = displayTitle,
            streamUrl = url,
            groupTitle = groupTitle,
            tvgId = attrs["tvg-id"].orEmpty(),
            tvgName = attrs["tvg-name"].orEmpty(),
            tvgLogo = attrs["tvg-logo"].orEmpty(),
            isSeries = isSeries,
            seriesName = seriesName,
            seasonNumber = seasonNum,
            episodeNumber = episodeNum,
            isVod = isVod
        )
    }

    /**
     * Streams XMLTV programs using XmlPullParser, keeping only the next [windowHours] for
     * visible channel ids (and at most [maxPrograms] buffered entries for 2 GB RAM safety).
     */
    fun parseXmltvNowNext(
        input: InputStream,
        visibleChannelIds: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
        windowHours: Int = 24,
        maxPrograms: Int = 5000
    ): Map<String, Pair<EpgProgram?, EpgProgram?>> {
        val windowEndMs = nowMs + windowHours.toLong() * 3600_000L
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(input, "UTF-8")

        val buckets = HashMap<String, MutableList<EpgProgram>>()
        var buffered = 0
        var event = parser.eventType
        var inProg = false
        var chId = ""
        var startMs = 0L
        var stopMs = 0L
        var progTitle = ""
        var progDesc = ""
        var currentTag = ""

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name ?: ""
                    if (currentTag == "programme") {
                        chId = parser.getAttributeValue(null, "channel")?.trim().orEmpty()
                        startMs = parseXmltvTime(parser.getAttributeValue(null, "start"))
                        stopMs = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                        progTitle = ""
                        progDesc = ""
                        inProg = chId.isNotBlank() &&
                            (visibleChannelIds.isEmpty() || chId in visibleChannelIds) &&
                            stopMs > nowMs &&
                            startMs in 1..windowEndMs
                    }
                }
                XmlPullParser.TEXT -> if (inProg) {
                    val t = parser.text?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        when (currentTag) {
                            "title" -> if (progTitle.isEmpty()) progTitle = t
                            "desc" -> if (progDesc.isEmpty()) progDesc = t.take(240)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "programme") {
                        if (inProg && progTitle.isNotBlank() && buffered < maxPrograms) {
                            val list = buckets.getOrPut(chId) { ArrayList(4) }
                            if (list.size < 6) {
                                list.add(EpgProgram(chId, progTitle, startMs, stopMs, progDesc))
                                buffered++
                            }
                        }
                        inProg = false
                        currentTag = ""
                    } else {
                        currentTag = ""
                    }
                }
            }
            event = parser.next()
        }

        val out = HashMap<String, Pair<EpgProgram?, EpgProgram?>>(buckets.size)
        for ((id, progs) in buckets) {
            progs.sortBy { it.startMs }
            val current = progs.firstOrNull { nowMs in it.startMs..it.stopMs }
            val next = progs.firstOrNull { it.startMs >= (current?.stopMs ?: nowMs) && it != current }
            if (current != null || next != null) {
                out[id] = current to next
            }
        }
        return out
    }

    internal fun parseXmltvTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val clean = raw.trim()
        val withTz = if (clean.length >= 19 && (clean[15] == '+' || clean[15] == '-')) {
            clean.take(14) + " " + clean.substring(15, 20)
        } else {
            clean.take(14)
        }
        val patterns = if (withTz.length > 14) arrayOf("yyyyMMddHHmmss Z", "yyyyMMddHHmm Z")
        else arrayOf("yyyyMMddHHmmss", "yyyyMMddHHmm")
        for (pat in patterns) {
            val sdf = SimpleDateFormat(pat, Locale.US).apply {
                if (pat.indexOf('Z') < 0) timeZone = TimeZone.getTimeZone("UTC")
            }
            runCatching { sdf.parse(withTz)?.time }.getOrNull()?.let { return it }
        }
        return 0L
    }
}
