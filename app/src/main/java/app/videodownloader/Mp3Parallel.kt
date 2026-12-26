package app.videodownloader

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * MP3 encoding on all processor cores. The sound is cut into pieces of about 5 seconds that
 * overlap slightly. Each piece is encoded separately, and the overlapping frames are dropped,
 * so the frames line up exactly as if one encoder had done everything.
 */
class Mp3Parallel(private val rate: Int, private val ch: Int, private val kbps: Int, private val out: OutputStream,
                  threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
                  private val piece: (OutputStream) -> Mp3Piece = { NativeMp3(rate, ch, kbps, it) }) {
    private companion object { const val UNIT = 1152; const val PRE = 6; const val BODY = 190; const val POST = 4; const val LEN = PRE + BODY + POST }

    private val pool = Executors.newFixedThreadPool(threads)
    private val limit = threads * 2
    private val waiting = ArrayDeque<Future<ByteArray>>()
    private var buf = ShortArray(LEN * UNIT * ch)
    private var n = 0
    private var first = true

    /** [pcm] is interleaved with [stride] channels; only the first two are used. */
    fun write(pcm: ShortArray, frames: Int, stride: Int) {
        for (i in 0 until frames) {
            for (c in 0 until ch) buf[n++] = pcm[i * stride + c]
            if (n == buf.size) {
                val full = buf
                submit(full, n, false)
                val keep = (PRE + POST) * UNIT * ch
                buf = ShortArray(full.size)
                System.arraycopy(full, full.size - keep, buf, 0, keep)
                n = keep
            }
        }
    }

    /** Encodes [total] samples; [read] is called on the worker threads for the stretch each one needs. */
    fun run(total: Long, read: (Long, Int) -> ShortArray, onPiece: (Long) -> Unit) {
        try {
            var at = 0L
            while (true) {
                val s = at
                val last = s + LEN * UNIT >= total
                val skip = if (s == 0L) 0 else PRE
                waiting.add(pool.submit(Callable { val pcm = read(s, LEN * UNIT); encode(pcm, pcm.size / ch, skip, if (last) Int.MAX_VALUE else LEN - POST) }))
                while (waiting.size > limit || waiting.isNotEmpty() && waiting.peek()!!.isDone) take()
                onPiece(s)
                if (last) break
                at += BODY * UNIT
            }
            while (waiting.isNotEmpty()) take()
        } finally { close() }
    }

    fun finish() { try { submit(buf, n, true); while (waiting.isNotEmpty()) take() } finally { close() } }
    fun close() { pool.shutdownNow() }

    private fun submit(pcm: ShortArray, size: Int, last: Boolean) {
        val skip = if (first) 0 else PRE
        first = false
        waiting.add(pool.submit(Callable { encode(pcm, size / ch, skip, if (last) Int.MAX_VALUE else LEN - POST) }))
        while (waiting.size > limit || waiting.isNotEmpty() && waiting.peek()!!.isDone) take()
    }

    private fun take() { out.write(try { waiting.poll()!!.get() } catch (e: ExecutionException) { throw e.cause ?: e }) }

    private fun encode(pcm: ShortArray, frames: Int, from: Int, to: Int): ByteArray {
        val o = ByteArrayOutputStream(kbps * 125 * 6 + 8192)
        val e = piece(o)
        val slice = ShortArray(UNIT * 4 * ch)
        var at = 0
        while (at < frames) {
            val k = minOf(UNIT * 4, frames - at)
            System.arraycopy(pcm, at * ch, slice, 0, k * ch)
            e.write(slice, k)
            at += k
        }
        e.finish()
        val b = o.toByteArray()
        val perUnit = if (rate >= 32000) 1 else 2 // MP3 frames are half as long at low sample rates
        val start = offset(b, 0, from * perUnit)
        val end = if (to == Int.MAX_VALUE) b.size else offset(b, start, (to - from) * perUnit)
        return b.copyOfRange(start, end)
    }

    /** Steps over [count] MP3 frames. */
    private fun offset(b: ByteArray, from: Int, count: Int): Int {
        var p = from
        repeat(count) {
            if (p + 4 > b.size) return b.size
            check(b[p].toInt() == -1 && b[p + 1].toInt() and 0xE0 == 0xE0) { "Lost track of MP3 frames" }
            val v1 = b[p + 1].toInt() shr 3 and 3 == 3
            val rates = if (v1) intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
                else intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
            val x = b[p + 2].toInt()
            p += (if (v1) 144 else 72) * rates[x shr 4 and 15] * 1000 / rate + (x shr 1 and 1)
        }
        return p
    }
}
