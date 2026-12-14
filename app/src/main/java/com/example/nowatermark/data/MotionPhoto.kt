package com.example.nowatermark.data

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把静态图 + 短视频打包成「动态照片」（Motion Photo）。
 *
 * 结构还是「一张正常 JPEG，末尾接上 mp4」，但头部必须满足安卓相册的识别习惯，
 * 这些结论是在一加 Ace 2V（ColorOS）真机上逐项试出来的：
 *
 * 1. **必须带 Exif 段**。只写 XMP 时 ColorOS 相册完全不理这张图；
 *    补一段 Exif（哪怕内容很普通）就立刻认成实况照片。这是之前一直失败的真凶。
 * 2. MPF（多图索引）不是必需的，实测去掉照样能认，所以这里不写，少一层出错可能。
 * 3. XMP 用 OPPO 自家的写法：`GCamera` + `OpCamera` 两组字段，
 *    并且**不要** `<?xpacket?>` 外壳，实测加外壳反而不被识别。
 * 4. 视频的 moov 里要塞一个 `lpex` box（内容是 `LivePhotoExtension{...}`），
 *    这是 OPPO 判断「这段视频是实况视频」的私有标记。
 * 5. 塞完 lpex 后 moov 变长，后面 mdat 整体后移，**必须同步修正 stco/co64 里的字节偏移**，
 *    否则相册能播但画面全黑（只能看到封面）。
 */
object MotionPhoto {

    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

    /** OPPO 的 lpex box，取自真机实拍样本，原样保留。 */
    private val LPEX_BOX: ByteArray = run {
        val payload = """LivePhotoExtension{"desc":"OppoMotionVideoExt","version":0}""".toByteArray(Charsets.UTF_8)
        val size = 8 + payload.size
        ByteArray(4) { ((size shr (24 - it * 8)) and 0xFF).toByte() } + "lpex".toByteArray() + payload
    }

    /**
     * 合成动态照片。返回是否成功；失败时调用方可以退回成「图片 + 独立 mp4」。
     */
    fun build(image: File, video: File, out: File): Boolean = runCatching {
        val raw = image.readBytes()
        if (raw.size < 4 || raw[0] != 0xFF.toByte() || raw[1] != 0xD8.toByte()) return false
        val mp4 = addLiveBox(video.readBytes()) ?: return false
        val jpeg = stripApp1(raw)
        val size = jpegSize(jpeg)
        val xmp = appSegment(0xE1, XMP_HEADER.toByteArray(Charsets.UTF_8) + xmpPacket(mp4.size.toLong()).toByteArray(Charsets.UTF_8))
        val exif = appSegment(0xE1, Exif.create(size.first, size.second))

        out.outputStream().use { os ->
            os.write(jpeg, 0, 2)                // SOI
            os.write(xmp)                       // XMP：声明后面挂着视频
            os.write(exif)                      // Exif：ColorOS 相册的入场券
            os.write(jpeg, 2, jpeg.size - 2)    // 原 JPEG 其余部分
            os.write(mp4)                       // 视频追加在末尾
        }
        out.length() > 0
    }.getOrDefault(false)

