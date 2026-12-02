package com.streamvault.tv.data

/**
 * Ranks multi-version stream copies accurately before and after file-size probing (#35).
 * CAM/TS copies always rank last; clean high-res/high-source prints win cleanly, and
 * known file sizes refine ordering by estimated bitrate (size / runtime).
 */
object PrintRanker {
    private val CAM_TS_REGEX = Regex("""(?<![a-z0-9])(cam|hdcam|camrip|telesync|hdts|ts|telecine|tc|workprint|wp|screener|scr|dvdscr)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val RES_4K_REGEX = Regex("""(?<![a-z0-9])(4k|2160p|uhd)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val RES_1080_REGEX = Regex("""(?<![a-z0-9])(1080p|fhd|full\s*hd)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val RES_720_REGEX = Regex("""(?<![a-z0-9])(720p|hd)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val RES_480_REGEX = Regex("""(?<![a-z0-9])(480p|sd|dvdrip)(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    private val SRC_REMUX_REGEX = Regex("""(?<![a-z0-9])remux(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val SRC_BLURAY_REGEX = Regex("""(?<![a-z0-9])(blu[\s.-]?ray|bdrip|brrip)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val SRC_WEBDL_REGEX = Regex("""(?<![a-z0-9])web[\s.-]?dl(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val SRC_WEBRIP_REGEX = Regex("""(?<![a-z0-9])web[\s.-]?rip(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    private val HDR_DV_REGEX = Regex("""(?<![a-z0-9])(dolby[\s.-]?vision|dovi|dv|hdr10\+?|hdr)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val AUDIO_ATMOS_REGEX = Regex("""(?<![a-z0-9])(atmos|truehd|dts[\s.-]?hd)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val AUDIO_SURROUND_REGEX = Regex("""(?<![a-z0-9])(5\.1|7\.1|dd\+|eac3|ac3|dts)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val AUDIO_MULTI_REGEX = Regex("""(?<![a-z0-9])(multi[\s.-]?audio|dual[\s.-]?audio|multi)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val CODEC_MODERN_REGEX = Regex("""(?<![a-z0-9])(av1|hevc|h\.?265|x265)(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    fun isCamOrTs(rawTitle: String, qualityTag: String = ""): Boolean {
        val text = "$rawTitle $qualityTag"
        return CAM_TS_REGEX.containsMatchIn(text)
    }

    fun bitrateKbps(sizeBytes: Long, runtimeMins: Int): Int {
        if (sizeBytes <= 0L || runtimeMins <= 0) return 0
        val secs = runtimeMins.toLong() * 60L
        return ((sizeBytes * 8L / 1000L) / secs).toInt().coerceAtLeast(0)
    }

    fun scoreVersion(version: StreamVersion, sizeBytes: Long = 0L, runtimeMins: Int = 0): Int {
        val text = "${version.rawTitle} ${version.qualityTag} ${version.languageTag}"
        if (isCamOrTs(version.rawTitle, version.qualityTag)) return 1

        var score = 100
        score += when {
            RES_4K_REGEX.containsMatchIn(text) -> 400
            RES_1080_REGEX.containsMatchIn(text) -> 300
            RES_720_REGEX.containsMatchIn(text) -> 200
            RES_480_REGEX.containsMatchIn(text) -> 100
            else -> 150
        }
        score += when {
            SRC_REMUX_REGEX.containsMatchIn(text) -> 120
            SRC_BLURAY_REGEX.containsMatchIn(text) -> 100
            SRC_WEBDL_REGEX.containsMatchIn(text) -> 85
            SRC_WEBRIP_REGEX.containsMatchIn(text) -> 65
            else -> 25
        }
        if (HDR_DV_REGEX.containsMatchIn(text)) score += 45
        score += when {
            AUDIO_ATMOS_REGEX.containsMatchIn(text) -> 30
            AUDIO_SURROUND_REGEX.containsMatchIn(text) -> 20
            AUDIO_MULTI_REGEX.containsMatchIn(text) -> 10
            else -> 0
        }
        if (CODEC_MODERN_REGEX.containsMatchIn(text)) score += 15
        if (version.subtitleTag.isNotBlank()) score += 5

        if (sizeBytes > 0L) {
            val kbps = bitrateKbps(sizeBytes, runtimeMins)
            if (kbps > 0) {
                score += (kbps / 250).coerceIn(1, 80)
            } else {
                val mb = (sizeBytes / (1024L * 1024L)).toInt()
                score += (mb / 250).coerceIn(1, 40)
            }
        }
        return score
    }

    fun sortVersions(
        versions: List<StreamVersion>,
        cachedSizes: Map<String, Long> = emptyMap(),
        runtimeMins: Int = 0
    ): List<StreamVersion> {
        if (versions.size <= 1) return versions
        return versions.sortedWith(
            compareByDescending<StreamVersion> {
                scoreVersion(it, cachedSizes[it.streamId] ?: 0L, runtimeMins)
            }.thenBy { it.streamId }
        )
    }
}
