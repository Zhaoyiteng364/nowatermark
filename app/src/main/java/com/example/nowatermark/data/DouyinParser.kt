package com.example.nowatermark.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** 图集里的一张原图；动图（实况图）会额外带一条短视频地址。 */
data class ImageItem(
    val url: String,
    val width: Int,
    val height: Int,
    val videoUrl: String? = null,
) {
    val isLivePhoto: Boolean get() = !videoUrl.isNullOrBlank()
}

data class VideoInfo(
    val awemeId: String,
    val title: String,
    val author: String,
    val durationMs: Long,
    val coverUrl: String?,
    val playUrl: String,
    /** 图文 / 图集的原图列表；普通视频为空。 */
    val images: List<ImageItem> = emptyList(),
)

class ParseException(message: String) : Exception(message)

/**
 * 抖音无水印解析。
 *
 * 链路：分享短链 -> 跟随 301 拿 aweme_id -> 请求 iesdouyin 分享页 -> 解析 window._ROUTER_DATA
 * -> 从 item_list[0].video.play_addr 里取播放地址，把 playwm 换成 play 即为无水印版。
 *
 * 全程不需要 Cookie 和 a_bogus 签名，代价是依赖页面结构，改版时要跟着修。
 */
class DouyinParser(private val client: okhttp3.OkHttpClient = Http.client) {

    suspend fun parse(shareText: String): VideoInfo = withContext(Dispatchers.IO) {
        val link = extractLink(shareText)
            ?: throw ParseException("没找到链接。抖音里点「分享 → 复制链接」，把整段文字粘进来就行。")
        val awemeId = resolveAwemeId(link)
        var lastError: Exception? = null
        for (ua in UA_CANDIDATES) {
            runCatching {
                val page = fetchSharePage(awemeId, ua)
                Log.d("DouyinParser", "ua[${ua.take(24)}] len=${page.html.length} hasVideoInfoRes=${page.html.contains("videoInfoRes")}")
                if (!page.html.contains("videoInfoRes")) {
                    throw ParseException("这个 UA 拿不到数据")
                }
                return@withContext parsePage(page, awemeId)
            }.onFailure { lastError = it as? Exception }
        }
        throw lastError ?: ParseException("解析失败")
    }

    /** 只做一件事：从一段分享文字里把 aweme_id 挖出来（短链会跟一次 301）。 */
    suspend fun resolveId(shareText: String): String? = withContext(Dispatchers.IO) {
        val link = extractLink(shareText) ?: return@withContext null
        runCatching { resolveAwemeId(link) }.getOrNull()
    }

    private data class Page(val html: String, val finalUrl: String)

    private val UA_CANDIDATES = listOf(
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1",
        Http.MOBILE_UA,
        "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
    )

    private fun extractLink(text: String): String? =
        Regex("""https?://[\w./?=&%#:@~+-]+""").find(text)?.value?.trimEnd('.', '，', '。', ',', ')', '）')

    /** 短链要跟一次重定向才知道 aweme_id；长链可以直接用正则取。 */
    private fun resolveAwemeId(link: String): String {
        Regex("""(?:video|note)/(\d{6,})""").find(link)?.groupValues?.get(1)?.let { return it }
        Regex("""modal_id=(\d{6,})""").find(link)?.groupValues?.get(1)?.let { return it }

        val request = Request.Builder()
            .url(link)
            .header("User-Agent", Http.MOBILE_UA)
            .build()
        client.newCall(request).execute().use { response ->
            val finalUrl = response.request.url.toString()
            Regex("""(?:video|note)/(\d{6,})""").find(finalUrl)?.groupValues?.get(1)?.let { return it }
            Regex("""modal_id=(\d{6,})""").find(finalUrl)?.groupValues?.get(1)?.let { return it }
        }
        throw ParseException("这条链接没解析出视频 ID，可能不是抖音的分享链接，或者链接已经过期。")
    }

