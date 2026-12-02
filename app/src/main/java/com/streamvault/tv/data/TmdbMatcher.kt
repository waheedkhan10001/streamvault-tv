package com.streamvault.tv.data

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToLong

/**
 * Scored TMDB candidate matcher and Bayesian/vote-weighted rating helpers (#34, #39).
 */
object TmdbMatcher {
    const val CONF_UNMATCHED = 0
    const val CONF_LOW = 1
    const val CONF_HIGH = 2

    private val DIACRITICS_REGEX = Regex("\\p{M}+")
    private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]+")
    private val SPACE_REGEX = Regex("\\s+")

    data class MatchCandidate(
        val tmdbId: Int,
        val title: String,
        val originalTitle: String = "",
        val releaseDate: String = "",
        val popularity: Double = 0.0,
        val voteCount: Int = 0,
        val isAdult: Boolean = false
    )

    data class ScoredMatch(
        val tmdbId: Int,
        val score: Double,
        val confidence: Int
    )

    private fun normTokens(s: String): Pair<String, Set<String>> {
        val folded = DIACRITICS_REGEX.replace(Normalizer.normalize(s, Normalizer.Form.NFKD), "")
            .lowercase(Locale.ROOT)
        val spaced = SPACE_REGEX.replace(NON_ALNUM_REGEX.replace(folded, " "), " ").trim()
        val tokens = spaced.split(" ").filter { it.length >= 2 }.toSet()
        return spaced.replace(" ", "") to tokens
    }

    fun scoreCandidate(queryCleanTitle: String, queryYear: Int, candidate: MatchCandidate): ScoredMatch {
        val (qCompact, qTokens) = normTokens(queryCleanTitle)
        if (qCompact.isBlank()) return ScoredMatch(candidate.tmdbId, 0.0, CONF_UNMATCHED)

        fun titleSim(candTitle: String): Double {
            if (candTitle.isBlank()) return 0.0
            val (cCompact, cTokens) = normTokens(candTitle)
            if (cCompact.isBlank()) return 0.0
            return when {
                cCompact == qCompact -> 100.0
                cCompact.startsWith(qCompact) || qCompact.startsWith(cCompact) -> 72.0
                qTokens.isNotEmpty() && cTokens.isNotEmpty() -> {
                    val inter = qTokens.intersect(cTokens).size.toDouble()
                    val union = qTokens.union(cTokens).size.toDouble()
                    if (union > 0.0) (inter / union) * 65.0 else 0.0
                }
                else -> 0.0
            }
        }

        val bestTitleScore = maxOf(titleSim(candidate.title), titleSim(candidate.originalTitle))
        if (bestTitleScore < 20.0) {
            return ScoredMatch(candidate.tmdbId, bestTitleScore, CONF_UNMATCHED)
        }

        val candYear = candidate.releaseDate.take(4).toIntOrNull() ?: 0
        val yearScore = when {
            queryYear <= 1888 || candYear <= 1888 -> 0.0
            queryYear == candYear -> 40.0
            abs(queryYear - candYear) == 1 -> 28.0
            abs(queryYear - candYear) == 2 -> 10.0
            abs(queryYear - candYear) <= 5 -> -20.0
            else -> -60.0
        }

        val popScore = minOf(candidate.popularity * 0.25, 18.0) +
            minOf(ln((candidate.voteCount.coerceAtLeast(0) + 1).toDouble()) * 2.0, 12.0)

        val total = bestTitleScore + yearScore + popScore
        val confidence = when {
            total >= 115.0 -> CONF_HIGH
            total >= 75.0 -> CONF_LOW
            else -> CONF_UNMATCHED
        }
        return ScoredMatch(candidate.tmdbId, total, confidence)
    }

    fun pickBestCandidate(
        queryCleanTitle: String,
        queryYear: Int,
        candidates: List<MatchCandidate>
    ): ScoredMatch? {
        return candidates
            .map { scoreCandidate(queryCleanTitle, queryYear, it) }
            .filter { it.confidence >= CONF_LOW }
            .maxByOrNull { it.score }
    }

    fun bayesianSortScore(
        average: Double,
        votes: Int,
        catalogMean: Double = 6.4,
        minVotesThreshold: Int = 500
    ): Double {
        if (average <= 0.0 || votes <= 0) return 0.0
        val v = votes.toDouble()
        val m = minVotesThreshold.toDouble().coerceAtLeast(100.0)
        val c = if (catalogMean in 1.0..9.5) catalogMean else 6.4
        val wr = (v / (v + m)) * average + (m / (v + m)) * c
        return (wr * 1000.0).roundToLong() / 1000.0
    }

    fun choosePreferredRating(
        tmdbAverage: Double,
        tmdbVotes: Int,
        imdbAverage: Double,
        imdbVotes: Int
    ): Triple<Double, Int, String> {
        val hasImdb = imdbAverage > 0.0
        val hasTmdb = tmdbAverage > 0.0
        return when {
            hasImdb && hasTmdb -> {
                if (imdbVotes >= tmdbVotes) Triple(imdbAverage, imdbVotes, "I")
                else Triple(tmdbAverage, tmdbVotes, "T")
            }
            hasImdb -> Triple(imdbAverage, imdbVotes, "I")
            hasTmdb -> Triple(tmdbAverage, tmdbVotes, "T")
            else -> Triple(0.0, 0, "")
        }
    }
}
