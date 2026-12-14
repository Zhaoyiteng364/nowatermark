package com.example.nowatermark.ui

import android.annotation.SuppressLint
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.nowatermark.data.Http
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume

private const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/** 一档可选画质。 */
data class QualityOption(
    val label: String,
    val detail: String,
    val url: String,
)

/** 图集里的一张原图；动图（实况图）会额外带一条短视频地址。 */
data class ImageItem(
    val url: String,
    val width: Int,
    val height: Int,
    val videoUrl: String? = null,
) {
    val isLivePhoto: Boolean get() = !videoUrl.isNullOrBlank()
}

data class GrabResult(
    val title: String,
    val author: String,
    val qualities: List<QualityOption>,
    val images: List<ImageItem> = emptyList(),
)

/**
 * 打开抖音官方播放页（open.douyin.com/player/video），把页面要的几样东西都取回来：
 *  - 页面 <video> 挂着的那条无水印直链（默认画质，已实测可用）
 *  - 页面自己请求的 aweme/detail 接口返回的多档清晰度（1080p / 720p / 540p …）
 *
 * 那个 detail 接口带签名，App 自己造不出来，所以这里是在 WebView 的请求上做一次中转：
 * 拦下它的请求，用 OkHttp 带着同样的头和 Cookie 再发一遍，把响应体抄一份存下来，
 * 同时把原始字节回给页面，页面照常工作。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DouyinWebGrabber(
    awemeId: String,
    onResult: (GrabResult?) -> Unit,
) {
    var webView by remember(awemeId) { mutableStateOf<WebView?>(null) }
    var finished by remember(awemeId) { mutableStateOf(false) }
    var detailJson by remember(awemeId) { mutableStateOf<String?>(null) }

    AndroidView(
        modifier = Modifier
            .fillMaxWidth()
            .height(220.dp),
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.userAgentString = UA
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? {
                        val target = request.url.toString()
                        if (!target.contains("aweme/detail")) return null
                        val mirrored = mirrorRequest(request) ?: return null
                        if (detailJson.isNullOrBlank()) detailJson = mirrored.second
                        // 状态码和响应头都要原样带回去：跨域请求少了 CORS 头，页面就拿不到数据
                        return WebResourceResponse(
                            "application/json",
                            "utf-8",
                            mirrored.first,
                            "OK",
                            mirrored.third,
                            ByteArrayInputStream(mirrored.second.toByteArray()),
                        )
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        view.evaluateJavascript(
                            "(function(){var v=document.querySelector('video');" +
                                "if(v){v.muted=true;var p=v.play();if(p&&p.catch){p.catch(function(){});}}return 1;})()",
                            null,
                        )
                    }
                }
                loadUrl("https://open.douyin.com/player/video?vid=$awemeId")
            }.also { webView = it }
        },
    )

    LaunchedEffect(awemeId) {
        val script = """
            (function(){
              var v = document.querySelector('video');
              var g = function(s){ var e = document.querySelector(s); return e ? (e.innerText || '').trim() : ''; };
              return JSON.stringify({
                src: v ? (v.currentSrc || v.src || '') : '',
                nick: g('[class*=nick]'),
                desc: g('[class*=desc]')
              });
            })()
        """.trimIndent()

        val deadline = System.currentTimeMillis() + 25_000
        var pageSrc = ""
        var nick = ""
        var desc = ""
        var images: List<ImageItem> = emptyList()
        while (!finished && System.currentTimeMillis() < deadline) {
            val raw = webView?.let { runCatching { evalJs(it, script) }.getOrNull() }
            val payload = raw
                ?.takeIf { it.length > 4 && it != "null" }
                ?.let { runCatching { JSONObject(unquote(it)) }.getOrNull() }
            if (payload != null) {
                val src = payload.optString("src")
                if (src.startsWith("http")) pageSrc = src
                if (nick.isBlank()) nick = payload.optString("nick")
                if (desc.isBlank()) desc = payload.optString("desc")
            }
            // 图集没有 <video>，一旦从 detail 里读到 images[] 就可以收工
            if (images.isEmpty() && detailJson != null) {
                images = parseImages(detailJson!!)
            }
            if (images.isNotEmpty()) break
            // 直链和清晰度列表都到手（或列表确认拿不到）就可以收工
            if (pageSrc.isNotEmpty() && (detailJson != null || System.currentTimeMillis() > deadline - 8_000)) {
                break
            }
            delay(700)
        }
        finished = true
        if (images.isNotEmpty()) {
            onResult(
                GrabResult(
                    title = desc.ifBlank { "抖音图文" },
                    author = nick.ifBlank { "抖音" },
                    qualities = emptyList(),
                    images = images,
                ),
            )
            return@LaunchedEffect
        }
        if (pageSrc.isEmpty()) {
            onResult(null)
            return@LaunchedEffect
        }
        val fromApi = detailJson?.let { parseQualities(it, pageSrc) }.orEmpty()
        onResult(
            GrabResult(
                title = desc.ifBlank { "抖音视频" },
                author = nick.ifBlank { "抖音" },
                qualities = fromApi.ifEmpty {
                    listOf(QualityOption("原画", "官方播放页", pageSrc))
                },
            ),
        )
    }

    DisposableEffect(awemeId) {
        onDispose {
            webView?.let {
                runCatching {
                    it.stopLoading()
                    it.loadUrl("about:blank")
                    it.destroy()
                }
            }
            webView = null
        }
    }
}

/** 用同样的 URL、头和 Cookie 把请求重发一遍，返回 (状态码, 响应体, 响应头)；失败就返回 null 让页面自己拿。 */
private fun mirrorRequest(request: WebResourceRequest): Triple<Int, String, Map<String, String>>? {
    val url = try {
        request.url.toString()
    } catch (e: Exception) {
        return null
    }
    return try {
        val builder = Request.Builder().url(url)
        request.requestHeaders.forEach { (k, v) ->
            if (!k.equals("Accept-Encoding", ignoreCase = true)) builder.header(k, v)
        }
        CookieManager.getInstance().getCookie(url)?.let { builder.header("Cookie", it) }
        Http.client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful || text.isBlank()) {
                Log.d("WebGrabber", "mirror ${response.code} ${text.take(60)}")
                null
            } else {
                val headers = LinkedHashMap<String, String>()
                response.headers.forEach { (name, value) ->
                    if (!name.equals("content-encoding", true) && !name.equals("content-length", true)) {
                        headers[name] = value
                    }
                }
                Log.d("WebGrabber", "mirror ok ${response.code} ${text.length} chars")
                Triple(response.code, text, headers)
            }
        }
    } catch (e: Exception) {
        Log.d("WebGrabber", "mirror failed ${e.message}")
        null
    }
}