    private fun fetchSharePage(awemeId: String, ua: String): Page {
        val url = "https://www.iesdouyin.com/share/video/$awemeId/"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw ParseException("抖音返回 HTTP ${response.code}，通常是触发了风控，稍等几分钟再试。")
            }
            val html = response.body?.string() ?: throw ParseException("抖音返回了空页面。")
            val finalUrl = response.request.url.toString()
            Log.d("DouyinParser", "share page -> $finalUrl, ${html.length} chars")
            return Page(html, finalUrl)
        }
    }

    private fun parsePage(page: Page, awemeId: String): VideoInfo {
        val html = page.html
        val marker = "window._ROUTER_DATA"
        val start = html.indexOf(marker)
        if (start < 0) {
            if (html.contains("RENDER_DATA")) {
                throw ParseException(
                    "抖音把分享页换成了 PC 版（只剩 RENDER_DATA），旧的免签名解析已经走不通了。" +
                        "这条链路要用下去，得改成自己的签名请求或者接第三方解析接口。"
                )
            }
            throw ParseException("页面里没找到视频数据（${page.finalUrl}），抖音可能改版了。")
        }
        val braceStart = html.indexOf('{', start)
        val end = html.indexOf("</script>", braceStart)
        if (braceStart < 0 || end < 0) throw ParseException("页面数据结构不完整。")

        val jsonText = html.substring(braceStart, end).trim().removeSuffix(";")
        val root = runCatching { JSONObject(jsonText) }
            .getOrElse { throw ParseException("视频数据解析失败，抖音可能改版了。") }

        val loaderData = root.optJSONObject("loaderData")
            ?: throw ParseException("页面里没有 loaderData，抖音可能改版了。")

        val infoRes = findVideoInfoRes(loaderData)
            ?: throw ParseException(
                "抖音的分享页现在只剩一个「打开 App」的落地页，里面不再有视频数据了（实测 2026-12）。" +
                    "免签名的老解析方式已经失效，得换成第三方解析接口或者自己实现签名请求。"
            )

        val itemList = infoRes.optJSONArray("item_list")
        if (itemList == null || itemList.length() == 0) throw ParseException("作品不存在或已被作者删除。")
        val item = itemList.getJSONObject(0)

        val title = item.optString("desc", "").ifBlank { "（无标题）" }
        val author = item.optJSONObject("author")?.optString("nickname").orEmpty().ifBlank { "未知作者" }
        val video = item.optJSONObject("video")
        val cover = video?.optJSONObject("cover")?.let { firstUrl(it) }
            ?: video?.optJSONObject("origin_cover")?.let { firstUrl(it) }

        // 图文作品：分享页里也带 video 对象，但它的 play_addr 是一条空壳地址（返回 200、0 字节），
        // 真正要下的是 images[] 里的原图。先认 images，别把它当视频去下。
        val images = parseImageItems(item.optJSONArray("images"))
        if (images.isNotEmpty()) {
            return VideoInfo(
                awemeId = item.optString("aweme_id", awemeId),
                title = title,
                author = author,
                durationMs = 0L,
                coverUrl = cover ?: images.firstOrNull()?.url,
                playUrl = "",
                images = images,
            )
        }

        if (video == null) throw ParseException("取不到视频信息。")
        val playUrl = pickPlayUrl(video)
            ?: throw ParseException("取不到无水印地址。")

        return VideoInfo(
            awemeId = item.optString("aweme_id", awemeId),
            title = title,
            author = author,
            durationMs = video.optLong("duration", 0L),
            coverUrl = cover,
            playUrl = playUrl,
        )
    }

    private fun findVideoInfoRes(loaderData: JSONObject): JSONObject? {
        val keys = loaderData.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val page = loaderData.optJSONObject(key) ?: continue
            page.optJSONObject("videoInfoRes")?.let { return it }
        }
        return null
    }

    private fun pickPlayUrl(video: JSONObject): String? {
        val playAddr = video.optJSONObject("play_addr") ?: video.optJSONObject("download_addr")
        val direct = playAddr?.let { firstUrl(it) }
        if (!direct.isNullOrBlank()) return direct.replace("playwm", "play")

        // 兜底：用 uri 自己拼播放地址
        val uri = playAddr?.optString("uri").orEmpty()
        if (uri.isNotBlank() && !uri.startsWith("http")) {
            return "https://www.douyin.com/aweme/v1/play/?video_id=$uri&ratio=1080p&line=0"
        }
        return null
    }

    private fun firstUrl(obj: JSONObject): String? {
        val list: JSONArray = obj.optJSONArray("url_list") ?: return null
        for (i in 0 until list.length()) {
            val url = list.optString(i)
            if (url.isNotBlank()) return url
        }
        return null
    }
}

/**
 * 图文 / 图集作品的 images[]（分享页和 aweme/detail 接口里结构一样）：
 * 每项各带一组地址，url_list 是原图（无平台水印），download_url_list 是带「抖音号」角标的下载版，
 * 所以优先 url_list；同一张图里给了 webp 和 jpeg 两份，优先 jpeg（兼容性最好）。
 * 动图（实况图）的小视频可能挂在图片项的 video.play_addr / video.bit_rate[] 里。
 */
internal fun parseImageItems(arr: JSONArray?): List<ImageItem> {
    if (arr == null) return emptyList()
    val out = mutableListOf<ImageItem>()
    val seen = mutableSetOf<String>()
    for (i in 0 until arr.length()) {
        val img = arr.optJSONObject(i) ?: continue
        val clean = mutableListOf<String>()
        val watermarked = mutableListOf<String>()
        img.optJSONArray("url_list")?.let { list ->
            for (j in 0 until list.length()) clean += list.optString(j)
        }
        img.optJSONArray("download_url_list")?.let { list ->
            for (j in 0 until list.length()) watermarked += list.optString(j)
        }
        val url = clean.firstOrNull { it.startsWith("http") && isJpeg(it) }
            ?: clean.firstOrNull { it.startsWith("http") }
            ?: watermarked.firstOrNull { it.startsWith("http") && isJpeg(it) }
            ?: watermarked.firstOrNull { it.startsWith("http") }
            ?: continue
        if (!seen.add(url)) continue
        val w = img.optInt("width", img.optInt("image_width", 0))
        val h = img.optInt("height", img.optInt("image_height", 0))
        out += ImageItem(url, w, h, livePhotoUrl(img))
    }
    return out
}

private fun livePhotoUrl(img: JSONObject): String? {
    val video = img.optJSONObject("video") ?: return null
    fun fromAddr(addr: JSONObject?): String? = addr?.optJSONArray("url_list")?.let { list ->
        (0 until list.length()).map { list.optString(it) }.firstOrNull { it.startsWith("http") }
    }
    fromAddr(video.optJSONObject("play_addr"))?.let { return it }
    fromAddr(video)?.let { return it }
    val bitRates = video.optJSONArray("bit_rate")
    if (bitRates != null) {
        val best = (0 until bitRates.length())
            .mapNotNull { bitRates.optJSONObject(it)?.optJSONObject("play_addr") }
            .maxByOrNull { it.optLong("data_size") }
        fromAddr(best)?.let { return it }
    }
    return null
}

private fun isJpeg(url: String): Boolean {
    val path = url.substringBefore('?').lowercase()
    return path.endsWith(".jpeg") || path.endsWith(".jpg")
}
