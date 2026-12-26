package app.videodownloader

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Merging and conversion with Android's own media classes, so no FFmpeg is needed. */
object MediaTools {
    private fun openTrack(f: File, type: String): MediaExtractor? {
        val x = MediaExtractor()
        try {
            x.setDataSource(f.path)
            for (i in 0 until x.trackCount) if (x.getTrackFormat(i).getString(MediaFormat.KEY_MIME)!!.startsWith(type)) {
                x.selectTrack(i); return x
            }
        } catch (e: Exception) { x.release(); throw e }
        x.release()
        return null
    }

    fun muxer(path: String?, fd: FileDescriptor?, ext: String): MediaMuxer {
        val format = if (ext == "webm") MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        return if (fd != null && Build.VERSION.SDK_INT >= 26) MediaMuxer(fd, format) else MediaMuxer(path!!, format)
    }

    /** Copies the tracks into one file without re-encoding. [video] null = keep only the sound. */
    fun merge(video: File?, audio: File?, muxer: MediaMuxer, cancelled: AtomicBoolean) {
        val inputs = ArrayList<MediaExtractor>()
        try {
            if (video != null) inputs += openTrack(video, "video/") ?: throw IOException("No picture in this file")
            if (audio != null) inputs += openTrack(audio, "audio/") ?: throw IOException("This video has no sound")
            var size = 4 shl 20
            val tracks = inputs.map { x ->
                val f = x.getTrackFormat(x.sampleTrackIndex.coerceAtLeast(0))
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) size = maxOf(size, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                if (f.containsKey(MediaFormat.KEY_ROTATION)) muxer.setOrientationHint(f.getInteger(MediaFormat.KEY_ROTATION))
                muxer.addTrack(f)
            }
            muxer.start()
            var buf = ByteBuffer.allocateDirect(size)
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (cancelled.get()) throw Cancelled()
                // Always write whichever track is behind, which keeps playback smooth.
                val i = inputs.indices.filter { inputs[it].sampleTime >= 0 }.minByOrNull { inputs[it].sampleTime } ?: break
                val x = inputs[i]
                if (Build.VERSION.SDK_INT >= 28 && x.sampleSize > buf.capacity()) buf = ByteBuffer.allocateDirect(x.sampleSize.toInt())
                buf.clear()
                val n = x.readSampleData(buf, 0)
                if (n < 0) break
                info.set(0, n, x.sampleTime, if (x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(tracks[i], buf, info)
                x.advance()
            }
            muxer.stop()
        } finally {
            inputs.forEach { it.release() }
            muxer.release()
        }
    }

    fun toMp3(src: File, out: OutputStream, kbps: Int, cancelled: AtomicBoolean, onPermille: (Int) -> Unit) {
        val t0 = System.nanoTime()
        val fast = Aac.use(src) { a ->
            Mp3Parallel(a.rate, a.channels, kbps, out).run(a.total, a::pcm) { at ->
                if (cancelled.get()) throw Cancelled()
                onPermille((at * 1000 / a.total).toInt())
            }
        }
        if (fast != null) {
            android.util.Log.i("VideoDownloader", "converted to MP3 in ${(System.nanoTime() - t0) / 1_000_000} ms")
            return
        }
        slowMp3(src, out, kbps, cancelled, onPermille)
    }

    /** For sound that [Aac] does not understand. */
    private fun slowMp3(src: File, out: OutputStream, kbps: Int, cancelled: AtomicBoolean, onPermille: (Int) -> Unit) {
        val x = openTrack(src, "audio/") ?: throw IOException("This video has no sound")
        val began = System.nanoTime()
        var codec: MediaCodec? = null
        var encoder: Mp3Parallel? = null
        try {
            val format = x.getTrackFormat(x.sampleTrackIndex)
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            val d = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = d
            d.configure(format, null, null, 0)
            d.start()
            val info = MediaCodec.BufferInfo()
            var channels = 2
            var pcm = ShortArray(0)
            var inputDone = false
            var last = -1
            while (true) {
                if (cancelled.get()) throw Cancelled()
                // Keep the decoder full, so it never waits for us.
                while (!inputDone) {
                    val i = d.dequeueInputBuffer(0)
                    if (i < 0) break
                    run {
                        val n = x.readSampleData(d.getInputBuffer(i)!!, 0)
                        if (n < 0) { d.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { d.queueInputBuffer(i, 0, n, x.sampleTime, 0); x.advance() }
                    }
                }
                val o = d.dequeueOutputBuffer(info, 5000)
                if (o < 0) continue
                if (info.size > 0) {
                    if (encoder == null) {
                        val f = d.outputFormat
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        encoder = Mp3Parallel(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), channels.coerceAtMost(2), kbps, out)
                    }
                    val b = d.getOutputBuffer(o)!!
                    b.position(info.offset); b.limit(info.offset + info.size)
                    val s = b.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                    val count = s.remaining()
                    if (pcm.size < count) pcm = ShortArray(count)
                    s.get(pcm, 0, count)
                    encoder!!.write(pcm, count / channels, channels)
                    if (duration > 0) {
                        val p = (info.presentationTimeUs * 1000 / duration).toInt().coerceIn(0, 1000)
                        if (p / 10 != last / 10) { last = p; onPermille(p) }
                    }
                }
                d.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            (encoder ?: throw IOException("This video has no sound")).finish()
            android.util.Log.i("VideoDownloader", "converted to MP3 in ${(System.nanoTime() - began) / 1_000_000} ms (Android decoder)")
        } finally {
            encoder?.close()
            codec?.release()
            x.release()
        }
    }
}
