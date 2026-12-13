# NoWatermark — Douyin (TikTok CN) watermark-free downloader

English | [简体中文](README.md)

A single-screen Android utility: **paste a Douyin share link → resolve a watermark-free CDN URL → pick a quality → save to your gallery**.

A personal-use project. No telemetry, no storage permission required, no paid third-party parsing API.

## Features

- Paste share text or a link (`v.douyin.com` short link, `www.douyin.com/video/{id}`, or a bare video ID)
- Automatically fills in the video title and author
- Multiple quality options: `Original` / `1080P` / `720P` / `540P`, each labelled with its real resolution and file size
- Saves to the gallery under `Movies/NoWatermark/` via `MediaStore`, so `WRITE_EXTERNAL_STORAGE` is not needed
- Keeps the last 10 download records (metadata only, no files)
- Shows download progress

<img src="docs/screenshot.png" width="320" alt="Main screen" />

## Download

Grab the latest APK from the [Releases](https://github.com/Zhaoyiteng364/nowatermark/releases) page
(`app-debug.apk`, Android 10+). It is a debug build signed with the default debug key — install it directly,
or build it yourself with the command below.

## How it works

Douyin's web API requires `a_bogus` / `X-Bogus` signatures, which are computed on the fly by the page's own
JavaScript; the app cannot reproduce them. So instead of signing requests in native code, this app lets a real
`WebView` run Douyin's own page and reads back what the page already fetched:

1. Open Douyin's embeddable player page `open.douyin.com/player/video?vid={videoId}`. It needs no login, shows no
   captcha, and its `<video>` element carries a clean CDN URL (no watermark).
2. That page requests `aweme/v1/web/aweme/detail` itself, and the response contains the full `bit_rate[]` array
   (each entry has its own `play_addr`). In `shouldInterceptRequest` the app mirrors that request once, reads the
   response body, and hands it back to the page together with the original response headers (the CORS headers
   especially), so the page keeps working while the app also gets every quality tier.
3. OkHttp downloads the selected tier into `cacheDir`, then `MediaStore` publishes it to the gallery.

Key details:

- The response returned to the WebView must keep the original `Access-Control-Allow-Origin` and friends, otherwise
  the cross-origin request is blocked, the page gets no data, and the player stays blank.
- Downloading from Douyin's own CDN requires `Referer: https://www.douyin.com/`; sending it to other hosts can
  trigger a 403.
- `adapt_*` adaptive tiers report unreliable nominal sizes and are filtered out; `Original` is simply the largest
  tier by file size.

## Build

```bash
# Requires JDK 17+ and the Android SDK (compileSdk 37)
./gradlew :app:assembleDebug
```

`minSdk 29`, `compileSdk / targetSdk 37`, built with Kotlin + Jetpack Compose + OkHttp.

## Project layout

```
app/src/main/java/com/example/nowatermark/
├── MainActivity.kt
├── data/
│   ├── Http.kt            # OkHttpClient singleton + UA
│   ├── DouyinParser.kt    # extracts aweme_id from share text (follows one 301)
│   ├── VideoDownloader.kt # download + publish to gallery
│   └── HistoryStore.kt    # last 10 records
└── ui/
    ├── HomeScreen.kt      # single-screen UI
    └── DouyinWebGrabber.kt# WebView grabber: direct URL / quality tiers
```

## Disclaimer

This project is for personal learning and technical research only. All videos and images remain the property of
their original authors and the Douyin platform. Do not use downloaded content commercially or redistribute it.
You are solely responsible for any consequences of using this tool.
