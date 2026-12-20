package com.example.audiobook.data

import android.content.Context
import android.net.Uri
import android.util.Xml
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipFile

/** Определяет формат по содержимому (не по расширению): EPUB, FB2, FB2.ZIP. */
object BookImporter {
    fun import(context: Context, uri: Uri): Book {
        val tmp = File.createTempFile("import", ".bin", context.cacheDir)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error("Не удалось открыть файл")
            input.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }

            val isZip = tmp.inputStream().use { s -> s.read() == 'P'.code && s.read() == 'K'.code }
            val parsed = if (isZip) {
                ZipFile(tmp).use { zip ->
                    if (zip.getEntry("META-INF/container.xml") != null) {
                        EpubParser.parse(zip)
                    } else {
                        val entry = zip.entries().asSequence()
                            .firstOrNull { it.name.endsWith(".fb2", ignoreCase = true) }
                            ?: error("В архиве нет FB2-файла")
                        zip.getInputStream(entry).buffered().use { Fb2Parser.parse(it) }
                    }
                }
            } else {
                tmp.inputStream().buffered().use { Fb2Parser.parse(it) }
            }

            val chapters = parsed.chapters.map { ch ->
                Chapter(
                    ch.title,
                    ch.paragraphs
                        .flatMap { TextUtil.split(it) }
                        .filter { p -> p.any { c -> c.isLetterOrDigit() } },
                )
            }.filter { it.paragraphs.isNotEmpty() }
            if (chapters.isEmpty()) error("Не удалось извлечь текст из книги")

            return Book(
                id = UUID.randomUUID().toString(),
                title = parsed.title.ifBlank { "Без названия" },
                author = parsed.author,
                lang = parsed.lang,
                chapters = chapters,
            )
        } finally {
            tmp.delete()
        }
    }
}

object Fb2Parser {
    private val textTags = setOf(
        "p", "v", "subtitle", "text-author",
        "book-title", "first-name", "middle-name", "last-name", "lang",
    )

    fun parse(input: InputStream): ParsedBook {
        val parser = Xml.newPullParser()
        parser.setInput(input, null) // кодировку (в т.ч. windows-1251) берём из <?xml ... ?>

        var bookTitle = ""
        var lang = ""
        val authors = mutableListOf<String>()
        val currentAuthor = mutableListOf<String>()
        val chapters = mutableListOf<Chapter>()
        var chapterTitle = "Начало"
        var paragraphs = mutableListOf<String>()
        val titleParts = mutableListOf<String>()
        val stack = mutableListOf<String>()
        val buf = StringBuilder()
        var inBody = false
        var inNotes = false
        var inTitleInfo = false
        var inAuthor = false
        var inChapterTitle = false
        var collecting = false
        var inNoteLink = false

        fun flushChapter() {
            if (paragraphs.isNotEmpty()) chapters.add(Chapter(chapterTitle, paragraphs))
            paragraphs = mutableListOf()
        }

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name
                    stack.add(name)
                    when (name) {
                        "title-info" -> inTitleInfo = true
                        "author" -> if (inTitleInfo) inAuthor = true
                        "body" -> {
                            inBody = true
                            inNotes = parser.getAttributeValue(null, "name") == "notes"
                        }
                        "title" -> {
                            val parent = if (stack.size >= 2) stack[stack.size - 2] else ""
                            if (inBody && !inNotes && (parent == "section" || parent == "body")) {
                                flushChapter()
                                inChapterTitle = true
                                titleParts.clear()
                            }
                        }
                        "a" -> if (parser.getAttributeValue(null, "type") == "note") inNoteLink = true
                    }
                    if (name in textTags) {
                        collecting = true
                        buf.setLength(0)
                    }
                }

                XmlPullParser.TEXT -> {
                    // текст сносок [1] в аудио не нужен
                    if (collecting && !inNoteLink) buf.append(parser.text)
                }

