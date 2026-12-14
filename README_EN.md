# NoWatermark — Douyin (TikTok CN) watermark-free downloader

English | [简体中文](README.md)

A single-screen Android utility: **paste a Douyin share link → resolve a watermark-free CDN URL → pick a quality → save to your gallery**.

A personal-use project. No telemetry, no storage permission required, no paid third-party parsing API.

## Features

- Paste share text or a link (`v.douyin.com` short link, `www.douyin.com/video/{id}`, `/note/{id}`, or a bare video ID)
- Automatically fills in the video title and author
- **Videos**: multiple quality options — `Original` / `1080P` / `720P` / `540P`, each labelled with its real resolution and file size
- **Image posts / galleries**: saves every original image in one go, with a 3-thumbnail preview and a per-image "x of N" progress line
- **Live photos**: images that carry a `video` field get packaged with their short clip so the gallery can play
  it on tap — vivo/iQOO get the system's own paired `jpg` + same-name `mp4`, everything else gets a single-file
  Google **Motion Photo**
- Saves to the gallery under `Movies/NoWatermark` (videos) and `Pictures/NoWatermark` (images) via `MediaStore`, so `WRITE_EXTERNAL_STORAGE` is not needed
- **Recent downloads**: each row is tagged with its type (`Video` / `Gallery` / `Live photo`); tapping a row
  re-parses its original link so it can be fetched again, and every row has a Delete action plus a Clear-all
  button. Keeps the last 10 records (metadata only, no files)
- Shows download progress; a failed image is retried up to three times and does not abort the rest of the batch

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

Image posts use the same pipeline; the player page just has no `<video>`, and the data lives in
`aweme_detail.images[]`:

- Each image carries two URL lists: `url_list` holds the clean originals, while `download_url_list`
  holds the watermarked variant with a baked-in "Douyin ID: xxx" badge — so only `url_list` is used,
  preferring the jpeg copy when both webp and jpeg are offered.
- Live photos expose a short clip in the same item's `video` field. Its location varies, so the parser tries
  `video.play_addr`, `video.url_list`, then the largest entry of `video.bit_rate[]`; the verified result is a
  720×960, ~2 second mp4 without any watermark.
- The screen switches to a three-thumbnail preview plus "Save all N images", writing one file per image
  into `Pictures/NoWatermark` as `douyin_author_01_videoId.jpg`.

Live photos then take one of two routes, chosen by device:

**vivo / iQOO** recognise a live photo as a `jpg` plus an `mp4` with the same name in the same folder, linked by
an identical `live_photo` value in MediaStore, with a camera-private trailer (`streaminfo` … `cameralbum!` + id)
after the JPEG. On those devices the 566-byte trailer template is re-attached with a freshly generated id, the
clip is written next to the still under the same name, and both MediaStore rows are stamped with that id
(verified on a real vivo X100 running OriginOS: the gallery shows it as a motion photo and plays on press).

**Everything else** becomes a **Motion Photo** (Google's still-plus-motion spec, Android's answer to Live Photo):

- The JPEG gets an APP1 segment right after its SOI marker, holding XMP that declares
  `GCamera:MotionPhoto="1"` plus a `Container:Directory` with two items (the primary `image/jpeg` and a
  `video/mp4` item whose byte length is written out). The complete mp4 is then appended after the JPEG data.
- The result is one `.jpg`: galleries show it as a normal photo, and tapping "Motion" (or long-pressing)
  plays the 1–3 second clip. Google Photos shows it with a **Motion** button (verified on an emulator).
- The same XMP packet also carries vendor-private namespaces, so one file satisfies several galleries at once:
  OPPO/OnePlus/realme (ColorOS) read `OpCamera` (`http://ns.oplus.com/photos/1.0/camera/`) fields
  `OLivePhotoVersion="2"`, `VideoLength` and `MotionPhotoPrimaryPresentationTimestampUs`; Xiaomi (HyperOS)
  reads the legacy `MicroVideo` / `MicroVideoOffset` pair; Google relies on `GCamera:MotionPhoto` plus
  `Container:Directory`.
- The still must be a JPEG, since the XMP declares the primary item's MIME type. When Douyin only offers a
  webp still, the app falls back to "image + separate mp4" (clip goes to `Movies/NoWatermark`) instead of
  losing the clip.
- Image and clip are both downloaded first: the video length inside the XMP is fixed, so the package cannot
  be streamed while downloading.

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
