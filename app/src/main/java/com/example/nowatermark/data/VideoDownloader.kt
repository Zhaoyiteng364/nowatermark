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
import java.util.UUID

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
     * 动图（实况图）会和对应的短视频合成「动态照片」（Motion Photo）存成一张 JPEG，
     * 合成失败（比如原图是 webp、或视频有问题）时退回成「图片 + 独立 mp4」。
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
        var motionPhotos = 0
        var lastError: Exception? = null
        onProgress(0, images.size)
        val imagesUri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val videosUri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        images.forEachIndexed { index, item ->
            val url = item.url
            val isWebp = url.substringBefore('?').endsWith(".webp", ignoreCase = true)
            val ext = if (isWebp) "webp" else "jpg"
            val mime = if (isWebp) "image/webp" else "image/jpeg"
            val temp = File(context.cacheDir, "img_${awemeId}_$index.$ext")
            val videoUrl = item.videoUrl
            try {
                downloadToFile(url, temp, {})
                val name = buildImageFileName(awemeId, author, index, images.size, ext)

                // 动图：vivo 用「同名 jpg + mp4」的成对结构，其它机器用谷歌的动态照片（单文件）
                if (!videoUrl.isNullOrBlank() && !isWebp) {
                    val vTemp = File(context.cacheDir, "live_${awemeId}_$index.mp4")
                    val motionTemp = File(context.cacheDir, "motion_${awemeId}_$index.jpg")
                    try {
                        downloadToFile(videoUrl, vTemp, {})
                        var packaged = false
                        if (VivoLivePhoto.isVivoDevice()) {
                            val id = VivoLivePhoto.newId()
                            if (VivoLivePhoto.build(context, temp, motionTemp, id)) {
                                val imageUri = saveToGallery(
                                    context, motionTemp, name, "image/jpeg",
                                    imagesUri, "Pictures/NoWatermark",
                                )
                                val sidecar = name.substringBeforeLast('.') + ".mp4"
                                val videoUri = runCatching {
                                    saveToGallery(
                                        context, vTemp, sidecar, "video/mp4",
                                        videosUri, "Pictures/NoWatermark",
                                    )
                                }.getOrNull()
                                markLivePhoto(context, imageUri, videoUri, id)
                                packaged = true
                            }
                        } else if (MotionPhoto.build(temp, vTemp, motionTemp)) {
                            val imageUri = saveToGallery(
                                context, motionTemp, name, "image/jpeg",
                                imagesUri, "Pictures/NoWatermark",
                            )
                            markLivePhoto(context, imageUri, null, VivoLivePhoto.newId())
                            packaged = true
                        }
                        if (packaged) {
                            saved++
                            motionPhotos++
                        } else {
                            // 打包失败：图片照常存，视频单独存一份
                            saveToGallery(context, temp, name, mime, imagesUri, "Pictures/NoWatermark")
                            saved++
                            saveToGallery(
                                context, vTemp,
                                buildImageFileName(awemeId, author, index, images.size, "mp4"),
                                "video/mp4", videosUri, "Movies/NoWatermark",
                            )
                        }
                    } catch (e: Exception) {
                        failed++
                        lastError = e
                        // 视频没拿到时至少把图存下来
                        runCatching {
                            saveToGallery(context, temp, name, mime, imagesUri, "Pictures/NoWatermark")
                            saved++
                        }
                    } finally {
                        vTemp.delete()
                        motionTemp.delete()
                    }
                } else {
                    saveToGallery(context, temp, name, mime, imagesUri, "Pictures/NoWatermark")
                    saved++
                    // 原图是 webp 的动图：没法塞进 JPEG，视频单独存
                    if (!videoUrl.isNullOrBlank()) {
                        val vTemp = File(context.cacheDir, "live_${awemeId}_$index.mp4")
                        try {
                            downloadToFile(videoUrl, vTemp, {})
                            saveToGallery(
                                context, vTemp,
                                buildImageFileName(awemeId, author, index, images.size, "mp4"),
                                "video/mp4", videosUri, "Movies/NoWatermark",
                            )
                        } catch (e: Exception) {
                            failed++
                            lastError = e
                        } finally {
                            vTemp.delete()
                        }
                    }
                }
            } catch (e: Exception) {
                failed++
                lastError = e
            } finally {
                temp.delete()
            }
            onProgress(saved, images.size)
        }
        if (saved == 0) throw lastError ?: IOException("图片下载失败，稍后再试。")
        ImageSaveResult(saved = saved, failed = failed, videos = motionPhotos)
    }

    /** 把缓存里的临时文件写进 MediaStore（图片或视频），失败时删掉半成品。 */
    private fun saveToGallery(
        context: Context,
        temp: File,
        displayName: String,
        mime: String,
        collection: android.net.Uri,
        relativePath: String,
    ): android.net.Uri {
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
        return uri
    }

    /**
     * 给「图片 + 同名 mp4」打同一个 live_photo id。
     *
     * 这个字段是 vivo / 部分 OEM 在 MediaStore 里加的一列（不是 AOSP 的公开字段），
     * 相册看到图片和视频两条记录的 id 相同、又同目录同名，就当成动态照片。
     * 写入失败（比如系统不认这一列）不影响图片已经存进相册，直接忽略即可。
     */
    private fun markLivePhoto(
        context: Context,
        imageUri: android.net.Uri?,
        videoUri: android.net.Uri?,
        id: String,
    ) {
        val values = ContentValues().apply { put("live_photo", id) }
        runCatching { imageUri?.let { context.contentResolver.update(it, values, null, null) } }
        runCatching { videoUri?.let { context.contentResolver.update(it, values, null, null) } }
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