    /**
     * 去掉原图里已有的 XMP / Exif 段（APP1），避免和自己写的重复，
     * 也把自己以前生成的半成品洗干净。
     */
    private fun stripApp1(jpeg: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(jpeg.size)
        out.write(jpeg, 0, 2)
        var i = 2
        while (i + 4 <= jpeg.size) {
            if (jpeg[i] != 0xFF.toByte()) break
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xDA) {                 // SOS 之后是压缩数据，整段原样带走
                out.write(jpeg, i, jpeg.size - i)
                return out.toByteArray()
            }
            val len = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            val end = i + 2 + len
            if (len < 2 || end > jpeg.size) break
            if (marker != 0xE1) out.write(jpeg, i, end - i)
            i = end
        }
        if (i < jpeg.size) out.write(jpeg, i, jpeg.size - i)
        return out.toByteArray()
    }

    /** 从 SOF 段读真实的像素宽高（Exif 里要用）。 */
    private fun jpegSize(jpeg: ByteArray): Pair<Int, Int> {
        var i = 2
        while (i + 9 < jpeg.size) {
            if (jpeg[i] != 0xFF.toByte()) break
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xDA) break
            val len = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                val h = ((jpeg[i + 5].toInt() and 0xFF) shl 8) or (jpeg[i + 6].toInt() and 0xFF)
                val w = ((jpeg[i + 7].toInt() and 0xFF) shl 8) or (jpeg[i + 8].toInt() and 0xFF)
                if (w > 0 && h > 0) return w to h
            }
            if (len < 2) break
            i += 2 + len
        }
        return 0 to 0
    }

    /** APPn 段：FF En + 长度 + 内容。长度必须如实包含内容，多一个字节都会让解析器错位。 */
    private fun appSegment(marker: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 2
        val bytes = ByteArray(2 + length)
        bytes[0] = 0xFF.toByte()
        bytes[1] = marker.toByte()
        bytes[2] = ((length shr 8) and 0xFF).toByte()
        bytes[3] = (length and 0xFF).toByte()
        payload.copyInto(bytes, 4)
        return bytes
    }

    /**
     * 给视频的 moov 追加 lpex box，并修正在插入点之后的 stco / co64 偏移。
     * 返回 null 表示这不是一个能读懂结构的 mp4（调用方会退回成「图片 + 独立视频」）。
     */
    private fun addLiveBox(mp4: ByteArray): ByteArray? {
        val moov = findBox(mp4, 0, mp4.size, "moov") ?: return null
        val moovStart = moov.first
        val moovEnd = moov.second
        val delta = LPEX_BOX.size
        val shifted = ByteArray(mp4.size + delta)
        System.arraycopy(mp4, 0, shifted, 0, moovEnd)
        System.arraycopy(LPEX_BOX, 0, shifted, moovEnd, delta)
        System.arraycopy(mp4, moovEnd, shifted, moovEnd + delta, mp4.size - moovEnd)
        // lpex 插在 moov 内部末尾，moov 自身要跟着变长（OPPO 实拍样本就是这么放的）
        writeInt(shifted, moovStart, readInt(mp4, moovStart) + delta)
        // moov 内部各 box 的位置没变，可以按原偏移直接改
        patchChunkOffsets(shifted, moovStart + 8, moovEnd, moovEnd, delta)
        return shifted
    }

    /** 递归在 moov 里找 stco / co64，把指向插入点之后的偏移整体后移 delta。 */
    private fun patchChunkOffsets(data: ByteArray, start: Int, end: Int, insertAt: Int, delta: Int) {
        var i = start
        while (i + 8 <= end) {
            val size = readInt(data, i)
            val type = String(data, i + 4, 4, Charsets.US_ASCII)
            if (size < 8 || i + size > end) return
            val bodyStart = i + 8
            val bodyEnd = i + size
            when (type) {
                "stco", "co64" -> {
                    val count = readInt(data, bodyStart + 4)
                    val wide = type == "co64"
                    for (k in 0 until count) {
                        val at = bodyStart + 8 + k * (if (wide) 8 else 4)
                        if (at + (if (wide) 8 else 4) > bodyEnd) break
                        val old = if (wide) readLong(data, at) else readInt(data, at).toLong()
                        if (old >= insertAt) {
                            if (wide) writeLong(data, at, old + delta) else writeInt(data, at, (old + delta).toInt())
                        }
                    }
                }
                "trak", "mdia", "minf", "stbl", "edts", "udta", "mvex" ->
                    patchChunkOffsets(data, bodyStart, bodyEnd, insertAt, delta)
            }
            i += size
        }
    }

    private fun findBox(data: ByteArray, start: Int, end: Int, type: String): Pair<Int, Int>? {
        var i = start
        while (i + 8 <= end) {
            val size = readInt(data, i)
            if (size < 8 || i + size > end) return null
            if (String(data, i + 4, 4, Charsets.US_ASCII) == type) return i to (i + size)
            i += size
        }
        return null
    }

    private fun readInt(d: ByteArray, at: Int): Int =
        ((d[at].toInt() and 0xFF) shl 24) or ((d[at + 1].toInt() and 0xFF) shl 16) or
            ((d[at + 2].toInt() and 0xFF) shl 8) or (d[at + 3].toInt() and 0xFF)

    private fun writeInt(d: ByteArray, at: Int, v: Int) {
        d[at] = ((v ushr 24) and 0xFF).toByte()
        d[at + 1] = ((v ushr 16) and 0xFF).toByte()
        d[at + 2] = ((v ushr 8) and 0xFF).toByte()
        d[at + 3] = (v and 0xFF).toByte()
    }

    private fun readLong(d: ByteArray, at: Int): Long =
        ((d[at].toLong() and 0xFF) shl 56) or ((d[at + 1].toLong() and 0xFF) shl 48) or
            ((d[at + 2].toLong() and 0xFF) shl 40) or ((d[at + 3].toLong() and 0xFF) shl 32) or
            ((d[at + 4].toLong() and 0xFF) shl 24) or ((d[at + 5].toLong() and 0xFF) shl 16) or
            ((d[at + 6].toLong() and 0xFF) shl 8) or (d[at + 7].toLong() and 0xFF)

    private fun writeLong(d: ByteArray, at: Int, v: Long) {
        for (k in 0 until 8) d[at + k] = ((v ushr (56 - k * 8)) and 0xFF).toByte()
    }

    /** OPPO / 一加能识别的 XMP：字段和真机实拍样本一致，不带 xpacket 外壳。 */
    private fun xmpPacket(videoLength: Long): String = """
        |<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core 5.1.0-jc003">
        |  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
        |    <rdf:Description rdf:about=""
        |        xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
        |        xmlns:OpCamera="http://ns.oplus.com/photos/1.0/camera/"
        |        xmlns:Container="http://ns.google.com/photos/1.0/container/"
        |        xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
        |      GCamera:MotionPhoto="1"
        |      GCamera:MotionPhotoVersion="1"
        |      GCamera:MotionPhotoPresentationTimestampUs="0"
        |      OpCamera:MotionPhotoPrimaryPresentationTimestampUs="0"
        |      OpCamera:MotionPhotoOwner="oplus"
        |      OpCamera:OLivePhotoVersion="2"
        |      OpCamera:VideoLength="$videoLength">
        |      <Container:Directory>
        |        <rdf:Seq>
        |          <rdf:li rdf:parseType="Resource">
        |            <Container:Item
        |              Item:Mime="image/jpeg"
        |              Item:Semantic="Primary"/>
        |          </rdf:li>
        |          <rdf:li rdf:parseType="Resource">
        |            <Container:Item
        |              Item:Mime="video/mp4"
        |              Item:Semantic="MotionPhoto"
        |              Item:Length="$videoLength"/>
        |          </rdf:li>
        |        </rdf:Seq>
        |      </Container:Directory>
        |    </rdf:Description>
        |  </rdf:RDF>
        |</x:xmpmeta>
        |
    """.trimMargin()

    /**
     * 一段最小但合法的 Exif。
     *
     * 关键在 `UserComment`（0x9286）：内容必须以 `oplus_` 开头，
     * 这是 ColorOS 相册判断「这张图是本机相机拍出来的实况照片」的暗号，
     * 只写 XMP 或只写普通 Exif 都不认（真机上逐项试过）。
     */
    private object Exif {

        private const val OPLUS_COMMENT = "oplus_8388642"

        fun create(width: Int, height: Int): ByteArray {
            val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date()) + "\u0000"
            val make = "NoWatermark\u0000".toByteArray(Charsets.US_ASCII)
            val model = "MotionPhoto\u0000".toByteArray(Charsets.US_ASCII)
            val comment = ByteArray(256).also {
                OPLUS_COMMENT.toByteArray(Charsets.US_ASCII).copyInto(it, 0)
            }

            // IFD0：厂商 / 机型 / 方向 / 时间 / 指向 Exif 子表
            val ifd0Count = 5
            val ifd0Start = 8
            val exifIfdStart = ifd0Start + 2 + ifd0Count * 12 + 4
            val exifCount = 7
            val dataStart = exifIfdStart + 2 + exifCount * 12 + 4

            val ifd0Data = ArrayList<ByteArray>()
            var cursor = dataStart
            fun put(bytes: ByteArray): Int { val at = cursor; ifd0Data.add(bytes); cursor += bytes.size; return at }

            val makeAt = put(make)
            val modelAt = put(model)
            val dateAt = put(now.toByteArray(Charsets.US_ASCII))
            val originalAt = put(now.toByteArray(Charsets.US_ASCII))
            val digitizedAt = put(now.toByteArray(Charsets.US_ASCII))
            val commentAt = put(comment)

            val out = java.io.ByteArrayOutputStream()
            out.write(byteArrayOf(0x49, 0x49, 0x2A, 0x00))       // 小端 TIFF 头
            out.write(ints(8))
            out.write(shorts(ifd0Count))
            entry(out, 0x010F, 2, make.size, makeAt)
            entry(out, 0x0110, 2, model.size, modelAt)
            entry(out, 0x0112, 3, 1, 1)                          // 方向：正常
            entry(out, 0x0132, 2, 20, dateAt)
            entry(out, 0x8769, 4, 1, exifIfdStart)               // Exif 子表位置
            out.write(ints(0))

            out.write(shorts(exifCount))
            entry(out, 0x9000, 7, 4, 0x32333230)                 // "0232"（小端存放）
            entry(out, 0x9003, 2, 20, originalAt)
            entry(out, 0x9004, 2, 20, digitizedAt)
            entry(out, 0xA001, 3, 1, 1)                          // sRGB
            entry(out, 0xA002, 4, 1, width)
            entry(out, 0xA003, 4, 1, height)
            entry(out, 0x9286, 7, comment.size, commentAt)       // OPPO 的暗号
            out.write(ints(0))

            ifd0Data.forEach { out.write(it) }
            return "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + out.toByteArray()
        }

        private fun entry(out: java.io.ByteArrayOutputStream, tag: Int, type: Int, count: Int, value: Int) {
            out.write(shorts(tag))
            out.write(shorts(type))
            out.write(ints(count))
            out.write(ints(value))
        }

        private fun shorts(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
        private fun ints(v: Int) = byteArrayOf(
            (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte(),
        )
    }
}