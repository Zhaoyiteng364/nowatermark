# 抖音无水印下载（NoWatermark）

简体中文 | [English](README_EN.md)

一个只有一页的 Android 小工具：**粘贴抖音分享链接 → 解析出无水印直链 → 选择画质 → 下载进相册**。

自用项目，不联网上报、不申请存储权限、不依赖任何第三方付费接口。

## 下载

到 [Releases](https://github.com/Zhaoyiteng364/nowatermark/releases) 页面取最新的 `app-debug.apk`（Android 10 及以上）。
这是用默认调试密钥签名的 debug 包，可以直接安装；也可以按下面的命令自行编译。

## 功能

- 粘贴分享文本或链接（`v.douyin.com` 短链、`www.douyin.com/video/{id}`、`/note/{id}` 长链、纯作品 ID 都行）
- 自动带出作品标题与作者
- **视频**：多档画质可选，`原画` / `1080P` / `720P` / `540P`，每档标注真实分辨率与文件体积
- **图文 / 图集**：一次保存全部原图，界面给出前 3 张缩略图预览，逐张显示「第 x/N 张」
- **动图（实况图）**：图集里带 `video` 的那几张，会把「原图 + 1–3 秒短视频」合成一张**动态照片**（Motion Photo，安卓版的 Live Photo），只落盘一个 `.jpg`，相册里点一下就能播
- 下载写入相册 `Movies/NoWatermark`（视频）与 `Pictures/NoWatermark`（图片），走 `MediaStore`，不需要 `WRITE_EXTERNAL_STORAGE` 权限
- 保留最近 10 条下载记录（只存元数据，不存文件）
- 显示下载进度；单张图片失败会自动重试三次，剩余失败不影响其他张

<img src="docs/screenshot.png" width="320" alt="主界面" />

## 实现原理

抖音网页版的接口要靠 `a_bogus` / `X-Bogus` 签名，签名由页面里的 JS 现场算出来，App 自己造不出来。所以这里不在原生层硬算签名，而是让一个真实的 `WebView` 去跑抖音自己的页面，再从页面里把需要的东西取回来：

1. 打开抖音开放平台的嵌入播放页 `open.douyin.com/player/video?vid={作品ID}`。这个页面不需要登录、不弹滑块，`<video>` 上挂着一条干净的 CDN 直链（无水印）。
2. 该页面自己会去请求 `aweme/v1/web/aweme/detail`，返回体里带着全部码率的 `bit_rate[]`（含每档的 `play_addr`）。在 `shouldInterceptRequest` 里把这次请求抄一遍，读到响应体后连同原始响应头（尤其是 CORS 头）一起回给页面，页面照常运行，同时我们拿到了多档画质。
3. 用 OkHttp 按档位下载到 `cacheDir`，再通过 `MediaStore` 落进相册。

图集（图文作品）走的是同一条链路，只是页面没有 `<video>`，数据全在 `aweme_detail.images[]` 里：

- 每张图有两个地址列表：`url_list` 是原图，`download_url_list` 是带「抖音号：xxx」角标的水印版，所以只取 `url_list`，并在可选的 webp / jpeg 里优先 jpeg。
- 动图（实况图）在同一项的 `video` 里带一段短视频。字段位置不稳定，这里依次尝试 `video.play_addr`、`video` 自身的 `url_list`、`video.bit_rate[]` 里体积最大那条，实测拿到的是 720×960、约 2 秒、无水印的 mp4。
- 界面换成前 3 张缩略图预览 + 「保存全部 N 张」，逐张写 `Pictures/NoWatermark`，命名 `抖音_作者_01_作品ID.jpg`。

动图走的是 **Motion Photo**（Google 的「动态照片」规范，也就是安卓上的 Live Photo）：

- 合成方式：在 JPEG 的 SOI 之后插一段 APP1 段，里面写 XMP，标注 `GCamera:MotionPhoto="1"` 和 `Container:Directory`（主图 + `video/mp4` 两个 Item，并写明视频字节数），然后把整段 mp4 原样追加到 JPEG 数据末尾。
- 结果就是一个 `.jpg`：相册按普通照片显示，点「动态」/长按就能播那 1–3 秒视频。Android 14 及以上的系统相册、Google 相机会读这个 XMP 标记。
- 前提是原图必须是 JPEG（webp 塞不进 XMP 声明的主图格式）。图集里确实遇到 webp 时，退回成「图片 + 独立 mp4」，视频进 `Movies/NoWatermark`，不会丢数据。
- 落盘前先把图片和视频都下载完整，因为 XMP 里的视频长度是写死的，没法边下边写。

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
