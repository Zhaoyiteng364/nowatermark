# 抖音无水印下载（NoWatermark）

简体中文 | [English](README_EN.md)

一个只有一页的 Android 小工具：**粘贴抖音分享链接 → 解析出无水印直链 → 选择画质 → 下载进相册**。

自用项目，不联网上报、不申请存储权限、不依赖任何第三方付费接口。

## 下载

到 [Releases](https://github.com/Zhaoyiteng364/nowatermark/releases) 页面取最新的 `app-debug.apk`（Android 10 及以上）。
这是用默认调试密钥签名的 debug 包，可以直接安装；也可以按下面的命令自行编译。

## 功能

- 粘贴分享文本或链接（`v.douyin.com` 短链、`www.douyin.com/video/{id}` 长链、纯作品 ID 都行）
- 自动带出作品标题与作者
- 多档画质可选：`原画` / `1080P` / `720P` / `540P`，每档标注真实分辨率与文件体积
- 下载写入相册 `Movies/NoWatermark/`，走 `MediaStore`，不需要 `WRITE_EXTERNAL_STORAGE` 权限
- 保留最近 10 条下载记录（只存元数据，不存文件）
- 显示下载进度

<img src="docs/screenshot.png" width="320" alt="主界面" />

## 实现原理

抖音网页版的接口要靠 `a_bogus` / `X-Bogus` 签名，签名由页面里的 JS 现场算出来，App 自己造不出来。所以这里不在原生层硬算签名，而是让一个真实的 `WebView` 去跑抖音自己的页面，再从页面里把需要的东西取回来：

1. 打开抖音开放平台的嵌入播放页 `open.douyin.com/player/video?vid={作品ID}`。这个页面不需要登录、不弹滑块，`<video>` 上挂着一条干净的 CDN 直链（无水印）。
2. 该页面自己会去请求 `aweme/v1/web/aweme/detail`，返回体里带着全部码率的 `bit_rate[]`（含每档的 `play_addr`）。在 `shouldInterceptRequest` 里把这次请求抄一遍，读到响应体后连同原始响应头（尤其是 CORS 头）一起回给页面，页面照常运行，同时我们拿到了多档画质。
3. 用 OkHttp 按档位下载到 `cacheDir`，再通过 `MediaStore` 落进相册。

关键点：
- 回给 WebView 的响应必须带上原始 `Access-Control-Allow-Origin` 等头，否则跨域请求会被浏览器拦掉，页面拿不到数据、视频也就播不出来。
- 下载抖音自家 CDN 要带 `Referer: https://www.douyin.com/`，给别家带反而会被防盗链 403。
- `adapt_*` 这类自适应档位标称尺寸不可靠，已过滤；`原画`取所有档位里体积最大的一条。

## 构建

```bash
# 需要 JDK 17+，Android SDK（compileSdk 37）
./gradlew :app:assembleDebug
```

`minSdk 29`、`compileSdk / targetSdk 37`，Kotlin + Jetpack Compose + OkHttp。

## 目录

```
app/src/main/java/com/example/nowatermark/
├── MainActivity.kt
├── data/
│   ├── Http.kt            # OkHttpClient 单例 + UA
│   ├── DouyinParser.kt    # 从分享文本里取 aweme_id（短链跟一次 301）
│   ├── VideoDownloader.kt # 下载 + 写相册
│   └── HistoryStore.kt    # 最近 10 条记录
└── ui/
    ├── HomeScreen.kt      # 单页 UI
    └── DouyinWebGrabber.kt# WebView 取直链 / 多档画质
```

## 免责声明

本项目仅供个人学习与技术研究使用。所有视频、图片的版权归原作者及抖音平台所有，下载内容请勿用于商业用途或二次传播。使用者应自行承担因使用本工具产生的一切后果。
