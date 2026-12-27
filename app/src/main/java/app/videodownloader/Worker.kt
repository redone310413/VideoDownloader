package app.videodownloader

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.concurrent.thread

/**
 * One yt-dlp process that stays loaded for a while, so that the next link skips the slow
 * start of Python. It ends by itself when idle, or when the app is closed.
 */
object Worker {
    /** The process ended without an answer; the ordinary way still works. */
    class Lost : IOException("engine helper ended")

    private var p: Process? = null
    @Volatile private var stopped = false
     private var asking = false

    @Synchronized
    fun start(c: Context) {
        if (alive()) return
        val idle = if ((c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice) "60" else "180"
        val n = Python.start(c, Python.script(c, R.raw.worker, "worker.py"), Python.ytdlp(c).path, idle)
        // Read what it logs, otherwise it would block once the pipe is full.
        thread(isDaemon = true) { try { n.errorStream.bufferedReader().forEachLine { Log.d("VideoDownloader", it.take(300)) } } catch (_: IOException) {} }
        p = n
    }

    private fun alive() = try { p?.exitValue(); false } catch (_: IllegalThreadStateException) { true }

    /** Sends yt-dlp options (the link last) and waits for the answer. */
    fun ask(c: Context, args: List<String>): String {
        stopped = false; asking = true
        try { return answer(c, args) } finally { asking = false }
    }

    private fun answer(c: Context, args: List<String>): String {
        start(c)
        val n = synchronized(this) { p } ?: throw Lost()
        val line = try {
            n.outputStream.run { write((JSONArray(args).toString() + "\n").toByteArray()); flush() }
            n.inputStream.bufferedReader().readLine()
        } catch (_: IOException) { null }
        if (line == null) { if (stopped) throw Stopped(); stop(); throw Lost() }
        val o = JSONObject(line)
        Log.i("VideoDownloader", "engine start ${o.optInt("ready")} ms, reading ${o.optInt("took")} ms")
        if (o.has("error")) throw EngineError(o.getString("error"))
        return o.getJSONObject("info").toString()
    }

    /** The phone is short of memory. */
    fun trim() { if (!asking) stop() }

    @Synchronized
    fun stop() { if (p != null) Log.i("VideoDownloader", "engine helper closed"); stopped = true; p?.destroy(); p = null }
}