/**
 * 图文 / 图集作品的原图列表。
 * detail 里的 images[] 每项各带一组地址：url_list 是原图（无平台水印），
 * download_url_list 是带「抖音号」角标的下载版，所以优先 url_list。
 */
private fun parseImages(jsonText: String): List<ImageItem> {
    val detail = runCatching { JSONObject(jsonText).optJSONObject("aweme_detail") }.getOrNull()
        ?: return emptyList()
    val arr = detail.optJSONArray("images") ?: return emptyList()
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
        // 同一张图 url_list 里给了 webp 和 jpeg 两份，优先 jpeg（体积更大、兼容性最好）
        val url = clean.firstOrNull { it.startsWith("http") && isJpeg(it) }
            ?: clean.firstOrNull { it.startsWith("http") }
            ?: watermarked.firstOrNull { it.startsWith("http") }
            ?: continue
        if (!seen.add(url)) continue
        val w = img.optInt("width", img.optInt("image_width", 0))
        val h = img.optInt("height", img.optInt("image_height", 0))
        out += ImageItem(url, w, h, livePhotoUrl(img))
    }
    return out
}

/**
 * 动图（实况图）的短视频地址。
 * 结构不固定：图片项里可能挂 video.play_addr，也可能挂在 video.bit_rate[] 里，
 * 甚至只有 video 自身的 url_list，所以逐个位置退让取第一条能用的 http 地址。
 */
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

