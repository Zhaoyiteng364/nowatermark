package com.example.nowatermark.data

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import com.example.nowatermark.ui.ImageItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException

/** 图集保存结果：成功几张图、几张动图（短视频）、失败几项。 */
data class ImageSaveResult(val saved: Int, val failed: Int, val videos: Int = 0)

/**
 * 下载到缓存目录，再通过 MediaStore 落进相册的 Movies/NoWatermark。
 * 不申请任何存储权限：minSdk 29 之后写自己创建的多媒体条目不需要 WRITE_EXTERNAL_STORAGE。
 */
class VideoDownloader(private val client: okhttp3.OkHttpClient = Http.client) {

    suspend fun download(
        context: Context,
        info: VideoInfo,
        onProgress: (Int) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val temp = File(context.cacheDir, "dl_${info.awemeId}.mp4")
        downloadToFile(info.playUrl, temp, onProgress)

        val name = buildFileName(info)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/NoWatermark")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, values)
            ?: throw IOException("相册写入失败，可能是系统拒绝了 MediaStore 请求。")

        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                temp.inputStream().use { it.copyTo(out, DEFAULT_BUFFER_SIZE) }
            } ?: throw IOException("打开相册输出流失败。")
        } catch (e: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw e
        }

        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        temp.delete()
        name
    }

    /**
     * 图文 / 图集：逐张下载原图并写入相册 Pictures/NoWatermark；
     * 动图（实况图）额外把对应的短视频写进 Movies/NoWatermark。
     * 单张失败只跳过该张（会重试），不影响其余，返回值里带上成功/失败张数。
     */
    suspend fun downloadImages(
        context: Context,
        awemeId: String,
        title: String,
        author: String,
        images: List<ImageItem>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ImageSaveResult = withContext(Dispatchers.IO) {
        var saved = 0
        var failed = 0
        var videos = 0
        var lastError: Exception? = null
        var lastErrorIsVideo = false
        onProgress(0, images.size)
        images.forEachIndexed { index, item ->
            val url = item.url
            val isWebp = url.substringBefore('?').endsWith(".webp", ignoreCase = true)
            val ext = if (isWebp) "webp" else "jpg"
            val mime = if (isWebp) "image/webp" else "image/jpeg"
            val temp = File(context.cacheDir, "img_${awemeId}_$index.$ext")
            try {
                downloadToFile(url, temp, {})
                val name = buildImageFileName(awemeId, author, index, images.size, ext)
                saveToGallery(context, temp, name, mime, MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "Pictures/NoWatermark")
                saved++
            } catch (e: Exception) {
                failed++
                lastError = e
                lastErrorIsVideo = false
            } finally {
                temp.delete()
            }

            // 动图：同一序号对应一段短视频，图存成功后跟着存
            val videoUrl = item.videoUrl
            if (!videoUrl.isNullOrBlank()) {
                val vTemp = File(context.cacheDir, "live_${awemeId}_$index.mp4")
                try {
                    downloadToFile(videoUrl, vTemp, {})
                    val vName = buildImageFileName(awemeId, author, index, images.size, "mp4")
                    saveToGallery(context, vTemp, vName, "video/mp4", MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "Movies/NoWatermark")
                    videos++
                } catch (e: Exception) {
                    failed++
                    lastError = e
                    lastErrorIsVideo = true
                } finally {
                    vTemp.delete()
                }
            }
            onProgress(saved, images.size)
        }
        if (saved == 0) throw lastError ?: IOException("图片下载失败，稍后再试。")
        ImageSaveResult(saved = saved, failed = failed, videos = videos)
    }

    /** 把缓存里的临时文件写进 MediaStore（图片或视频），失败时删掉半成品。 */
    private fun saveToGallery(
        context: Context,
        temp: File,
        displayName: String,
        mime: String,
        collection: android.net.Uri,
        relativePath: String,
    ) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(collection, values)
            ?: throw IOException("相册写入失败，可能是系统拒绝了 MediaStore 请求。")
        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                temp.inputStream().use { it.copyTo(out, DEFAULT_BUFFER_SIZE) }
            } ?: throw IOException("打开相册输出流失败。")
        } catch (e: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw e
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
    }

    private fun downloadToFile(url: String, target: File, onProgress: (Int) -> Unit) {
        var lastError: IOException? = null
        // CDN 偶发 reset，单张最多试三次
        for (attempt in 0 until 3) {
            try {
                downloadOnce(url, target, onProgress)
                return
            } catch (e: IOException) {
                lastError = e
                target.delete()
                if (attempt < 2) Thread.sleep(400L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("下载失败，稍后再试。")
    }

    private fun downloadOnce(url: String, target: File, onProgress: (Int) -> Unit) {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", Http.MOBILE_UA)
        // 只有抖音自家的 CDN 才需要带 Referer，给别家带反而容易被防盗链拦成 403
        if (url.contains("douyin") || url.contains("douyinvod") || url.contains("amemv") ||
            url.contains("snssdk") || url.contains("zjcdn") || url.contains("byteimg")
        ) {
            builder.header("Referer", "https://www.douyin.com/")
        }
        val request = builder.build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("下载失败：HTTP ${response.code}，视频地址可能已过期，重新解析一次试试。")
            }
            val body = response.body ?: throw IOException("下载失败：服务器没返回内容。")
            val total = body.contentLength()

            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val percent = (downloaded * 100 / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
        }
        if (target.length() == 0L) throw IOException("下载到的文件是空的，视频地址可能已失效。")
        onProgress(100)
    }

    private fun buildFileName(info: VideoInfo): String {
        val raw = "抖音_${info.author}_${info.awemeId}.mp4"
        return sanitize(raw)
    }

    private fun buildImageFileName(
        awemeId: String,
        author: String,
        index: Int,
        total: Int,
        ext: String,
    ): String {
        val page = if (total > 1) "_%02d".format(index + 1) else ""
        return sanitize("抖音_${author}${page}_${awemeId}.$ext")
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|\s]"""), "_")
}
