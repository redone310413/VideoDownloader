# Video Downloader

A small Android app that saves videos and music from a shared link, made for low-budget phones. Android 7 or newer.

- Share a YouTube, Facebook, Instagram, TikTok or other link to the app, pick a quality (up to 4K) or an audio format (the original M4A, or an MP3 that matches it), and it downloads.
- Parallel connections, pause and resume, and automatic joining of video and sound.
- Built-in history with multiple selection, video player and background audio player.
- Updates itself from the releases on this page. Android asks before installing.

## Install

Download the newest APK from [Releases](../../releases/latest):

- `VideoDownloader-arm64.apk` for most phones
- `VideoDownloader-older-phones.apk` for older 32-bit phones

Only download content you own or have permission to save.

## Build

JDK 17 and the Android SDK (platform 36) are needed.

    ./gradlew testReleaseUnitTest assembleRelease

`app/src/main/jniLibs/*/libmp3.so` is built by `native/build.sh` from `native/`, LAME 3.100 and FAAD2 2.11.4.
The engine (`python.zip.so` and `res/raw/ytdlp`) is made by `native/engine.py` from the `.aar` of youtubedl-android 0.18.1 and the official yt-dlp file. On the phone, engine updates come from the yt-dlp releases, are checked against the published SHA-256, and are only used if they load.
Release builds use the local Android debug key, so an APK built on another computer cannot update an official one.

To release: raise `versionCode` and `versionName` in `app/build.gradle.kts`, build, copy both APKs to `apk/` under the names above, push, and run `./release.sh <version> "<what is new>"`.

## Licence

GPL-3.0, see [LICENSE](LICENSE). It includes or uses:

- [yt-dlp](https://github.com/yt-dlp/yt-dlp) (Unlicense)
- [youtubedl-android](https://github.com/yausername/youtubedl-android) (GPL-3.0), with Python and QuickJS
- [LAME 3.100](https://lame.sourceforge.io) (LGPL)
- [FAAD2 2.11.4](https://github.com/knik0/faad2) (GPL-2.0 or later). Code from FAAD2 is copyright (c) Nero AG, www.nero.com
