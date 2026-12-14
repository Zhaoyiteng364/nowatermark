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

    const val KIND_VIDEO = "视频"
    const val KIND_IMAGES = "图文"
    const val KIND_LIVE = "动态照片"

    data class Entry(
        val awemeId: String,
        val title: String,
        val author: String,
        val coverUrl: String?,
        val fileName: String,
        val time: Long,
        /** 这次下载的是视频、图集还是带动图的图集 */
        val kind: String = KIND_VIDEO,
        /** 原始分享文本（或直链），用来一键重新解析下载 */
        val link: String = "",
    )

    fun load(context: Context): List<Entry> {
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            val fileName = obj.optString("fileName")
            Entry(
                awemeId = obj.optString("awemeId"),
                title = obj.optString("title"),
                author = obj.optString("author"),
                coverUrl = obj.optString("coverUrl").ifBlank { null },
                fileName = fileName,
                time = obj.optLong("time"),
                // 老记录没存类型，按文件名里的「张图片」反推
                kind = obj.optString("kind").ifBlank {
                    if (fileName.contains("张图片")) KIND_IMAGES else KIND_VIDEO
                },
                link = obj.optString("link").ifBlank {
                    obj.optString("awemeId").takeIf { it.length > 12 }
                        ?.let { "https://www.douyin.com/video/$it" }
                        .orEmpty()
                },
            )
        }
    }

    fun add(context: Context, entry: Entry): List<Entry> {
        val updated = (listOf(entry) + load(context).filterNot { it.awemeId == entry.awemeId })
            .take(MAX)
        save(context, updated)
        return updated
    }

    /** 删掉一条记录。 */
    fun remove(context: Context, awemeId: String): List<Entry> {
        val updated = load(context).filterNot { it.awemeId == awemeId }
        save(context, updated)
        return updated
    }

    /** 清空全部记录。 */
    fun clear(context: Context): List<Entry> {
        save(context, emptyList())
        return emptyList()
    }

    private fun save(context: Context, items: List<Entry>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("awemeId", item.awemeId)
                    put("title", item.title)
                    put("author", item.author)
                    put("coverUrl", item.coverUrl ?: "")
                    put("fileName", item.fileName)
                    put("time", item.time)
                    put("kind", item.kind)
                    put("link", item.link)
                }
            )
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, array.toString())
            .apply()
    }
}
