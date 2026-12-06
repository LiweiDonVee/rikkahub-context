package me.rerere.rikkahub.utils

import kotlinx.serialization.SerializationException

/**
 * SQLite's UTF-16 conversion can consume the next code unit after a lone surrogate.
 * Replace only unpaired code units before binding text to SQLite.
 */
internal fun String.replaceLoneSurrogates(): String {
    var builder: StringBuilder? = null
    var index = 0
    while (index < length) {
        val char = this[index]
        if (char.isHighSurrogate() && getOrNull(index + 1)?.isLowSurrogate() == true) {
            builder?.append(char)?.append(this[index + 1])
            index += 2
            continue
        }
        if (char.isSurrogate()) {
            if (builder == null) builder = StringBuilder(length).append(this, 0, index)
            builder.append('\uFFFD')
        } else {
            builder?.append(char)
        }
        index++
    }
    return builder?.toString() ?: this
}

internal fun String.takeWithoutSplittingSurrogates(maxLength: Int): String {
    require(maxLength >= 0)
    if (length <= maxLength) return this
    return substring(0, surrogateSafeBoundary(maxLength))
}

internal fun String.sqliteTextChunks(maxLength: Int): List<String> {
    require(maxLength >= 2)
    val text = replaceLoneSurrogates()
    return buildList {
        var start = 0
        while (start < text.length) {
            val end = text.surrogateSafeBoundary(start + minOf(maxLength, text.length - start))
            add(text.substring(start, end))
            start = end
        }
    }
}

private fun String.surrogateSafeBoundary(index: Int): Int =
    if (index in 1 until length && this[index - 1].isHighSurrogate() && this[index].isLowSurrogate()) {
        index - 1
    } else {
        index
    }

internal inline fun <reified T> encodeSqliteJson(value: T): String =
    JsonInstant.encodeToString(value).replaceLoneSurrogates()

internal inline fun <reified T : Any> decodeSqliteJson(value: String): T =
    decodeSqliteJsonOrNull<T>(value) ?: throw SerializationException("Could not decode stored JSON")

internal inline fun <reified T : Any> decodeSqliteJsonOrNull(value: String): T? =
    decodeWithSqliteDelimiterRepair(value) { JsonInstant.decodeFromString<T>(it) }

/**
 * A swallowed quote or backslash becomes the low bits of a supplementary code point.
 * Try the original JSON first, because real characters (including 🐢 and 👜) share those bits.
 * Replacing one plausible delimiter at a time preserves those characters elsewhere in the row.
 */
internal fun <T : Any> decodeWithSqliteDelimiterRepair(value: String, decode: (String) -> T): T? {
    fun tryDecode(candidate: String): T? = try {
        decode(candidate)
    } catch (_: IllegalArgumentException) {
        // JSON decoding exceptions can contain message text.
        null
    }

    tryDecode(value)?.let { return it }
    val (likely, ambiguous) = value.sqliteDelimiterCandidates().partition { (index, delimiter) ->
        val afterEscape = value.getOrNull(index + 3)
        delimiter == '"' || when (value[index + 2]) {
            '"' -> !value.isJsonStringBoundary(index + 3)
            else -> afterEscape == null || afterEscape !in "\"\\/bfnrtu"
        }
    }
    for ((index, delimiter) in likely) {
        tryDecode(value.replaceRange(index, index + 2, "\uFFFD$delimiter"))?.let { return it }
    }
    if (likely.size > 1) {
        val repaired = StringBuilder(value)
        for ((index, delimiter) in likely) {
            repaired.setCharAt(index, '\uFFFD')
            repaired.setCharAt(index + 1, delimiter)
        }
        tryDecode(repaired.toString())?.let { return it }
    }
    for ((index, delimiter) in ambiguous) {
        tryDecode(value.replaceRange(index, index + 2, "\uFFFD$delimiter"))?.let { return it }
    }
    return null
}

private fun String.sqliteDelimiterCandidates(): List<Pair<Int, Char>> = buildList {
    val text = this@sqliteDelimiterCandidates
    for (index in 0 until text.lastIndex) {
        if (!text[index].isHighSurrogate()) continue
        val low = text[index + 1]
        if (!low.isLowSurrogate()) continue
        val delimiter = (low.code and 0x3FF).toChar()
        // A swallowed backslash can expose a quote or leave an unmatched escape.
        val next = text.getOrNull(index + 2)
        if (delimiter == '\\' && (next == '"' || next == '\\')) add(index to delimiter)
        if (delimiter == '"' && text.isJsonStringBoundary(index + 2)) add(index to delimiter)
    }
}

private fun String.isJsonStringBoundary(fromIndex: Int): Boolean {
    val index = nextNonWhitespace(fromIndex)
    return when (getOrNull(index)) {
        null, ':', '}', ']' -> true
        ',' -> {
            val start = nextNonWhitespace(index + 1)
            when (getOrNull(start)) {
                '"', '{', '[', '-', in '0'..'9' -> true
                'n' -> startsWith("null", start)
                't' -> startsWith("true", start)
                'f' -> startsWith("false", start)
                else -> false
            }
        }
        else -> false
    }
}

private fun String.nextNonWhitespace(fromIndex: Int): Int {
    var index = fromIndex
    while (index < length && this[index].isWhitespace()) index++
    return index
}
