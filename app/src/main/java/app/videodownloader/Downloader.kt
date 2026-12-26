package app.videodownloader

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.min

class Cancelled : IOException("Cancelled")

/** The website stopped accepting this link; a fresh one is needed. */
class Refused(code: Int) : IOException("The website refused the download ($code)")

/** The file on the website is no longer the one that was partly downloaded. */
class Changed : IOException("The video changed on the website")

/**
 * IDM-style downloader: the file is cut into chunks and several connections fetch
 * them at once. A fast connection simply takes more chunks than a slow one.
 */
class Downloader(private val cancelled: AtomicBoolean, private val connections: Int = 6, private val chunk: Long = 4L shl 20) {

    /**
     * Like [fetch], but when the website refuses the link partway (YouTube does this to about one
     * link in three), asks [renew] for a fresh one and continues from the same place.
     */
    fun fetchRenewing(first: Stream, out: Disk, base: Long, part: Part, renew: (Int) -> Stream, onBytes: (Long) -> Unit): Long {
        var s = first
        var renewed = 0
        while (true) try { return fetch(s, out, base, part, onBytes) } catch (e: Refused) {
            if (++renewed > 8) throw e
            check()
            s = renew(renewed)
        }
    }

    /** Writes the file into [out] starting at [base]; returns its length. */
    fun fetch(s: Stream, out: Disk, base: Long, part: Part = Part(), onBytes: (Long) -> Unit): Long {
        val total = probe(s)
        if (total <= 0) { part.clear(); return single(s, out, base, onBytes) }
        if (part.total > 0 && part.total != total) throw Changed()
        part.total = total
        val queue = ConcurrentLinkedQueue<Long>()
        for (at in 0 until total step chunk) if ((part.reached[at] ?: at) < min(at + chunk, total)) queue.add(at)
        val failure = AtomicReference<Throwable>()
        val count = min(connections, queue.size)
        val alive = AtomicInteger(count)
        (1..count).map {
            thread(name = "dl-$it") {
                try {
                    val buf = ByteArray(256 * 1024)
                    while (failure.get() == null) {
                        val start = queue.poll() ?: break
                        try {
                            part(s, out, base, start, min(start + chunk, total), buf, failure, part.reached, onBytes)
                        } catch (e: IOException) {
                            // One bad connection must not stop the download: the others take over its piece.
                            queue.add(start)
                            if (e is Cancelled || e is Refused || alive.decrementAndGet() == 0) throw e
                            return@thread
                        }
                    }
                } catch (e: Throwable) { failure.compareAndSet(null, e) }
            }
        }.forEach { it.join() }
        failure.get()?.let { throw it }
        if (queue.isNotEmpty()) throw IOException("Connection lost")
        return total
    }

    /** Fetches [start, end); after a network error it carries on from the last byte received. */
    private fun part(s: Stream, out: Disk, base: Long, start: Long, end: Long, buf: ByteArray,
                     failure: AtomicReference<Throwable>, reached: MutableMap<Long, Long>, onBytes: (Long) -> Unit) {
        var pos = reached[start] ?: start
        var tries = 0
        while (pos < end) {
            check(failure)
            var c: HttpURLConnection? = null
            try {
                c = open(s, "bytes=$pos-${end - 1}")
                if (c.responseCode == 403 || c.responseCode == 410) throw Refused(c.responseCode)
                if (c.responseCode != 206) throw IOException("Server answered ${c.responseCode}")
                c.inputStream.use { input ->
                    while (pos < end) {
                        // Fill the buffer before writing: many small writes are slow on phones.
                        val want = min(buf.size.toLong(), end - pos).toInt()
                        var have = 0
                        var broken: IOException? = null
                        while (have < want) {
                            check(failure)
                            val n = try { input.read(buf, have, want - have) } catch (e: IOException) { broken = e; -1 }
                            if (n < 0) { if (broken == null) broken = IOException("Connection closed early"); break }
                            have += n
                            onBytes(n.toLong())
                        }
                        if (have > 0) { out.write(buf, have, base + pos); pos += have; reached[start] = pos; tries = 0 }
                        broken?.let { throw it }
                    }
                }
            } catch (e: Cancelled) { throw e
            } catch (e: IOException) {
                c?.disconnect()
                if (e is Refused && tries >= 1) throw e
                System.err.println("VideoDownloader: retry ${tries + 1} at $pos: $e")
                if (++tries > 8) throw e
                repeat(min(tries, 5) * 5) { check(failure); Thread.sleep(200) } // 1 to 5 seconds, still quick to pause
            }
        }
    }

    private fun check(failure: AtomicReference<Throwable>? = null) {
        if (cancelled.get() || failure?.get() != null) throw Cancelled()
    }

    /** Full size if the server supports partial downloads, otherwise -1. */
    private fun probe(s: Stream): Long {
        var last: IOException? = null
        repeat(3) {
            check()
            try {
                val c = open(s, "bytes=0-0")
                val code = c.responseCode
                if (code == 206) {
                    c.inputStream.use { it.read() }
                    return c.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1
                }
                c.disconnect()
                if (code == 200) return -1
                if (code == 403 || code == 410) throw Refused(code)
                last = IOException("Server answered $code")
            } catch (e: Refused) { throw e } catch (e: IOException) { last = e }
            Thread.sleep(500)
        }
        throw last!!
    }

    private fun single(s: Stream, out: Disk, base: Long, onBytes: (Long) -> Unit): Long {
        val c = open(s, null)
        if (c.responseCode == 403 || c.responseCode == 410) throw Refused(c.responseCode)
        if (c.responseCode != 200) throw IOException("Server answered ${c.responseCode}")
        val expected = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1
        var got = 0L
        try {
            c.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    check()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, n, base + got); got += n; onBytes(n.toLong())
                }
            }
        } finally { c.disconnect() }
        if (expected >= 0 && got != expected) throw IOException("Download was cut short")
        return got
    }

    private fun open(s: Stream, range: String?): HttpURLConnection {
        val c = URL(s.url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        s.headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.setRequestProperty("Accept-Encoding", "identity")
        if (range != null) c.setRequestProperty("Range", range)
        return c
    }
}
