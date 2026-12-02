package com.streamvault.tv.data

import java.text.Normalizer
import java.util.Calendar
import java.util.Locale

/**
 * Cleans messy IPTV stream titles such as:
 *   "|EN| [4K-HEVC] Gladiator II (2024) [MULTI-SUB]"
 *   "EN - Dune: Part Two (2024) BluRay"
 *   "HI - Jawan 2023 FHD Dual Audio"
 *
 * Extracts:
 *   - Clean searchable title
 *   - 4-digit Release Year (1888 .. currentYear+2) while preserving title-embedded years
 *   - Language ("English", "Hindi", "Urdu", ..., or "Unknown" when unspecified)
 *   - Quality badges & print attributes (resolution, source, codec, HDR, audio)
 *   - Subtitle hints
 *   - Canonical deduplication key
 */
object TitleParser {

    data class ParsedTitleInfo(
        val cleanTitle: String,
        val year: Int,
        val language: String,
        val qualityBadges: List<String>,
        val subtitleHint: String,
        val inferredGenres: List<String>,
        val dedupKey: String,
        val resolutionTag: String = "",
        val sourceTag: String = "",
        val codecTag: String = "",
        val hdrTag: String = "",
        val audioTag: String = ""
    )

    private val LANGUAGE_PREFIX_MAP = mapOf(
        "EN" to "English",
        "ENG" to "English",
        "ENGLISH" to "English",
        "US" to "English",
        "UK" to "English",
        "HI" to "Hindi",
        "HIN" to "Hindi",
        "HINDI" to "Hindi",
        "BOLLYWOOD" to "Hindi",
        "IND" to "Hindi",
        "IN" to "Hindi",
        "UR" to "Urdu",
        "URDU" to "Urdu",
        "PK" to "Urdu",
        "PAK" to "Urdu",
        "PUNJABI" to "Punjabi",
        "AR" to "Arabic",
        "ARA" to "Arabic",
        "ARABIC" to "Arabic",
        "TR" to "Turkish",
        "TUR" to "Turkish",
        "TURKISH" to "Turkish",
        "KR" to "Korean",
        "KOR" to "Korean",
        "KOREAN" to "Korean",
        "JA" to "Japanese",
        "JP" to "Japanese",
        "JAP" to "Japanese",
        "JAPANESE" to "Japanese",
        "ANIME" to "Japanese",
        "ES" to "Spanish",
        "ESP" to "Spanish",
        "LAT" to "Spanish",
        "SPA" to "Spanish",
        "SPANISH" to "Spanish",
        "FR" to "French",
        "FRE" to "French",
        "VF" to "French",
        "FRENCH" to "French",
        "DE" to "German",
        "GER" to "German",
        "GERMAN" to "German",
        "IT" to "Italian",
        "ITA" to "Italian",
        "ITALIAN" to "Italian",
        "PT" to "Portuguese",
        "BR" to "Portuguese",
        "PORTUGUESE" to "Portuguese",
        "RU" to "Russian",
        "RUSSIAN" to "Russian",
        "PL" to "Polish",
        "POLISH" to "Polish",
        "NL" to "Dutch",
        "DUTCH" to "Dutch",
        "FA" to "Persian",
        "IR" to "Persian",
        "PERSIAN" to "Persian",
        "TA" to "Tamil",
        "TAMIL" to "Tamil",
        "TE" to "Telugu",
        "TELUGU" to "Telugu",
        "ML" to "Malayalam",
        "MALAYALAM" to "Malayalam",
        "MULTI" to "Multi-Audio",
        "DUAL" to "Multi-Audio"
    )

    private val FULL_LANGUAGE_CATEGORY_RULES: List<Pair<Regex, String>> = listOf(
        "TURKISH" to "Turkish",
        "BOLLYWOOD" to "Hindi",
        "HINDI" to "Hindi",
        "URDU" to "Urdu",
        "PUNJABI" to "Punjabi",
        "ARABIC" to "Arabic",
        "KOREAN" to "Korean",
        "JAPANESE" to "Japanese",
        "ANIME" to "Japanese",
        "SPANISH" to "Spanish",
        "FRENCH" to "French",
        "GERMAN" to "German",
        "ITALIAN" to "Italian",
        "PORTUGUESE" to "Portuguese",
        "RUSSIAN" to "Russian",
        "POLISH" to "Polish",
        "DUTCH" to "Dutch",
        "PERSIAN" to "Persian",
        "TAMIL" to "Tamil",
        "TELUGU" to "Telugu",
        "MALAYALAM" to "Malayalam",
        "ENGLISH" to "English"
    ).map { (word, lang) -> Regex("""(?<![A-Z])$word(?![A-Z])""") to lang }

