package com.example.nowatermark.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 最近下载记录，只存元数据，最多 10 条。
 * 用 SharedPreferences + JSON 而不是 DataStore，纯粹是为了不引额外依赖。
 */
object HistoryStore {

    private const val PREF = "download_history"
    private const val KEY = "items"
    private const val MAX = 10

    data class Entry(
        val awemeId: String,
        val title: String,
        val author: String,
        val coverUrl: String?,
        val fileName: String,
        val time: Long,
    )

    fun load(context: Context): List<Entry> {
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            Entry(
                awemeId = obj.optString("awemeId"),
                title = obj.optString("title"),
                author = obj.optString("author"),
                coverUrl = obj.optString("coverUrl").ifBlank { null },
                fileName = obj.optString("fileName"),
                time = obj.optLong("time"),
            )
        }
    }

    fun add(context: Context, entry: Entry): List<Entry> {
        val updated = (listOf(entry) + load(context).filterNot { it.awemeId == entry.awemeId })
            .take(MAX)
        val array = JSONArray()
        updated.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("awemeId", item.awemeId)
                    put("title", item.title)
                    put("author", item.author)
                    put("coverUrl", item.coverUrl ?: "")
                    put("fileName", item.fileName)
                    put("time", item.time)
                }
            )
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, array.toString())
            .apply()
        return updated
    }
}
