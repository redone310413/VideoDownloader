package app.videodownloader

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/** yt-dlp gave a reason why it could not read the link. */
class EngineError(m: String) : Exception(m)
class Stopped : Exception("stopped")

/** The Python that comes with the app, and the yt-dlp file it runs. */
object Python {
    private fun dir(c: Context) = File(c.noBackupFilesDir, "engine")
    fun ytdlp(c: Context) = File(dir(c), "yt-dlp")
    @Volatile private var running: Process? = null
    @Volatile private var stopped = false

    /**
     * Python must be unpacked to run. It is read straight from the APK: a name without "lib"
     * in front keeps Android from unpacking a second copy of its own. True if set up just now.
     */
    @Synchronized
    fun setUp(c: Context, onSlow: () -> Unit = {}): Boolean = ZipFile(c.applicationInfo.sourceDir).use { z ->
        val e = z.entries().asSequence().first { it.name.endsWith("/python.zip.so") }
        val home = File(dir(c), "python")
        val done = File(home, "ready")
        val fresh = !done.exists() || done.readText() != "${e.crc}"
        if (fresh) {
            onSlow()
            val t = System.nanoTime()
            val tmp = File(dir(c), "unpacking")
            tmp.deleteRecursively()
            unpack(z.getInputStream(e), tmp)
            File(tmp, "ready").writeText("${e.crc}")
            // Compiled for exactly this Python, so take the yt-dlp that belongs to it.
            original(c)
            home.deleteRecursively()
            if (!tmp.renameTo(home)) throw IOException("Could not set up the engine")
            File(c.noBackupFilesDir, "youtubedl-android").deleteRecursively() // versions before 0.4.3
            Log.i("VideoDownloader", "engine set up in ${(System.nanoTime() - t) / 1_000_000} ms")
        } else if (!ytdlp(c).exists()) original(c)
        fresh
    }

    fun unpack(from: InputStream, to: File) = ZipInputStream(from.buffered(65536)).use { z ->
        while (true) {
            val i = z.nextEntry ?: break
            val f = File(to, i.name)
            if (!f.canonicalPath.startsWith(to.canonicalPath + File.separator)) throw IOException("Bad file name")
            f.parentFile!!.mkdirs()
            f.outputStream().use { z.copyTo(it, 65536) }
        }
    }

    /** Puts back the yt-dlp that came with the app. */
    fun original(c: Context) {
        val tmp = File(dir(c), "yt-dlp.tmp").apply { parentFile!!.mkdirs() }
        c.resources.openRawResource(R.raw.ytdlp).use { i -> tmp.outputStream().use { i.copyTo(it, 65536) } }
        if (!tmp.renameTo(ytdlp(c))) throw IOException("Could not set up the engine")
    }

    fun script(c: Context, id: Int, name: String): String = File(c.noBackupFilesDir, name).also { f ->
        f.writeBytes(c.resources.openRawResource(id).use { it.readBytes() })
    }.path

    fun start(c: Context, vararg args: String): Process {
        val bin = c.applicationInfo.nativeLibraryDir
        val home = File(dir(c), "python/usr").path
        val b = ProcessBuilder(listOf("$bin/libpython.so") + args)
        b.environment().run {
            put("LD_LIBRARY_PATH", "$home/lib"); put("SSL_CERT_FILE", "$home/etc/tls/cert.pem"); put("PYTHONDONTWRITEBYTECODE", "1")
            put("PATH", System.getenv("PATH") + ":" + bin); put("PYTHONHOME", home); put("HOME", home); put("TMPDIR", c.cacheDir.path)
        }
        return b.start()
    }

    /** Runs to the end and returns what it printed. */
    fun run(c: Context, vararg args: String): String {
        stopped = false
        val p = start(c, *args)
        running = p
        val err = StringBuffer()
        val t = thread(isDaemon = true) { try { p.errorStream.bufferedReader().forEachLine { if (err.length < 20_000) err.append(it).append('\n') } } catch (_: IOException) {} }
        try {
            val out = try { p.inputStream.use { it.readBytes().decodeToString() } } catch (e: IOException) { throw if (stopped) Stopped() else e }
            val code = p.waitFor()
            t.join(2000)
            if (stopped) throw Stopped()
            if (code != 0) throw EngineError(err.toString().ifBlank { "The engine ended with code $code" })
            return out
        } finally { p.destroy(); running = null }
    }

    fun stop() { stopped = true; running?.destroy() }

    /** The fingerprint of the official file that this yt-dlp was made from. */
    fun fingerprint(f: File): String? = try { ZipFile(f).use { it.comment } } catch (_: IOException) { null }

    /** The line of the official list that belongs to the file "yt-dlp". */
    fun expected(list: String) = Regex("^([0-9a-f]{64}) [ *]yt-dlp\\r?$", RegexOption.MULTILINE).find(list)?.groupValues?.get(1)

    private fun <T> get(c: Context, name: String, use: (InputStream) -> T): T {
        val con = (URL(c.getString(R.string.engine_url) + name).openConnection() as HttpURLConnection).apply { connectTimeout = 15000; readTimeout = 20000 }
        try { return con.inputStream.use(use) } finally { con.disconnect() }
    }

    /** Installs the newest yt-dlp if it is official and works on this phone. False: already up to date. */
    fun update(c: Context): Boolean {
        val want = get(c, "SHA2-256SUMS") { expected(it.readBytes().decodeToString()) } ?: throw IOException("No engine found to update to")
        if (want == fingerprint(ytdlp(c))) return false
        val f = File(c.cacheDir, "yt-dlp.new")
        try {
            val d = MessageDigest.getInstance("SHA-256")
            get(c, "yt-dlp") { i -> f.outputStream().use { o -> val b = ByteArray(65536); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n); o.write(b, 0, n) } } }
            if (d.digest().joinToString("") { "%02x".format(it) } != want) throw IOException("The engine update arrived damaged")
            replace(c, f)
        } finally { f.delete() }
        return true
    }

    /** Packs [official], tries it, and only then uses it instead of the present one. */
    fun replace(c: Context, official: File) {
        val new = File(dir(c), "yt-dlp.new")
        try {
            val t = System.nanoTime()
            val said = run(c, script(c, R.raw.pack, "pack.py"), official.path, new.path)
            if (!said.contains("works ")) throw IOException("The new engine does not work on this phone")
            if (!new.renameTo(ytdlp(c))) throw IOException("Could not replace the engine")
            Log.i("VideoDownloader", "engine updated in ${(System.nanoTime() - t) / 1_000_000} ms: ${said.trim()}")
        } finally { new.delete() }
    }
}
