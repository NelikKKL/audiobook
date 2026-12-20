package com.example.audiobook.data

data class Chapter(val title: String, val paragraphs: List<String>)

data class Book(
    val id: String,
    val title: String,
    val author: String,
    val lang: String,
    val chapters: List<Chapter>,
)

data class BookMeta(val id: String, val title: String, val author: String)

data class ParsedBook(
    val title: String,
    val author: String,
    val lang: String,
    val chapters: List<Chapter>,
)

object TextUtil {
    private val spaces = Regex("\\s+")
    private val sentenceEnd = Regex("(?<=[.!?…»”\"])\\s+")

    fun clean(s: String): String = s.replace('\u00A0', ' ').replace(spaces, " ").trim()

    /** Режем длинные абзацы по предложениям: TTS лучше работает с короткими кусками. */
    fun split(text: String, max: Int = 800): List<String> {
        if (text.length <= max) return listOf(text)
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (sentence in text.split(sentenceEnd)) {
            if (sentence.length > max) {
                if (sb.isNotEmpty()) {
                    out.add(sb.toString())
                    sb.clear()
                }
                out.addAll(sentence.chunked(max))
                continue
            }
            if (sb.isNotEmpty() && sb.length + 1 + sentence.length > max) {
                out.add(sb.toString())
                sb.clear()
            }
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(sentence)
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }
}