    // Short codes in category names must be explicit provider tags (e.g. "EN | Movies", "[HI] ...", "DE - ..."),
    // never ordinary English words like "In" in "Turkish Movies In HD".
    private val SHORT_CODE_CATEGORY_RULES: List<Pair<Regex, String>> = listOf(
        "EN", "ENG", "US", "UK",
        "HI", "HIN", "IND", "IN",
        "UR", "PK", "PAK",
        "AR", "ARA",
        "TR", "TUR",
        "KR", "KOR",
        "JA", "JP", "JAP",
        "ES", "ESP", "LAT", "SPA",
        "FR", "FRE", "VF",
        "DE", "GER",
        "IT", "ITA",
        "PT", "BR",
        "RU", "PL", "NL", "FA", "IR", "TA", "TE", "ML"
    ).map { code ->
        val lang = LANGUAGE_PREFIX_MAP[code] ?: "Unknown"
        Regex("""(?:^\s*${code}\s*[\|\-:]|\[\s*${code}\s*\]|\|\s*${code}\s*\|)""") to lang
    }

    private val GENRE_KEYWORDS_IN_FOLDER = mapOf(
        "action" to "Action",
        "adventure" to "Adventure",
        "animat" to "Animation",
        "anime" to "Animation",
        "kids" to "Family",
        "children" to "Family",
        "family" to "Family",
        "disney" to "Family",
        "pixar" to "Animation",
        "comedy" to "Comedy",
        "standup" to "Comedy",
        "stand-up" to "Comedy",
        "crime" to "Crime",
        "mafia" to "Crime",
        "documentary" to "Documentary",
        "docu" to "Documentary",
        "nature" to "Documentary",
        "drama" to "Drama",
        "fantasy" to "Fantasy",
        "history" to "History",
        "biograph" to "History",
        "horror" to "Horror",
        "scary" to "Horror",
        "music" to "Music",
        "mystery" to "Mystery",
        "romance" to "Romance",
        "romantic" to "Romance",
        "sci-fi" to "Sci-Fi",
        "scifi" to "Sci-Fi",
        "science fiction" to "Sci-Fi",
        "marvel" to "Action",
        "dc " to "Action",
        "superhero" to "Action",
        "thriller" to "Thriller",
        "suspense" to "Thriller",
        "war" to "War",
        "western" to "Western"
    )

    // Precompiled Regexes (hoisted to avoid millions of allocations during full catalog sync)
    private val PAREN_YEAR_REGEX = Regex("""[\(\[]\s*((?:18\d\d|19\d\d|20\d\d))\s*[\)\]]""")
    private val BARE_YEAR_REGEX = Regex("""(?:^|[\s._-])((?:18\d\d|19\d\d|20\d\d))(?=$|[\s._-])""")
    private val KNOWN_YEAR_TITLE_REGEX = Regex(
        """(?i)\b(?:Wonder\s+Woman\s+1984|Blade\s+Runner\s+2049|Space\s+1999|1984|2012|1917|1922|2001\s*:|Fahrenheit\s+451)\b"""
    )
    private val BRACKET_YEAR_REGEX = Regex("""\[\s*((?:18\d\d|19\d\d|20\d\d))\s*]""")
    private val BRACKET_TAG_REGEX = Regex("""\[([^\]]+)]|\|([^|]+)\|""")
    private val SINGLE_LEADING_PREFIX_REGEX = Regex("""^\s*\|?([A-Za-z]{2,10})\|?\s*([-:|])\s*""")
    private val COLON_AMBIGUOUS_PREFIXES = setOf("IT", "IN", "US", "UK", "BR", "DE", "PL", "ML", "TA", "TE", "FA", "IR", "AR", "ES")
    private val QUALITY_NOISE_REGEX = Regex(
        """(?i)(?:^|(?<=[\s._\-\(\[]))(?:4K|UHD|2160p|FHD|1080p|HD|720p|480p|AV1|HEVC|x265|H\.?265|x264|H\.?264|HDR10\+?|HDR|Dolby\s*Vision|Dolby\s*Atmos|Atmos|DV|DDP?5\.1|AC3|DTS|BluRay|WEB-?DL|WEBRip|BRRip|DVDRip|HDCAM|CAMRip|HDTS|TSRip|CAM|MULTI-?SUBS?|ESUB|E-?SUB|SUBBED|DUBBED|DUAL[\s_-]*AUDIO|MULTI[\s_-]*AUDIO)(?=$|[\s._\-\)\]])"""
    )
    private val EMPTY_BRACKETS_REGEX = Regex("""\(\s*\)|\[\s*]""")
    private val TRAILING_SEP_REGEX = Regex("""\s+[-:|]\s*$""")
    private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")
    private val NON_ALNUM_UNICODE_REGEX = Regex("""[^\p{L}\p{N}]""")

