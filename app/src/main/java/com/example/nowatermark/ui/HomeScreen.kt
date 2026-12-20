package com.example.nowatermark.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.nowatermark.BuildConfig
import com.example.nowatermark.data.DouyinParser
import com.example.nowatermark.data.HistoryStore
import com.example.nowatermark.data.Http
import com.example.nowatermark.data.ImageItem
import com.example.nowatermark.data.VideoDownloader
import com.example.nowatermark.data.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val parser = remember { DouyinParser() }
    val downloader = remember { VideoDownloader() }

    var input by remember { mutableStateOf("") }
    var parsing by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<VideoInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var history by remember { mutableStateOf(HistoryStore.load(context)) }
    var toast by remember { mutableStateOf<String?>(null) }
    var webTask by remember { mutableStateOf<String?>(null) }
    var qualities by remember { mutableStateOf<List<QualityOption>>(emptyList()) }
    var chosen by remember { mutableIntStateOf(0) }
    var images by remember { mutableStateOf<List<ImageItem>>(emptyList()) }
    var imageDone by remember { mutableIntStateOf(0) }
    // 免签名分享页已经先拿到一份结果（图文是原图，视频是默认画质直链），
    // 先摆上兜底；WebView 拿到 detail（动图视频 / 多档画质）后再决定用哪份
    var fallbackInfo by remember { mutableStateOf<VideoInfo?>(null) }

    fun startParse(textOverride: String? = null) {
        val text = (textOverride ?: input).trim()
        if (text.isEmpty()) {
            error = "先把抖音的分享链接粘进来"
            return
        }
        if (DIRECT_MP4.matches(text)) {
            error = null
            progress = 0
            info = VideoInfo(
                awemeId = System.currentTimeMillis().toString(),
                title = "直链视频",
                author = "直链",
                durationMs = 0L,
                coverUrl = null,
                playUrl = text,
            )
            return
        }
        scope.launch {
            parsing = true
            error = null
            info = null
            images = emptyList()
            imageDone = 0
            progress = 0
            fallbackInfo = null
            // 1. 先试免签名的分享页解析，拿到的结果先摆上兜底：
            //    图文是原图列表；视频是默认画质直链（时长、封面也一并有了）
            val fast = runCatching { parser.parse(text) }.getOrNull()
            if (fast != null) {
                fallbackInfo = fast
                qualities = emptyList()
                images = fast.images
                imageDone = 0
                info = fast
            }
            // 2. 再开 WebView 去拿 detail：
            //    图文——动图（实况）的小视频只有 detail 接口才有，拿到就换成带视频的那份，拿不到就用分享页几张静态图；
            //    视频——多档清晰度（原画/1080P…）也是 detail 才有，拿到就换成带画质选项的那份，拿不到就用兜底直链
            val id = awemeIdOf(text) ?: runCatching { parser.resolveId(text) }.getOrNull()
            if (id == null) {
                if (fast == null) {
                    error = "没从这段文字里认出抖音链接。在抖音里点「分享 → 复制链接」，整段粘进来。"
                }
                parsing = false
                return@launch
            }
            webTask = id
        }
    }

    fun onGrabResult(result: GrabResult?) {
        val resolvedId = webTask
        webTask = null
        parsing = false
        val fallback = fallbackInfo
        fallbackInfo = null
        if (result == null) {
            // WebView 没拿到东西：有兜底就用兜底，没有才报错
            if (fallback == null) error = "这次没取到视频地址，稍后重试一次。"
            return
        }
        // 分享页判定是图文的，绝不能再按视频去下（那条 play_addr 是空壳，下下来 0 字节）
        if (fallback != null && fallback.images.isNotEmpty()) {
            if (result.images.isNotEmpty()) {
                images = result.images
                imageDone = 0
                info = fallback.copy(images = result.images)
            }
            return
        }
        if (result.images.isNotEmpty()) {
            // 分享页没认出图文、detail 认出来了：以 detail 为准
            qualities = emptyList()
            images = result.images
            imageDone = 0
            info = VideoInfo(
                awemeId = awemeIdOf(input) ?: resolvedId ?: System.currentTimeMillis().toString(),
                title = result.title,
                author = result.author,
                durationMs = 0L,
                coverUrl = null,
                playUrl = "",
                images = result.images,
            )
            return
        }
        val videoFallback = fallback?.takeIf { it.images.isEmpty() }
        val options = result.qualities.ifEmpty {
            videoFallback?.playUrl?.takeIf { it.isNotBlank() }
                ?.let { listOf(QualityOption("原画", "分享页直链", it)) }
                .orEmpty()
        }
        qualities = options
        chosen = 0
        images = emptyList()
        imageDone = 0
        info = VideoInfo(
            awemeId = awemeIdOf(input) ?: resolvedId ?: System.currentTimeMillis().toString(),
            title = result.title.takeUnless { it == "抖音视频" || it == "抖音图文" || it.isBlank() }
                ?: videoFallback?.title.orEmpty().ifBlank { result.title },
            author = result.author.takeUnless { it == "抖音" || it.isBlank() }
                ?: videoFallback?.author.orEmpty().ifBlank { result.author },
            durationMs = videoFallback?.durationMs ?: 0L,
            coverUrl = videoFallback?.coverUrl,
            playUrl = options.firstOrNull()?.url ?: videoFallback?.playUrl.orEmpty(),
        )
    }

    fun startDownload(target: VideoInfo) {
        if (downloading) return
        if (images.isNotEmpty()) {
            scope.launch {
                downloading = true
                imageDone = 0
                error = null
                runCatching {
                    downloader.downloadImages(
                        context = context,
                        awemeId = target.awemeId,
                        title = target.title,
                        author = target.author,
                        images = images,
                        onProgress = { done, _ -> imageDone = done },
                    )
                }
                    .onSuccess { result ->
                        history = HistoryStore.add(
                            context,
                            HistoryStore.Entry(
                                awemeId = target.awemeId,
                                title = target.title,
                                author = target.author,
                                coverUrl = target.coverUrl,
                                fileName = buildString {
                                    append("${result.saved} 张图片")
                                    if (result.videos > 0) append(" · ${result.videos} 张 Live Photo")
                                },
                                time = System.currentTimeMillis(),
                                kind = if (result.videos > 0) HistoryStore.KIND_LIVE else HistoryStore.KIND_IMAGES,
                                link = input.trim(),
                            ),
                        )
                        val base = buildString {
                            append("已保存 ${result.saved} 张图片")
                            if (result.videos > 0) append("，其中 ${result.videos} 张是 Live Photo")
                        }
                        toast = if (result.failed > 0) {
                            "$base，${result.failed} 项没下来（网络波动，可再点一次补）"
                        } else {
                            "$base 到相册"
                        }
                    }
                    .onFailure { error = it.message ?: "图片下载失败，稍后再试" }
                downloading = false
            }
            return
        }
        val url = qualities.getOrNull(chosen)?.url ?: target.playUrl
        scope.launch {
            downloading = true
            progress = 0
            error = null
            runCatching { downloader.download(context, target.copy(playUrl = url)) { p -> progress = p } }
                .onSuccess { fileName ->
                    val entry = HistoryStore.Entry(
                        awemeId = target.awemeId,
                        title = target.title,
                        author = target.author,
                        coverUrl = target.coverUrl,
                        fileName = fileName,
                        time = System.currentTimeMillis(),
                        kind = HistoryStore.KIND_VIDEO,
                        link = input.trim(),
                    )
                    history = HistoryStore.add(context, entry)
                    toast = "已保存到相册 Movies/NoWatermark"
                }
                .onFailure { error = it.message ?: "下载失败，稍后再试" }
            downloading = false
        }
    }

    LaunchedEffect(toast) {
        toast?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            toast = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("抖音无水印下载")
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "在抖音里点「分享 → 复制链接」，把整段文字粘到下面。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("分享链接或分享文本") },
                minLines = 3,
                maxLines = 6,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { startParse() },
                    enabled = !parsing && !downloading,
                ) {
                    Text(if (parsing) "解析中…" else "解析")
                }
                TextButton(
                    onClick = {
                        input = ""
                        info = null
                        error = null
                        progress = 0
                    },
                    enabled = !parsing && !downloading,
                ) {
                    Text("清空")
                }
            }

            error?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            webTask?.let { id ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (fallbackInfo?.images?.isNotEmpty() == true) {
                                "正在确认有没有动图（实况）视频，大约 3–10 秒…"
                            } else {
                                "正在打开抖音官方播放页提取各档画质，大约 3–10 秒…"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        DouyinWebGrabber(awemeId = id) { result ->
                            onGrabResult(result)
                        }
                    }
                }
            }

            info?.let { video ->
                VideoCard(
                    video = video,
                    downloading = downloading,
                    progress = progress,
                    qualities = qualities,
                    chosen = chosen,
                    images = images,
                    imageDone = imageDone,
                    onChoose = { chosen = it },
                    onDownload = { startDownload(video) },
                )
            }

            if (history.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(top = 8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "最近下载",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { history = HistoryStore.clear(context) },
                        enabled = !parsing && !downloading,
                    ) {
                        Text("清空记录")
                    }
                }
                history.forEach { item ->
                    HistoryRow(
                        entry = item,
                        enabled = !parsing && !downloading,
                        onClick = {
                            if (looksLikeFetchableLink(item.link)) {
                                input = item.link
                                info = null
                                error = null
                                progress = 0
                                qualities = emptyList()
                                images = emptyList()
                                imageDone = 0
                                startParse(item.link)
                            } else {
                                error = "这条记录是旧版本存的，没留下链接。重新在抖音复制一次分享文本粘进来吧。"
                            }
                        },
                        onDelete = { history = HistoryStore.remove(context, item.awemeId) },
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun VideoCard(
    video: VideoInfo,
    downloading: Boolean,
    progress: Int,
    qualities: List<QualityOption>,
    chosen: Int,
    images: List<ImageItem>,
    imageDone: Int,
    onChoose: (Int) -> Unit,
    onDownload: () -> Unit,
) {
    val imageMode = images.isNotEmpty()
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row {
                CoverImage(
                    url = video.coverUrl ?: images.firstOrNull()?.url,
                    modifier = Modifier
                        .size(width = 90.dp, height = 120.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = video.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "@${video.author}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (imageMode) {
                        Text(
                            text = "图文 · 共 ${images.size} 张原图",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val liveCount = images.count { it.isLivePhoto }
                        if (liveCount > 0) {
                            Text(
                                text = "其中 $liveCount 张是动图，会合成 Live Photo（单张动态照片）保存",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else {
                        Text(
                            text = "时长 ${formatDuration(video.durationMs)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (imageMode) {
                Text("图片预览", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    images.take(3).forEach { image ->
                        ImagePreview(
                            url = image.url,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(8.dp)),
                        )
                    }
                    repeat((3 - images.size.coerceAtMost(3)).coerceAtLeast(0)) {
                        Spacer(Modifier.weight(1f))
                    }
                }
                if (images.size > 3) {
                    Text(
                        text = "另外 ${images.size - 3} 张同样会一起保存",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (!imageMode && qualities.isNotEmpty()) {
                Text(
                    text = "下载画质",
                    style = MaterialTheme.typography.labelLarge,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    qualities.forEachIndexed { index, option ->
                        FilterChip(
                            selected = index == chosen,
                            onClick = { if (!downloading) onChoose(index) },
                            label = {
                                Column {
                                    Text(option.label, style = MaterialTheme.typography.labelLarge)
                                    Text(
                                        text = option.detail,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                        )
                    }
                }
            }

            if (downloading) {
                if (imageMode) {
                    LinearProgressIndicator(
                        progress = { if (images.isEmpty()) 0f else imageDone.toFloat() / images.size },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "正在保存 第 $imageDone/${images.size} 张",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "正在下载 $progress%",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else {
                Button(onClick = onDownload, modifier = Modifier.fillMaxWidth()) {
                    Text(if (imageMode) "保存全部 ${images.size} 张图片" else "下载到相册")
                }
            }
        }
    }
}

@Composable
private fun CoverImage(url: String?, modifier: Modifier = Modifier) {
    val bitmap = rememberRemoteBitmap(url)
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
    } else {
        Spacer(
            modifier = modifier.then(
                Modifier
                    .height(120.dp)
                    .clip(RoundedCornerShape(8.dp)),
            ),
        )
    }
}

@Composable
private fun ImagePreview(url: String, modifier: Modifier = Modifier) {
    val bitmap = rememberRemoteBitmap(url)
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
    } else {
        Spacer(modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant))
    }
}

@Composable
private fun rememberRemoteBitmap(url: String?): Bitmap? {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = url) {
        value = if (url.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", Http.MOBILE_UA)
                        .header("Referer", "https://www.douyin.com/")
                        .build()
                    Http.client.newCall(request).execute().use { response ->
                        response.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
                    }
                }.getOrNull()
            }
        }
    }
    return bitmap
}

@Composable
private fun HistoryRow(
    entry: HistoryStore.Entry,
    enabled: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val accent = when (entry.kind) {
        HistoryStore.KIND_LIVE -> MaterialTheme.colorScheme.tertiary
        HistoryStore.KIND_IMAGES -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.secondary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.kind,
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(accent.copy(alpha = 0.12f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(entry.time)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = entry.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "@${entry.author} · ${entry.fileName}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onDelete, enabled = enabled) {
            Text("删除", style = MaterialTheme.typography.labelSmall)
        }
    }
}

private val DIRECT_MP4 = Regex(
    """^https?://\S*(\.mp4|mime_type=video_mp4)\S*$""",
    RegexOption.IGNORE_CASE,
)

/** 这条历史记录里存的链接还能不能重新解析（旧版本只存了时间戳当 id，那种就取不回来）。 */
private fun looksLikeFetchableLink(link: String): Boolean {
    val text = link.trim()
    if (text.isEmpty()) return false
    if (DIRECT_MP4.matches(text)) return true
    // 短链（v.douyin.com）本身不带作品 ID，但完全可以重新解析
    if (Regex("""https?://[^\s]*douyin\.com/[^\s]*""", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
        // 老记录里那种 https://www.douyin.com/video/1797…（13 位时间戳）不算数，真作品 ID 是 19 位
        if (Regex("""douyin\.com/(?:video|note)/\d{1,14}(?!\d)""", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return false
        }
        return true
    }
    return Regex("""\d{15,}""").containsMatchIn(text)
}

private fun awemeIdOf(text: String): String? =
    Regex("""(?:video|note)/(\d{6,})""").find(text)?.groupValues?.get(1)
        ?: Regex("""modal_id=(\d{6,})""").find(text)?.groupValues?.get(1)
        ?: Regex("""(\d{15,})""").find(text)?.value

private fun formatDuration(ms: Long): String {
    if (ms <= 0) return "--:--"
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}