/**
 * 从 aweme_detail 里挑出视频的原生清晰度档位。
 * play_addr 是最高画质那一档，bit_rate[] 里是按码率排列的其它档位。
 */
private fun parseQualities(jsonText: String, fallbackUrl: String): List<QualityOption> {
    val detail = runCatching { JSONObject(jsonText).optJSONObject("aweme_detail") }.getOrNull()
        ?: return emptyList()
    val video = detail.optJSONObject("video") ?: return emptyList()
    val options = mutableListOf<QualityOption>()

    fun addOption(label: String, addr: JSONObject?, insertFirst: Boolean = false) {
        val url = addr?.optJSONArray("url_list")?.let { list ->
            (0 until list.length()).map { list.optString(it) }.firstOrNull { it.startsWith("http") }
        } ?: return
        if (options.any { it.url == url }) return
        val w = addr.optInt("width", 0)
        val h = addr.optInt("height", 0)
        val size = addr.optLong("data_size", 0L)
        val info = buildString {
            if (w > 0 && h > 0) append("${w}×$h")
            if (size > 0) {
                if (isNotEmpty()) append(" · ")
                append("%.1f MB".format(size / 1024.0 / 1024.0))
            }
        }
        val option = QualityOption(label, info.ifBlank { "原始文件" }, url)
        if (insertFirst) options.add(0, option) else options += option
    }

    val bitRates = video.optJSONArray("bit_rate")
    if (bitRates != null) {
        // 原画 = 所有档位里体积最大的那条（抖音原片基本就是它）
        val all = (0 until bitRates.length()).mapNotNull { bitRates.optJSONObject(it)?.optJSONObject("play_addr") }
        all.maxByOrNull { it.optLong("data_size") }?.let { addOption("原画", it) }
        addOption("原画", video.optJSONObject("play_addr"))

        // 再按档位列其它清晰度；adapt_* 是自适应低延迟流，标称尺寸不可靠，跳过
        val byGear = mutableMapOf<Int, JSONObject>()
        for (i in 0 until bitRates.length()) {
            val item = bitRates.optJSONObject(i) ?: continue
            val gear = item.optString("gear_name")
            if (gear.startsWith("adapt_")) continue
            val addr = item.optJSONObject("play_addr") ?: continue
            // normal_1080_0 / 540_1_1 / low_720_0 里第一段数字就是标称档位；取不到再用实际高度
            val gearHeight = Regex("""(\d{3,4})""").find(gear)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: addr.optInt("height", 0)
            if (gearHeight <= 0) continue
            val prev = byGear[gearHeight]
            if (prev == null || addr.optLong("data_size") > prev.optLong("data_size")) {
                byGear[gearHeight] = addr
            }
        }
        byGear.entries
            .sortedByDescending { it.key }
            .take(3)
            .forEach { (gearHeight, addr) -> addOption("${gearHeight}P", addr) }
    }

    // 一档都没挑出来，就用播放页那条
    if (options.isEmpty()) {
        addOption("原画", video.optJSONObject("play_addr"))
    }

    if (options.isEmpty()) {
        options += QualityOption("原画", "官方播放页", fallbackUrl)
    }
    return options.take(4)
}

private suspend fun evalJs(view: WebView, script: String): String =
    suspendCancellableCoroutine { cont ->
        view.evaluateJavascript(script) { value -> cont.resume(value ?: "null") }
    }

/** evaluateJavascript 返回的是 JSON 字符串字面量（带转义），先还原成真正的 JSON 文本。 */
private fun unquote(raw: String): String =
    runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrElse { raw }
