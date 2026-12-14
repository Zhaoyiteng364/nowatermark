package com.example.nowatermark.data

import android.content.Context
import java.io.File

/**
 * vivo 的动态照片是「同目录、同名的 jpg + mp4」两份文件：
 * 相册靠 MediaStore 里两条记录相同的 live_photo id 认出这是一张动态照片，
 * 而 jpg 末尾还挂着一段 vivo 自己写的尾部数据（`streaminfo` … `cameralbum!` + id）。
 *
 * 这段尾部数据是 vivo 相机生成的，格式没有公开；这里从实拍样张里抠出来当模板，
 * 把里面的 id 换成我们自己的，再贴到图片末尾，结构就跟相机拍的一致。
 */
object VivoLivePhoto {

    private const val TEMPLATE_ID = "1796204039672d2816b400000000"
    private const val ASSET = "vivo_live_tail.bin"

    val idLength: Int get() = TEMPLATE_ID.length

    /**
     * 生成一段活的 id：时间和随机串拼出来，长度必须和模板里的 id 一致，
     * 否则尾部数据的长度对不上，相机会认不出。
     */
    fun newId(): String {
        val raw = System.currentTimeMillis().toString() +
            java.util.UUID.randomUUID().toString().replace("-", "").take(7)
        return raw.take(TEMPLATE_ID.length).padEnd(TEMPLATE_ID.length, '0')
    }

    /** 把图片和 vivo 尾部数据拼成一个文件；成功返回 true。 */
    fun build(context: Context, image: File, out: File, id: String): Boolean = runCatching {
        val jpeg = image.readBytes()
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return false
        val tail = context.assets.open(ASSET).use { it.readBytes() }
        val patched = String(tail, Charsets.ISO_8859_1)
            .replace(TEMPLATE_ID, id.padEnd(idLength, '0').take(idLength))
            .toByteArray(Charsets.ISO_8859_1)
        out.outputStream().use { os ->
            os.write(jpeg)
            os.write(patched)
        }
        out.length() > jpeg.size
    }.getOrDefault(false)

    /** 这台机器是不是 vivo / iQOO（同一套相册）。 */
    fun isVivoDevice(): Boolean {
        val brand = android.os.Build.BRAND.lowercase()
        val manufacturer = android.os.Build.MANUFACTURER.lowercase()
        return brand.contains("vivo") || manufacturer.contains("vivo") ||
            brand.contains("iqoo") || manufacturer.contains("iqoo")
    }
}
