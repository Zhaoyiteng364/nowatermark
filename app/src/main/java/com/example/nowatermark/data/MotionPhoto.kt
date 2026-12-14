package com.example.nowatermark.data

import java.io.File

/**
 * 把静态图 + 短视频打包成「动态照片」（Motion Photo，Google 规范）。
 *
 * 数据结构就是一张正常的 JPEG，末尾直接接上 mp4，JPEG 里多插一段 XMP
 * 说明「后面那段是视频、有多长」。Android 14+ 的相册会认这个标记，
 * 播放时长按照片 + 短视频，和 iPhone 的 Live Photo 在观感上是一回事。
 *
 * 注意：视频是追加在 JPEG 数据之后的，XMP 已经写死了视频字节数，
 * 所以必须先把视频完整下载到本地再合成，不能边下边写。
 */
object MotionPhoto {

    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

    /**
     * 合成动态照片。返回是否成功；失败时调用方可以退回成「图片 + 独立 mp4」。
     */
    fun build(image: File, video: File, out: File): Boolean = runCatching {
        val jpeg = image.readBytes()
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return false
        val mp4 = video.readBytes()
        if (mp4.isEmpty()) return false
        val app1 = app1Segment(xmpPacket(mp4.size.toLong()))
        out.outputStream().use { os ->
            os.write(jpeg, 0, 2)                    // SOI
            os.write(app1)                          // XMP（含视频长度）
            os.write(jpeg, 2, jpeg.size - 2)        // 原 JPEG 其余部分
            os.write(mp4)                           // 视频追加在末尾
        }
        out.length() > 0
    }.getOrDefault(false)

    /** JPEG 里插的 APP1（FFE1 + 长度 + XMP 头 + XMP 包）。 */
    private fun app1Segment(xmp: String): ByteArray {
        val payload = XMP_HEADER.toByteArray(Charsets.UTF_8) + xmp.toByteArray(Charsets.UTF_8)
        val length = payload.size + 2
        var acc = 1
        while (acc * 2 < length) acc *= 2
        val padding = ByteArray(acc * 2 - length)   // APP 段按 2 的幂对齐，兼容性更好
        val bytes = ByteArray(2 + length + padding.size)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xE1.toByte()
        bytes[2] = ((length shr 8) and 0xFF).toByte()
        bytes[3] = (length and 0xFF).toByte()
        payload.copyInto(bytes, 4)
        padding.copyInto(bytes, 4 + payload.size)
        return bytes
    }

    private fun xmpPacket(videoLength: Long): String = """
        |<?xpacket begin="﻿" id="W5M0MpCehiHzreSzNTczkc9d"?>
        |<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="NoWatermark">
        | <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
        |  <rdf:Description rdf:about=""
        |    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
        |    xmlns:VCamera="http://ns.vivo.com/photos/1.0/camera/"
        |    xmlns:OpCamera="http://ns.oplus.com/photos/1.0/camera/"
        |    GCamera:MotionPhoto="1"
        |    GCamera:MotionPhotoVersion="1"
        |    GCamera:MotionPhotoPresentationTimestampUs="0"
        |    GCamera:MicroVideo="1"
        |    GCamera:MicroVideoVersion="1"
        |    GCamera:MicroVideoOffset="$videoLength"
        |    GCamera:MicroVideoPresentationTimestampUs="0"
        |    VCamera:MotionPhoto="1"
        |    VCamera:MotionPhotoVersion="1"
        |    VCamera:MotionPhotoPresentationTimestampUs="0"
        |    OpCamera:MotionPhoto="1"
        |    OpCamera:OLivePhotoVersion="2"
        |    OpCamera:VideoLength="$videoLength"
        |    OpCamera:MotionPhotoPrimaryPresentationTimestampUs="0">
        |   <Container:Directory xmlns:Container="http://ns.google.com/photos/1.0/container/" xmlns:Item="http://ns.google.com/photos/1.0/container/item/">
        |    <rdf:Seq>
        |     <rdf:li rdf:parseType="Resource">
        |      <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/>
        |     </rdf:li>
        |     <rdf:li rdf:parseType="Resource">
        |      <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$videoLength" Item:Padding="0"/>
        |     </rdf:li>
        |    </rdf:Seq>
        |   </Container:Directory>
        |  </rdf:Description>
        | </rdf:RDF>
        |</x:xmpmeta>
        |<?xpacket end="w"?>
    """.trimMargin()
}
