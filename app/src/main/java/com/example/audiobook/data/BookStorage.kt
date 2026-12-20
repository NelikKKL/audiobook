package com.example.audiobook.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Книги лежат во внутренней памяти приложения как JSON, прогресс — в SharedPreferences. */
class BookStorage(context: Context) {
    private val dir = File(context.filesDir, "books").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("progress", Context.MODE_PRIVATE)

    fun save(book: Book) {
        val chapters = JSONArray()
        book.chapters.forEach { c ->
            chapters.put(JSONObject().put("t", c.title).put("p", JSONArray(c.paragraphs)))
        }
        val body = JSONObject().put("lang", book.lang).put("chapters", chapters)
        File(dir, "${book.id}.json").writeText(body.toString())
        // meta пишем последней: книга появляется в списке только когда всё сохранено
        val meta = JSONObject().put("title", book.title).put("author", book.author)
        File(dir, "${book.id}.meta").writeText(meta.toString())
    }

    fun list(): List<BookMeta> =
        dir.listFiles { f -> f.extension == "meta" }.orEmpty().mapNotNull { f ->
            runCatching {
                val o = JSONObject(f.readText())
                BookMeta(f.nameWithoutExtension, o.optString("title"), o.optString("author"))
            }.getOrNull()
        }.sortedBy { it.title.lowercase() }

    fun load(id: String): Book? = runCatching {
        val meta = JSONObject(File(dir, "$id.meta").readText())
        val body = JSONObject(File(dir, "$id.json").readText())
        val arr = body.getJSONArray("chapters")
        val chapters = (0 until arr.length()).map { i ->
            val c = arr.getJSONObject(i)
            val p = c.getJSONArray("p")
            Chapter(c.getString("t"), (0 until p.length()).map { p.getString(it) })
        }
        Book(id, meta.optString("title"), meta.optString("author"), body.optString("lang"), chapters)
    }.getOrNull()

    fun delete(id: String) {
        File(dir, "$id.json").delete()
        File(dir, "$id.meta").delete()
        prefs.edit().remove("c_$id").remove("p_$id").apply()
    }

    fun saveProgress(id: String, chapter: Int, paragraph: Int) {
        prefs.edit().putInt("c_$id", chapter).putInt("p_$id", paragraph).apply()
    }

    fun loadProgress(id: String): Pair<Int, Int> =
        prefs.getInt("c_$id", 0) to prefs.getInt("p_$id", 0)
}