    private val Q_4K = Regex("""(?<![A-Z0-9])(4K|UHD|2160P)(?![A-Z0-9])""")
    private val Q_1080 = Regex("""(?<![A-Z0-9])(1080P|FHD)(?![A-Z0-9])""")
    private val Q_720 = Regex("""(?<![A-Z0-9])720P(?![A-Z0-9])""")
    private val Q_480 = Regex("""(?<![A-Z0-9])480P(?![A-Z0-9])""")
    private val Q_HEVC = Regex("""(?<![A-Z0-9])(HEVC|X265|H\.?265)(?![A-Z0-9])""")
    private val Q_H264 = Regex("""(?<![A-Z0-9])(X264|H\.?264|AVC)(?![A-Z0-9])""")
    private val Q_AV1 = Regex("""(?<![A-Z0-9])AV1(?![A-Z0-9])""")
    private val Q_HDR10PLUS = Regex("""(?<![A-Z0-9])HDR10\+(?![A-Z0-9])""")
    private val Q_HDR = Regex("""(?<![A-Z0-9])(HDR10?|HDR)(?![A-Z0-9])""")
    private val Q_DV = Regex("""(?<![A-Z0-9])(DOLBY[\s_-]*VISION|DV)(?![A-Z0-9])""")
    private val Q_ATMOS = Regex("""(?<![A-Z0-9])ATMOS(?![A-Z0-9])""")
    private val Q_51 = Regex("""(?<![A-Z0-9])(DDP?5\.1|AC3|DTS|5\.1)(?![A-Z0-9])""")
    private val Q_MULTI_AUDIO = Regex("""(?<![A-Z0-9])(DUAL[\s_-]*AUDIO|MULTI[\s_-]*AUDIO|DUAL)(?![A-Z0-9])""")

    private val SRC_BLURAY = Regex("""(?<![A-Z0-9])(BLURAY|BLU-RAY|BDRIP|REMUX)(?![A-Z0-9])""")
    private val SRC_WEBDL = Regex("""(?<![A-Z0-9])WEB-?DL(?![A-Z0-9])""")
    private val SRC_WEBRIP = Regex("""(?<![A-Z0-9])WEBRIP(?![A-Z0-9])""")
    private val SRC_BRRIP = Regex("""(?<![A-Z0-9])(BRRIP|DVDRIP)(?![A-Z0-9])""")
    private val SRC_CAM = Regex("""(?<![A-Z0-9])(HDCAM|CAMRIP|CAM)(?![A-Z0-9])""")
    private val SRC_TS = Regex("""(?<![A-Z0-9])(HDTS|TSRIP|TELESYNC)(?![A-Z0-9])""")
    private val SRC_TS_BARE = Regex("""(?:^|\s)TS(?=\s|$|\.|\[|\))""")

    private val SUB_MULTI = Regex("""(?<![A-Z0-9])MULTI[\s-]?SUBS?(?![A-Z0-9])""")
    private val SUB_ENGLISH = Regex("""(?<![A-Z0-9])(E-?SUBS?|ENG(LISH)?[\s-]*SUBS?)(?![A-Z0-9])""")
    private val SUB_ANY = Regex("""(?<![A-Z0-9])(SUBS|SUBBED|SUBTITLED)(?![A-Z0-9])""")

    private fun isValidReleaseYear(year: Int): Boolean {
        val maxYear = Calendar.getInstance().get(Calendar.YEAR) + 2
        return year in 1888..maxYear
    }

