package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SurrogateUtilsTest {
    @Test
    fun sanitizingOnlyReplacesLoneCodeUnits() {
        val valid = "text 🐢 👜 \uD800\uDC00"
        assertSame(valid, valid.replaceLoneSurrogates())
        assertEquals("a\uFFFDb\uFFFD🐢\uFFFD", "a\uD83Db\uD83D🐢\uDC00".replaceLoneSurrogates())
        assertEquals("\uFFFD\uD800\uDC00\uFFFD", "\uDC00\uD800\uDC00\uD800".replaceLoneSurrogates())
    }

    @Test
    fun truncationAndChunksKeepValidPairsTogether() {
        assertEquals("a", "a👜b".takeWithoutSplittingSurrogates(2))
        assertEquals("a👜", "a👜b".takeWithoutSplittingSurrogates(3))
        assertEquals(listOf("123", "👜45", "6\uFFFD"), "123👜456\uD83D".sqliteTextChunks(4))
        assertEquals(emptyList<String>(), "".sqliteTextChunks(4))
    }

    @Test
    fun validJsonIsDecodedWithoutChangingMatchingEmoji() {
        val values = listOf("turtle 🐢", "bag 👜", "🐢, and 👜 \"quoted\"")
        assertEquals(values, decodeSqliteJson<List<String>>(JsonInstant.encodeToString(values)))
    }

    @Test
    fun malformedJsonRestoresSwallowedDelimitersAndKeepsOtherEmoji() {
        val damaged = """["🐢, living","legitimate 👜","wrapped \"👜" detail","end🐢]"""
        assertEquals(
            listOf("🐢, living", "legitimate 👜", "wrapped \"\uFFFD\" detail", "end\uFFFD"),
            decodeSqliteJson<List<String>>(damaged),
        )
        assertNull(decodeSqliteJsonOrNull<List<String>>("unreadable fixture JSON"))
    }

    @Test
    fun malformedJsonRepairsASwallowedBackslashInAnEscapePair() {
        val damaged = """["part 👜\path"]"""
        assertEquals(listOf("part \uFFFD\\path"), decodeSqliteJson<List<String>>(damaged))
    }
}
