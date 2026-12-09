package com.example.editor

import java.util.regex.Pattern

data class FindOptions(
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = false,
    val useRegex: Boolean = false
)

class FindReplaceEngine {

    private var _matches: List<IntRange> = emptyList()
    val matches: List<IntRange>
        get() = _matches

    var currentIndex: Int = -1
        private set

    fun findAll(
        text: CharSequence,
        query: String,
        options: FindOptions = FindOptions()
    ): List<IntRange> {
        if (query.isEmpty() || text.isEmpty()) {
            _matches = emptyList()
            currentIndex = -1
            return _matches
        }

        val results = ArrayList<IntRange>()
        val source = text.toString()

        if (options.useRegex || options.wholeWord) {
            val rawPattern = if (options.useRegex) query else Pattern.quote(query)
            val finalPattern = if (options.wholeWord) "\\b$rawPattern\\b" else rawPattern
            val flags = if (options.caseSensitive) 0 else Pattern.CASE_INSENSITIVE
            val compiled = runCatching { Pattern.compile(finalPattern, flags) }.getOrNull()
            if (compiled == null) {
                _matches = emptyList()
                currentIndex = -1
                return _matches
            }
            val matcher = compiled.matcher(source)
            while (matcher.find()) {
                val start = matcher.start()
                val end = matcher.end()
                if (end > start) {
                    results.add(start until end)
                }
                if (results.size >= 5000) break
            }
        } else {
            var index = source.indexOf(query, startIndex = 0, ignoreCase = !options.caseSensitive)
            val step = query.length.coerceAtLeast(1)
            while (index >= 0) {
                results.add(index until (index + query.length))
                if (results.size >= 5000) break
                index = source.indexOf(query, startIndex = index + step, ignoreCase = !options.caseSensitive)
            }
        }

        _matches = results
        currentIndex = if (results.isNotEmpty()) 0 else -1
        return _matches
    }

    // Convenience overload preserved for simple callers
    fun findAll(text: CharSequence, query: String, caseSensitive: Boolean): List<IntRange> {
        return findAll(text, query, FindOptions(caseSensitive = caseSensitive))
    }

    fun jumpToNearestFromCursor(cursorOffset: Int): IntRange? {
        if (_matches.isEmpty()) {
            currentIndex = -1
            return null
        }
        val foundIdx = _matches.indexOfFirst { it.first >= cursorOffset }
        currentIndex = if (foundIdx >= 0) foundIdx else 0
        return _matches[currentIndex]
    }

    fun nextMatch(): IntRange? {
        if (_matches.isEmpty()) return null
        currentIndex = (currentIndex + 1) % _matches.size
        return _matches[currentIndex]
    }

    fun prevMatch(): IntRange? {
        if (_matches.isEmpty()) return null
        currentIndex = if (currentIndex <= 0) _matches.lastIndex else currentIndex - 1
        return _matches[currentIndex]
    }

    fun currentMatch(): IntRange? =
        if (currentIndex in _matches.indices) _matches[currentIndex] else null
}