    fun parse(rawTitle: String, categoryName: String = "", tmdbId: Int = 0): ParsedTitleInfo {
        var working = rawTitle.trim()
        var detectedLanguage: String? = null
        val qualities = mutableSetOf<String>()
        var subtitleHint = ""

        // 1. Check category name for unambiguous language names first, then explicit short codes
        val upperCat = categoryName.uppercase(Locale.ROOT)
        for ((rx, langName) in FULL_LANGUAGE_CATEGORY_RULES) {
            if (rx.containsMatchIn(upperCat)) {
                detectedLanguage = langName
                break
            }
        }
        if (detectedLanguage == null) {
            for ((rx, langName) in SHORT_CODE_CATEGORY_RULES) {
                if (rx.containsMatchIn(upperCat)) {
                    detectedLanguage = langName
                    break
                }
            }
        }

        val inferredGenres = mutableListOf<String>()
        val lowerCat = categoryName.lowercase(Locale.ROOT)
        for ((kw, genre) in GENRE_KEYWORDS_IN_FOLDER) {
            if (lowerCat.contains(kw) && !inferredGenres.contains(genre)) {
                inferredGenres.add(genre)
            }
        }

        // Convert valid bracketed years like "Title [2000]" to " (2000) "
        working = BRACKET_YEAR_REGEX.replace(working) { mr ->
            val y = mr.groupValues[1].toIntOrNull() ?: 0
            if (isValidReleaseYear(y)) " ($y) " else mr.value
        }

        // 2. Inspect bracketed or piped tags e.g. |EN| [4K-HEVC] [MULTI-SUB]
        BRACKET_TAG_REGEX.findAll(working).forEach { match ->
            val token = (match.groups[1]?.value ?: match.groups[2]?.value ?: "").trim().uppercase(Locale.ROOT)
            LANGUAGE_PREFIX_MAP[token]?.let { detectedLanguage = it }
            extractQualityAndSubFromToken(token, qualities)?.let { subtitleHint = it }
        }
        working = BRACKET_TAG_REGEX.replace(working, " ")

        // 3. Inspect leading prefix like "EN - Dune: Part Two" or "HI: Title" (without eating colons inside titles)
        for (i in 0 until 3) {
            val prefixMatch = SINGLE_LEADING_PREFIX_REGEX.find(working) ?: break
            val token = (prefixMatch.groups[1]?.value ?: "").trim().uppercase(Locale.ROOT)
            val separator = prefixMatch.groups[2]?.value ?: ""
            val colonOnWord = separator == ":" && token in COLON_AMBIGUOUS_PREFIXES
            val lang = LANGUAGE_PREFIX_MAP[token]?.takeIf { !colonOnWord } ?: break
            detectedLanguage = lang
            working = working.substring(prefixMatch.range.last + 1)
        }

        // 4. Extract Release Year (1888..currentYear+2), preferring parenthesized year so title-embedded years remain
        var extractedYear = 0
        val parenMatches = PAREN_YEAR_REGEX.findAll(working)
            .filter { (it.groupValues[1].toIntOrNull() ?: 0).let(::isValidReleaseYear) }
            .toList()
        if (parenMatches.isNotEmpty()) {
            val lastParen = parenMatches.last()
            extractedYear = lastParen.groupValues[1].toIntOrNull() ?: 0
            val idx = lastParen.range.first
            if (idx > 0) {
                working = working.substring(0, idx)
            }
        } else {
            val bareMatches = BARE_YEAR_REGEX.findAll(working)
                .filter { (it.groupValues[1].toIntOrNull() ?: 0).let(::isValidReleaseYear) }
                .toList()
            val protectedByTitleYear = KNOWN_YEAR_TITLE_REGEX.containsMatchIn(working)
            if (bareMatches.isNotEmpty() && !(protectedByTitleYear && bareMatches.size == 1)) {
                val lastBare = bareMatches.last()
                val idx = lastBare.range.first
                if (idx > 2) {
                    extractedYear = lastBare.groupValues[1].toIntOrNull() ?: 0
                    working = working.substring(0, idx)
                }
            }
            if (extractedYear == 0) {
                val catYear = BARE_YEAR_REGEX.find(categoryName)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                if (isValidReleaseYear(catYear)) extractedYear = catYear
            }
        }

        // 5. Extract quality, print attributes & subtitle tokens from rawTitle
        val upperRaw = rawTitle.uppercase(Locale.ROOT)
        extractQualityAndSubFromToken(upperRaw, qualities)?.let {
            if (subtitleHint.isBlank()) subtitleHint = it
        }
        val resolutionTag = when {
            Q_4K.containsMatchIn(upperRaw) -> "4K"
            Q_1080.containsMatchIn(upperRaw) -> "1080p"
            Q_720.containsMatchIn(upperRaw) -> "720p"
            Q_480.containsMatchIn(upperRaw) -> "480p"
            else -> ""
        }
        val sourceTag = when {
            SRC_CAM.containsMatchIn(upperRaw) -> "CAM"
            SRC_TS.containsMatchIn(upperRaw) || SRC_TS_BARE.containsMatchIn(upperRaw) -> "TS"
            SRC_BLURAY.containsMatchIn(upperRaw) -> "BluRay"
            SRC_WEBDL.containsMatchIn(upperRaw) -> "WEB-DL"
            SRC_WEBRIP.containsMatchIn(upperRaw) -> "WEBRip"
            SRC_BRRIP.containsMatchIn(upperRaw) -> "BRRip"
            else -> ""
        }
        val codecTag = when {
            Q_AV1.containsMatchIn(upperRaw) -> "AV1"
            Q_HEVC.containsMatchIn(upperRaw) -> "HEVC"
            Q_H264.containsMatchIn(upperRaw) -> "H.264"
            else -> ""
        }
        val hdrTag = when {
            Q_DV.containsMatchIn(upperRaw) -> "Dolby Vision"
            Q_HDR10PLUS.containsMatchIn(upperRaw) -> "HDR10+"
            Q_HDR.containsMatchIn(upperRaw) -> "HDR"
            else -> ""
        }
        val audioTag = when {
            Q_ATMOS.containsMatchIn(upperRaw) -> "Atmos"
            Q_51.containsMatchIn(upperRaw) -> "5.1"
            Q_MULTI_AUDIO.containsMatchIn(upperRaw) -> "Multi-Audio"
            else -> ""
        }

        // 6. Strip quality noise, empty brackets, underscores, extra whitespace
        working = QUALITY_NOISE_REGEX.replace(working, " ")
        working = EMPTY_BRACKETS_REGEX.replace(working, " ")
            .replace('_', ' ')
        working = TRAILING_SEP_REGEX.replace(working, "")
        working = MULTI_SPACE_REGEX.replace(working, " ").trim()

        if (working.isBlank()) {
            working = rawTitle.trim()
        }

        val finalLanguage = detectedLanguage ?: "Unknown"
        val finalQualities = if (qualities.isEmpty()) listOf("HD") else qualities.toList()

        // 7. Build canonical deduplication key with Unicode-aware normalization
        val normalized = Normalizer.normalize(working, Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
        val normKey = NON_ALNUM_UNICODE_REGEX.replace(normalized, "")
        val dedupKey = when {
            tmdbId > 0 -> "tmdb:$tmdbId"
            extractedYear > 0 && normKey.length >= 2 -> "title:$normKey:$extractedYear"
            normKey.length >= 2 -> "title:$normKey"
            else -> "raw:${rawTitle.hashCode()}"
        }

        return ParsedTitleInfo(
            cleanTitle = working,
            year = extractedYear,
            language = finalLanguage,
            qualityBadges = finalQualities,
            subtitleHint = subtitleHint,
            inferredGenres = inferredGenres,
            dedupKey = dedupKey,
            resolutionTag = resolutionTag,
            sourceTag = sourceTag,
            codecTag = codecTag,
            hdrTag = hdrTag,
            audioTag = audioTag
        )
    }

    private fun extractQualityAndSubFromToken(upperText: String, qualities: MutableSet<String>): String? {
        if (Q_4K.containsMatchIn(upperText)) qualities.add("4K")
        if (Q_1080.containsMatchIn(upperText)) qualities.add("1080p")
        else if (Q_720.containsMatchIn(upperText)) qualities.add("720p")
        if (Q_HEVC.containsMatchIn(upperText)) qualities.add("HEVC")
        if (Q_HDR.containsMatchIn(upperText) || Q_DV.containsMatchIn(upperText)) qualities.add("HDR")
        if (Q_MULTI_AUDIO.containsMatchIn(upperText)) qualities.add("Multi-Audio")
        return when {
            SUB_MULTI.containsMatchIn(upperText) -> "Multi-Sub"
            SUB_ENGLISH.containsMatchIn(upperText) -> "English Sub"
            SUB_ANY.containsMatchIn(upperText) -> "Subtitled"
            else -> null
        }
    }

    /**
     * Type-isolated stable dedup key (#29): Movies and Series never collide even on shared
     * TMDB numeric ids, and provider ids alone never anchor identity.
     */
    fun buildStableDedupKey(
        mediaType: MediaType,
        cleanTitle: String,
        year: Int,
        validatedTmdbId: Int = 0
    ): String {
        val prefix = if (mediaType == MediaType.SERIES) "tv" else "movie"
        if (validatedTmdbId > 0) return "$prefix:tmdb:$validatedTmdbId"
        val normalized = Normalizer.normalize(cleanTitle, Normalizer.Form.NFKD)
            .lowercase(Locale.ROOT)
        val normKey = NON_ALNUM_UNICODE_REGEX.replace(normalized, "")
        return when {
            year >= 1888 && normKey.length >= 2 -> "$prefix:$normKey:$year"
            normKey.length >= 2 -> "$prefix:$normKey"
            else -> "$prefix:raw:${cleanTitle.hashCode()}"
        }
    }
}
