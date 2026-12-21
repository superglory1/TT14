package com.tsc.flashcard.util

import android.content.Context

data class TextToken(
    val text: String,
    val start: Int,
    val end: Int,
    val isClickable: Boolean
)

/**
 * Lightweight Forward Maximum Matching Chinese word tokenizer using bundled zh_dict.txt.
 * Makes tapping any word in Question/Answer select the exact Chinese word/idiom cleanly.
 */
class ChineseTokenizer(context: Context) {

    private val dict = HashSet<String>(5000)
    private var maxWordLen = 4

    init {
        try {
            context.assets.open("zh_dict.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { raw ->
                    val w = raw.trim()
                    if (w.length >= 2) {
                        dict.add(w)
                        if (w.length > maxWordLen) maxWordLen = w.length.coerceAtMost(8)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun tokenize(text: String): List<TextToken> {
        val tokens = mutableListOf<TextToken>()
        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            if (isCjk(ch)) {
                var matchedLen = 1
                val maxTry = minOf(maxWordLen, n - i)
                for (len in maxTry downTo 2) {
                    val sub = text.substring(i, i + len)
                    if (dict.contains(sub)) {
                        matchedLen = len
                        break
                    }
                }
                tokens.add(TextToken(text.substring(i, i + matchedLen), i, i + matchedLen, true))
                i += matchedLen
            } else {
                var j = i + 1
                while (j < n && !isCjk(text[j])) {
                    j++
                }
                tokens.add(TextToken(text.substring(i, j), i, j, false))
                i = j
            }
        }
        return tokens
    }

    private fun isCjk(ch: Char): Boolean {
        return ch in '\u4e00'..'\u9fff'
    }
}
