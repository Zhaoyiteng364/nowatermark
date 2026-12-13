package com.example.nowatermark.data

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 全局共享的网络客户端。抖音的页面和 CDN 都会看 User-Agent，
 * 统一伪装成 Android Chrome，省得每处请求各写一遍。
 */
object Http {
    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/126.0.0.0 Mobile Safari/537.36"

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
