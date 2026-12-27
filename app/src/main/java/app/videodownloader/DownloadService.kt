package app.videodownloader

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private class NoWifi : IOException("Waiting for Wi-Fi")

/** Runs downloads while the app is in the background: two at a time, the rest wait. */
class DownloadService : Service() {
    private class Job(val title: String, val link: String, val label: String, val isVideo: Boolean, var option: Option?, val resume: Resume) {
        val cancelled = AtomicBoolean() // stops the work; with [pause] the saved part is kept
        @Volatile var pause = false
    }

    companion object {
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val CANCEL = "cancel"
        private val jobs = ConcurrentHashMap<Long, Job>()

        fun start(c: Context, title: String, link: String, o: Option) {
            val id = Store.add(title, link, o.isVideo, o.label)
            launch(c, id, Job(title, link, o.label, o.isVideo, o, Resume()))
        }

        fun resume(c: Context, i: Item) {
            if (jobs.containsKey(i.id)) return
            Store.running(i.id)
            launch(c, i.id, Job(i.title, i.link, i.quality, i.isVideo, null, Resume.from(i.resume)))
        }

        private fun launch(c: Context, id: Long, job: Job) {
            jobs[id] = job
            Store.report(id, Progress(0, "Waiting…"))
            val i = Intent(c, DownloadService::class.java).putExtra("id", id)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }

        fun cancel(id: Long) { jobs[id]?.run { pause = false; cancelled.set(true) } }

        fun pause(id: Long) { jobs[id]?.run { pause = true; cancelled.set(true) } }

        /** Deletes a paused download together with its partial file. */
        fun discard(c: Context, i: Item) {
            Resume.from(i.resume).file?.let { f -> if (Saver.exists(c, f)) Saver(c, i.title, "mp4", i.isVideo, f).discard() }
            Notes.clear(c, i.id)
            Store.remove(i.id)
        }
    }

    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var lock: PowerManager.WakeLock

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        lock = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vd:download")
        lock.setReferenceCounted(false)
        // Leftovers from interrupted downloads, except those that can continue.
        val keep = Store.unfinished().mapNotNull { Resume.from(it.resume).file }.toSet()
        workDir().listFiles()?.forEach { if (Uri.fromFile(it).toString() !in keep) it.delete() }
    }

    private fun workDir() = File(cacheDir, "work").apply { mkdirs() }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val n = Notes.summary(this)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, n)
        val id = i?.getLongExtra("id", -1) ?: -1
        val job = jobs[id]
        when (i?.action) { // buttons on the notifications
            PAUSE -> pause(id)
            CANCEL -> if (job != null) cancel(id) else Store.unfinished().firstOrNull { it.id == id }?.let { discard(this, it) }
            RESUME -> if (job == null) Store.unfinished().firstOrNull { it.id == id }?.let { resume(this, it) }
        }
        if (job != null && i?.action == null) {
            lock.acquire(6 * 3600_000L)
            pool.execute {
                try { run(id, job) } finally {
                    jobs.remove(id)
                    main.post { if (jobs.isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
                }
            }
        } else if (jobs.isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        return START_NOT_STICKY
    }

    override fun onDestroy() { if (lock.isHeld) lock.release(); pool.shutdown() }

    private fun run(id: Long, job: Job) {
        val r = job.resume
        val prefs = Prefs(this)
        var keep = false
        var noWifi = false
        val v = File(workDir(), "$id.v")
        val a = File(workDir(), "$id.a")
        var saver: Saver? = null
        try {
            if (job.cancelled.get()) throw Cancelled()
            if (prefs.mustWaitForWifi()) throw NoWifi()
            // Links expire after a few hours, so a resumed download gets fresh ones.
            fun pick(m: Media) = m.options.firstOrNull { it.isVideo == job.isVideo && it.label == job.label }
                ?: m.options.firstOrNull { !job.isVideo && job.label.startsWith("MP3") && it.ext == "mp3" } // chosen in an older version
            fun fresh(thorough: Boolean): Option {
                val m = Engine.read(applicationContext, job.link, thorough) {
                    // The quality is already chosen; only the temporary link is replaced.
                    show(id, job, Store.progress[id]?.permille ?: 0, "Refreshing link…")
                }
                return pick(m) ?: throw IOException("This quality is no longer available")
            }
            val o = job.option ?: Engine.remembered(job.link)?.let { pick(it) } ?: fresh(false)
            if (job.cancelled.get()) throw Cancelled()
            r.file?.let { if (!Saver.exists(this, it)) r.clear() }
            if (workDir().usableSpace < (o.bytes - r.saved()).coerceAtLeast(0) * 11 / 10 + (50L shl 20)) throw IOException("Not enough free storage")
            val before = r.saved()
            val got = AtomicLong(before)
            var checkpoint = SystemClock.elapsedRealtime()
            val expected = maxOf(1L, (o.video?.size ?: 0) + (o.audio?.size ?: 0))
            val started = SystemClock.elapsedRealtime()
            val shown = AtomicLong()
            val pace = Pace()
            pace.speed(started, before)
            val onBytes = { n: Long ->
                val total = got.addAndGet(n)
                val now = SystemClock.elapsedRealtime()
                val prev = shown.get()
                if (now - prev > 500 && shown.compareAndSet(prev, now)) {
                    if (now - checkpoint > 4000 && r.file != null) {
                        checkpoint = now
                        Store.checkpoint(id, r)
                        if (prefs.mustWaitForWifi()) { noWifi = true; job.pause = true; job.cancelled.set(true) }
                    }
                    val speed = pace.speed(now, total)
                    val p = (total * 1000 / expected).toInt().coerceIn(0, 999)
                    val done = if (expected > 1) "${p / 10}%" else size(total)
                    val left = if (expected > 1) timeLeft(expected - total, speed) else ""
                    show(id, job, p, listOf(done, if (speed > 0) "${size(speed)}/s" else "", left).filter { it.isNotEmpty() }.joinToString(" · "))
                }
            }
            val dl = Downloader(job.cancelled, prefs.connections)
            var latest = o
            fun renew(n: Int): Option {
                Log.i("VideoDownloader", "link refused, getting a fresh one ($n)")
                latest = fresh(thorough = n > 3)
                return latest
            }
            fun video(d: Disk, at: Long) = dl.fetchRenewing(latest.video!!, d, at, r.video, { renew(it).video ?: throw Changed() }, onBytes)
            fun audio(d: Disk, at: Long) = dl.fetchRenewing(latest.audio!!, d, at, r.audio, { renew(it).audio ?: throw Changed() }, onBytes)
            if (o.mp3Kbps > 0) {
                r.file = Uri.fromFile(a).toString()
                RandomAccessFile(a, "rw").use { audio(Disk(it.channel, it.channel), 0) }
                val s = Saver(this, job.title, o.ext, false).also { saver = it }
                show(id, job, 0, "Converting to MP3…")
                s.stream { out -> MediaTools.toMp3(a, out, o.mp3Kbps, job.cancelled) { p -> show(id, job, p, "Converting to MP3 ${p / 10}%") } }
            } else {
                val s = Saver(this, job.title, o.ext, o.isVideo, r.file).also { saver = it }
                r.file = s.address
                var redo = false
                s.disk { d ->
                    if (o.audio == null) { video(d, 0); return@disk }
                    val vLen = if (o.video != null) video(d, Join.HEAD) else 0L
                    val aLen = audio(d, Join.HEAD + vLen)
                    show(id, job, 1000, "Finishing…")
                    val t = SystemClock.elapsedRealtime()
                    try {
                        Join.finish(d, vLen, aLen)
                        Log.i("VideoDownloader", "joined in ${SystemClock.elapsedRealtime() - t} ms")
                    } catch (e: Join.Unsupported) {
                        // Other sites: pull the parts out and let Android merge them.
                        Log.w("VideoDownloader", "using the slower merge", e)
                        if (vLen > 0) copyOut(d, Join.HEAD, vLen, v)
                        copyOut(d, Join.HEAD + vLen, aLen, a)
                        redo = true
                    }
                }
                if (redo) {
                    s.discard()
                    show(id, job, 1000, "Merging video and audio…")
                    saver = Saver(this, job.title, o.ext, o.isVideo)
                    saver!!.mux { m -> MediaTools.merge(if (o.video != null) v else null, a, m, job.cancelled) }
                }
            }
            val s = saver!!
            val (uri, bytes) = s.commit()
            saver = null
            Store.done(id, uri, bytes)
            Notes.done(this, id, job.title, job.isVideo, uri, "${job.label}, ${size(bytes)}")
        } catch (e: NoWifi) {
            keep = true; Store.paused(id, r, e.message); Notes.paused(this, id, job.title, e.message)
        } catch (e: Cancelled) {
            if (job.pause) {
                val why = if (noWifi) "Waiting for Wi-Fi" else null
                keep = true; Store.paused(id, r, why); Notes.paused(this, id, job.title, why)
            }
            else {
                Notes.clear(this, id)
                Store.remove(id)
                if (saver == null && !r.file.isNullOrEmpty() && Saver.exists(this, r.file!!)) saver = Saver(this, job.title, "mp4", job.isVideo, r.file)
            }
        } catch (e: Throwable) {
            Log.e("VideoDownloader", "download failed", e)
            // Keep what was saved when a retry can help, for example after losing the connection.
            val offline = e is IOException && e !is Changed && e !is Join.Unsupported
            if (r.saved() > 0 && (offline || e is EngineError)) {
                keep = true
                val why = if (offline) "Connection lost" else Engine.explain(e)
                Store.paused(id, r, why)
                Notes.paused(this, id, job.title, why)
            } else {
                val why = if (e is EngineError) Engine.explain(e) else e.message ?: e.javaClass.simpleName
                Store.failed(id, why)
                Notes.failed(this, id, job.title, why)
            }
        } finally {
            if (!keep) { saver?.discard(); a.delete() }
            v.delete()
        }
    }

    private fun copyOut(d: Disk, at: Long, len: Long, to: File) = to.outputStream().use { o ->
        val b = ByteArray(1 shl 20)
        var p = 0L
        while (p < len) { val n = d.read(b, minOf(b.size.toLong(), len - p).toInt(), at + p); if (n <= 0) throw IOException("File ended early"); o.write(b, 0, n); p += n }
    }

    private fun show(id: Long, job: Job, permille: Int, text: String) {
        Store.report(id, Progress(permille, text))
        Notes.progress(this, id, job.title, permille, "${job.label} · $text")
    }
}

fun size(b: Long): String = when {
    b >= 1_000_000_000 -> "%.1f GB".format(b / 1e9)
    b >= 1_000_000 -> "%.1f MB".format(b / 1e6)
    else -> "${b / 1000} KB"
}
