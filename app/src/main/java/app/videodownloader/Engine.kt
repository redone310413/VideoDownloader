package app.videodownloader

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.File

/** Reads links with yt-dlp. Call from a background thread. */
object Engine {
    private const val DAY = 24 * 3600_000L

    // This YouTube client returns every quality without the slow JavaScript puzzle.
    private const val FAST = "youtube:player_client=visionos;player_skip=configs,js;skip=hls,dash,translated_subs"

    private class Hit(val media: Media, val at: Long)
    private val recent = LinkedHashMap<String, Hit>()

    /** A link read in the last 30 minutes opens instantly. */
    fun remembered(link: String): Media? = synchronized(recent) {
        recent[link]?.takeIf { SystemClock.elapsedRealtime() - it.at < 30 * 60_000 }?.media
    }

    @Synchronized
    fun read(c: Context, link: String, thorough: Boolean = false, status: (String) -> Unit): Media {
        val t0 = SystemClock.elapsedRealtime()
        prepare(c, status)
        status("Finding qualities…")
        val youtube = !thorough && Regex("https?://([\\w-]+\\.)*(youtube\\.com|youtu\\.be)/", RegexOption.IGNORE_CASE).containsMatchIn(link)
        val media = try {
            info(c, link, youtube)
        } catch (e: Exception) {
            if (e is InterruptedException || e is Stopped || hopeless(e)) throw e
            Log.w("VideoDownloader", "first attempt failed", e)
            try {
                if (!youtube) throw e
                status("Trying another way…")
                info(c, link, false)
            } catch (e2: Exception) {
                if (e2 is InterruptedException || e2 is Stopped || hopeless(e2)) throw e2
                // Sites change often, so try once more if a newer engine is available.
                status("Updating engine…")
                if (!fetchUpdate(c)) throw e2
                info(c, link, youtube)
            }
        }
        Log.i("VideoDownloader", "link read in ${SystemClock.elapsedRealtime() - t0} ms")
        synchronized(recent) {
            recent[link] = Hit(media, SystemClock.elapsedRealtime())
            if (recent.size > 8) recent.remove(recent.keys.first())
        }
        return media
    }

    /** Errors that a retry cannot fix. */
    private fun hopeless(e: Exception): Boolean {
        val m = e.message.orEmpty()
        return listOf("Unsupported URL", "Private video", "Video unavailable", "has been removed", "Unable to resolve", "No address associated",
            "Failed to resolve", "Network is unreachable").any { m.contains(it, true) }
    }

    /** Python and yt-dlp are in place. True if that happened just now. */
    private fun prepare(c: Context, status: (String) -> Unit) = Python.setUp(c) { status("First-time setup…") }

    private fun info(c: Context, link: String, fast: Boolean): Media {
        val args = mutableListOf("-J", "--ignore-config", "--no-playlist", "--playlist-items", "1", "--no-warnings", "--socket-timeout", "15",
            "--cache-dir", File(c.cacheDir, "engine").path) // remembers solved puzzles
        if (fast) args += listOf("--extractor-args", FAST)
        val js = listOf("--js-runtimes", "quickjs:" + File(c.applicationInfo.nativeLibraryDir, "libqjs.so").path)
        val out = try { Worker.ask(c, args + js + link) } catch (e: Worker.Lost) {
            Log.w("VideoDownloader", "helper unavailable, using the ordinary start", e)
            val all = (args + js + link).toTypedArray()
            try { Python.run(c, Python.ytdlp(c).path, *all) } catch (e2: EngineError) {
                if (e2.message.orEmpty().contains("ERROR:")) throw e2
                // Not a problem with the link: the engine itself is damaged.
                Log.w("VideoDownloader", "engine is damaged, using the original one", e2)
                Python.original(c)
                Python.run(c, Python.ytdlp(c).path, *all)
            }
        }
        return Formats.parse(out, Build.VERSION.SDK_INT)
    }

    fun stop() { Worker.stop(); Python.stop() }

    /** Runs when the app opens, so that the first shared link does not have to wait for setup. */
    @Synchronized
    fun warmUp(c: Context) {
        val p = c.getSharedPreferences("engine", Context.MODE_PRIVATE)
        val fresh = prepare(c) {}
        val now = System.currentTimeMillis()
        if (fresh || now - p.getLong("checked", 0) > 3 * DAY)
            try { fetchUpdate(c, true); p.edit().putLong("checked", now).apply() } catch (e: Exception) { Log.w("VideoDownloader", "update check failed", e) }
        Worker.start(c) // ready before the first link arrives
    }

    /** The old engine stays in use if anything is wrong with the new one. */
    private fun fetchUpdate(c: Context, strict: Boolean = false): Boolean = try {
        Python.update(c).also { if (it) Worker.stop() } // it holds the old version
    } catch (e: Exception) {
        if (strict || e is Stopped) throw e
        Log.w("VideoDownloader", "update failed", e); false
    }

    @Synchronized
    fun update(c: Context): String {
        prepare(c) {}
        return if (fetchUpdate(c, true)) "Engine updated" else "Engine is already up to date"
    }

    fun explain(e: Throwable): String {
        val m = e.message.orEmpty()
        return when {
            m.contains("login", true) || m.contains("sign in", true) || m.contains("private", true) ->
                "This post is private or needs a login."
            m.contains("Unsupported URL", true) -> "This link is not supported."
            m.contains("resolve", true) || m.contains("timed out", true) || m.contains("unreachable", true) ->
                "No connection. Check your internet and try again."
            else -> m.lines().lastOrNull { it.startsWith("ERROR") }?.removePrefix("ERROR:")?.trim()?.take(200)
                ?: m.take(200).ifEmpty { "Something went wrong" }
        }
    }
}