                XmlPullParser.END_TAG -> {
                    val name = parser.name
                    when (name) {
                        "p", "v", "subtitle", "text-author" -> if (collecting) {
                            collecting = false
                            val s = TextUtil.clean(buf.toString())
                            if (s.isNotEmpty() && inBody && !inNotes) {
                                if (inChapterTitle) titleParts.add(s) else paragraphs.add(s)
                            }
                        }
                        "book-title" -> {
                            if (inTitleInfo) bookTitle = TextUtil.clean(buf.toString())
                            collecting = false
                        }
                        "lang" -> {
                            if (inTitleInfo) lang = TextUtil.clean(buf.toString())
                            collecting = false
                        }
                        "first-name", "middle-name", "last-name" -> {
                            val s = TextUtil.clean(buf.toString())
                            if (inTitleInfo && inAuthor && s.isNotEmpty()) currentAuthor.add(s)
                            collecting = false
                        }
                        "author" -> if (inTitleInfo && inAuthor) {
                            inAuthor = false
                            if (currentAuthor.isNotEmpty()) authors.add(currentAuthor.joinToString(" "))
                            currentAuthor.clear()
                        }
                        "title-info" -> inTitleInfo = false
                        "a" -> inNoteLink = false
                        "title" -> if (inChapterTitle) {
                            inChapterTitle = false
                            chapterTitle = titleParts.joinToString(". ").ifBlank { "Без названия" }
                            paragraphs.add(chapterTitle) // название главы тоже озвучиваем
                        }
                        "body" -> {
                            if (!inNotes) flushChapter()
                            inBody = false
                            inNotes = false
                        }
                    }
                    stack.removeAt(stack.lastIndex)
                }
            }
            event = parser.next()
        }
        flushChapter()
        return ParsedBook(bookTitle, authors.joinToString(", "), lang, chapters)
    }
}

object EpubParser {
    private val nested = setOf("p", "li", "blockquote")

    fun parse(zip: ZipFile): ParsedBook {
        fun read(path: String): String? {
            val entry = zip.getEntry(path) ?: return null
            return zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
        }

        val container = read("META-INF/container.xml") ?: error("Нет META-INF/container.xml")
        val opfPath = Jsoup.parse(container, "", Parser.xmlParser())
            .selectFirst("rootfile")?.attr("full-path") ?: error("Не найден OPF-файл")
        val opf = Jsoup.parse(read(opfPath) ?: error("Не найден OPF-файл"), "", Parser.xmlParser())
        val base = opfPath.substringBeforeLast('/', "")

        val title = opf.getElementsByTag("dc:title").firstOrNull()?.text().orEmpty()
        val author = opf.getElementsByTag("dc:creator").joinToString(", ") { it.text() }
        val lang = opf.getElementsByTag("dc:language").firstOrNull()?.text().orEmpty()
        val manifest = opf.select("manifest > item").associateBy { it.attr("id") }

        val chapters = mutableListOf<Chapter>()
        for (ref in opf.select("spine > itemref")) {
            if (ref.attr("linear").equals("no", ignoreCase = true)) continue
            val item = manifest[ref.attr("idref")] ?: continue
            if (!item.attr("media-type").contains("html")) continue

            val href = Uri.decode(item.attr("href").substringBefore('#'))
            val path = normalize(if (base.isEmpty()) href else "$base/$href")
            val html = read(path) ?: continue

            val doc = Jsoup.parse(html)
            val body = doc.body()
            val heading = body.selectFirst("h1, h2, h3")?.text()?.let { TextUtil.clean(it) }.orEmpty()

            var texts = body.select("p, h1, h2, h3, h4, h5, h6, li, blockquote")
                .filter { el -> el.parents().none { it.tagName() in nested } }
                .map { TextUtil.clean(it.text()) }
            if (texts.isEmpty()) texts = body.wholeText().lines().map { TextUtil.clean(it) }
            texts = texts.filter { it.isNotEmpty() }
            if (texts.isEmpty()) continue

            val chapterTitle = heading.ifBlank { doc.title() }.ifBlank { "Раздел ${chapters.size + 1}" }
            chapters.add(Chapter(chapterTitle, texts))
        }
        return ParsedBook(title, author, lang, chapters)
    }

    private fun normalize(path: String): String {
        val out = mutableListOf<String>()
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (out.isNotEmpty()) out.removeAt(out.lastIndex)
                else -> out.add(seg)
            }
        }
        return out.joinToString("/")
    }
}
