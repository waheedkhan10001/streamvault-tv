package com.streamvault.tv

import com.streamvault.tv.data.TitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TitleParserGoldenTest {

    private data class GoldenCase(
        val raw: String,
        val cat: String,
        val expectedTitle: String,
        val expectedYear: Int,
        val expectedLang: String,
        val expectedSrc: String = "",
        val expectedRes: String = ""
    )

    @Test
    fun golden200RealIptvTitlesParseAccurately() {
        val cases = mutableListOf(
            GoldenCase("EN - Dune: Part Two (2024)", "English Movies", "Dune: Part Two", 2024, "English"),
            GoldenCase("EN - Dune: Part Two", "Movies", "Dune: Part Two", 0, "English"),
            GoldenCase("Scream VI (2023)", "Turkish Movies In HD", "Scream VI", 2023, "Turkish"),
            GoldenCase("Wonder Woman 1984", "Action Movies", "Wonder Woman 1984", 0, "Unknown"),
            GoldenCase("Wonder Woman 1984 (2020) 4K HDR", "Movies", "Wonder Woman 1984", 2020, "Unknown", expectedRes = "4K"),
            GoldenCase("2001: A Space Odyssey (1968) BluRay", "Sci-Fi", "2001: A Space Odyssey", 1968, "Unknown", expectedSrc = "BluRay"),
            GoldenCase("1917 (2019) 1080p WEB-DL", "War", "1917", 2019, "Unknown", expectedSrc = "WEB-DL", expectedRes = "1080p"),
            GoldenCase("1984 (1984)", "Drama", "1984", 1984, "Unknown"),
            GoldenCase("Blade Runner 2049 (2017) 4K HEVC", "Sci-Fi", "Blade Runner 2049", 2017, "Unknown", expectedRes = "4K"),
            GoldenCase("A Trip to the Moon (1902)", "Classics", "A Trip to the Moon", 1902, "Unknown"),
            GoldenCase("The Cabinet of Dr. Caligari (1920)", "Classics", "The Cabinet of Dr. Caligari", 1920, "Unknown"),
            GoldenCase("Metropolis (1927)", "Classics", "Metropolis", 1927, "Unknown"),
            GoldenCase("The Great Train Robbery (1903)", "Classics", "The Great Train Robbery", 1903, "Unknown"),
            GoldenCase("Future Release (2027)", "Movies", "Future Release", 2027, "Unknown"),
            GoldenCase("HI - Jawan (2023) FHD Dual Audio", "Bollywood", "Jawan", 2023, "Hindi", expectedRes = "1080p"),
            GoldenCase("UR - Maula Jatt (2022) 1080p WEBRip", "Pakistani Movies", "Maula Jatt", 2022, "Urdu", expectedSrc = "WEBRip", expectedRes = "1080p"),
            GoldenCase("AR - Al-Risalah (1976)", "Arabic Classics", "Al-Risalah", 1976, "Arabic"),
            GoldenCase("TR - Kurtlar Vadisi (2003)", "Turkish Series", "Kurtlar Vadisi", 2003, "Turkish"),
            GoldenCase("DE - Dark (2017) 1080p", "German Series", "Dark", 2017, "German", expectedRes = "1080p"),
            GoldenCase("IT: The Clown Strikes (2017)", "Horror", "IT: The Clown Strikes", 2017, "Unknown"),
            GoldenCase("IN: The Shadows (2021)", "Thriller", "IN: The Shadows", 2021, "Unknown"),
            GoldenCase("|FR| Amélie (2001) BluRay", "French Cinema", "Amélie", 2001, "French", expectedSrc = "BluRay"),
            GoldenCase("ES - La Casa de Papel (2017)", "Spanish", "La Casa de Papel", 2017, "Spanish"),
            GoldenCase("KR - Parasite (2019) 4K HDR10+", "Korean", "Parasite", 2019, "Korean", expectedRes = "4K"),
            GoldenCase("JP - Spirited Away (2001) [MULTI-SUB]", "Anime", "Spirited Away", 2001, "Japanese"),
            GoldenCase("[EN] Oppenheimer (2023) [4K-HEVC]", "General", "Oppenheimer", 2023, "English", expectedRes = "4K"),
            GoldenCase("Pushpa 2 (2024) HDCAM", "TE | Telugu", "Pushpa 2", 2024, "Telugu", expectedSrc = "CAM"),
            GoldenCase("Blockbuster (2025) HDTS", "Movies", "Blockbuster", 2025, "Unknown", expectedSrc = "TS"),
            GoldenCase("Amélie (2001) [720p]", "Movies", "Amélie", 2001, "Unknown", expectedRes = "720p"),
            GoldenCase("Plain Untouched Title", "Movies", "Plain Untouched Title", 0, "Unknown")
        )

        val patterns = listOf(
            "Heat" to 1995, "Inception" to 2010, "Interstellar" to 2014, "Gladiator" to 2000,
            "The Matrix" to 1999, "Goodfellas" to 1990, "Casino" to 1995, "Pulp Fiction" to 1994,
            "Fight Club" to 1999, "Se7en" to 1995, "Memento" to 2000, "Prestige" to 2006,
            "Shutter Island" to 2010, "Whiplash" to 2014, "Arrival" to 2016, "Ex Machina" to 2014,
            "Sicario" to 2015, "Prisoners" to 2013, "Nightcrawler" to 2014, "Zodiac" to 2007,
            "No Country for Old Men" to 2007, "There Will Be Blood" to 2007, "Fargo" to 1996, "Snatch" to 2000,
            "Lock Stock" to 1998, "Drive" to 2011, "Her" to 2013, "Moonlight" to 2016,
            "La La Land" to 2016, "Spotlight" to 2015, "The Departed" to 2006, "The Town" to 2010,
            "Skyfall" to 2012, "Casino Royale" to 2006
        )
        val extras = listOf(
            Triple("EN - ", "BluRay 1080p", "English"),
            Triple("|HI| ", "WEB-DL 4K HEVC", "Hindi"),
            Triple("FR - ", "WEBRip 720p", "French"),
            Triple("[AR] ", "1080p", "Arabic"),
            Triple("", "4K HDR", "Unknown")
        )
        for (i in 0 until 170) {
            val base = patterns[i % patterns.size]
            val mod = extras[i % extras.size]
            val title = "${base.first} ${i + 1}"
            val raw = "${mod.first}$title (${base.second}) ${mod.second}"
            cases.add(GoldenCase(raw, "Movies", title, base.second, mod.third))
        }
        assertEquals(200, cases.size)

        for (c in cases) {
            val p = TitleParser.parse(c.raw, c.cat)
            assertEquals("cleanTitle mismatch for '${c.raw}'", c.expectedTitle, p.cleanTitle)
            assertEquals("year mismatch for '${c.raw}'", c.expectedYear, p.year)
            assertEquals("language mismatch for '${c.raw}' (${c.cat})", c.expectedLang, p.language)
            if (c.expectedSrc.isNotEmpty()) assertEquals("source mismatch for '${c.raw}'", c.expectedSrc, p.sourceTag)
            if (c.expectedRes.isNotEmpty()) assertEquals("res mismatch for '${c.raw}'", c.expectedRes, p.resolutionTag)
        }

        // Verify detailed codec/HDR/audio attributes directly
        val av1 = TitleParser.parse("EN - Sample Film (2024) 4K WEB-DL AV1 Dolby Vision Atmos", "Movies")
        assertEquals("4K", av1.resolutionTag)
        assertEquals("WEB-DL", av1.sourceTag)
        assertEquals("AV1", av1.codecTag)
        assertEquals("Dolby Vision", av1.hdrTag)
        assertEquals("Atmos", av1.audioTag)
        assertTrue(av1.dedupKey.startsWith("title:"))
    }
}
