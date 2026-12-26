#!/bin/bash
# Publishes the APKs in the apk folder. Usage: ./release.sh <version> "<what is new>"
set -e
cd "$(dirname "$0")"; V="$1"; NOTES="$2"; REPO=redone310413/VideoDownloader
[ -n "$V" ] && [ -n "$NOTES" ] || { echo "usage: ./release.sh <version> \"<what is new>\""; exit 1; }
case "$NOTES" in *[\"\\]*) echo "no quotes or backslashes in the notes, please"; exit 1;; esac
grep -q "\"$V\"" app/build.gradle.kts || { echo "versionName is not $V"; exit 1; }
asset() { echo "{\"name\":\"$1\",\"size\":$(stat -c %s "apk/$1"),\"digest\":\"sha256:$(sha256sum "apk/$1" | cut -d' ' -f1)\",\"browser_download_url\":\"https://github.com/$REPO/releases/download/v$V/$1\"}"; }
echo "{\"tag_name\":\"v$V\",\"body\":\"$NOTES\",\"assets\":[$(asset VideoDownloader-arm64.apk),$(asset VideoDownloader-older-phones.apk)]}" > apk/update.json
gh release create "v$V" apk/VideoDownloader-arm64.apk apk/VideoDownloader-older-phones.apk apk/update.json --repo $REPO --title "Video Downloader $V" --notes "$NOTES"
