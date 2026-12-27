# Prebuilt parts

- `build.sh` makes `libmp3.so` (LAME and FAAD2).
- `engine.py` makes the small Python (`jniLibs/<abi>/python.zip.so`) and yt-dlp (`res/raw/ytdlp`). It needs Python 3.12, the same version as on the phone, because compiled code only works in the version that made it.

Why it looks like this:

- `python.zip.so` has no `lib` in front of its name on purpose: Android then leaves it inside the APK, and the app unpacks it once. With `libpython.zip.so` a second copy of 12 MB stayed on the phone.
- The files inside it are not compressed, because the APK compresses it as a whole.
- `res/raw/pack.py` packs yt-dlp both here and on the phone, so engine updates stay as small as the bundled engine.
- Python 3.12 reads every module in a zip twice; `res/raw/worker.py` avoids that. Without it, starting takes about 0.3 s longer.
