package app.videodownloader

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class Stream(val url: String, val headers: Map<String, String>, val size: Long)

/** One choice shown in the quality list. mp3Kbps > 0 means "convert the audio to MP3". */
class Option(
    val label: String, val isVideo: Boolean, val ext: String,
    val video: Stream?, val audio: Stream?, val mp3Kbps: Int, val bytes: Long,
)

class Media(val title: String, val thumb: String?, val options: List<Option>)

/** Turns yt-dlp's JSON into the choices this app can save without FFmpeg. */
object Formats {
    private class F(o: JSONObject, durationSec: Double) {
        val id: String = o.optString("format_id")
        val ext: String = o.optString("ext")
        private val vc: String? = codec(o, "vcodec")
        private val ac: String? = codec(o, "acodec")
        // Facebook and Instagram often omit codecs on ordinary MP4 files with sound.
        val unknown = vc == null && ac == null && ext == "mp4"
        val hasVideo = unknown || (vc != null && vc != "none")
        val mp3 = ext == "mp3" && !hasVideo
        val hasAudio = unknown || mp3 || (ac != null && ac != "none")
        val h264 = vc != null && Regex("^(avc|h264|hev|hvc|h265)").containsMatchIn(vc)
        val hevc = vc != null && Regex("^(hev|hvc|h265)").containsMatchIn(vc)
        val watermark = o.optString("format_note") == "watermarked" // TikTok
        val vp9 = vc != null && (vc == "vp9" || vc.startsWith("vp09.00"))
        val av1 = vc != null && vc.startsWith("av01")
        val aac = ac != null && ac.startsWith("mp4a")
        val sdr = o.optString("dynamic_range", "SDR").let { it == "SDR" || it == "null" || it == "" }
        val tbr = num(o, "tbr")
        val abr = num(o, "abr")
        val lang = num(o, "language_preference")
        val channels = num(o, "audio_channels").toInt()
        val drc = id.endsWith("-drc")
        val plain = o.optString("protocol") in setOf("https", "http") && o.optString("url").startsWith("http")
        val quality = Regex("^(\\d{3,4})p").find(o.optString("format_note"))?.groupValues?.get(1)?.toInt() ?: quality(num(o, "width"), num(o, "height"))
        val stream = Stream(o.optString("url"), headers(o), when {
            num(o, "filesize") > 0 -> num(o, "filesize").toLong()
            num(o, "filesize_approx") > 0 -> num(o, "filesize_approx").toLong()
            else -> (tbr * 125 * durationSec).toLong()
        })
    }

    private fun codec(o: JSONObject, k: String) = if (o.isNull(k)) null else o.optString(k).ifEmpty { null }
    private fun num(o: JSONObject, k: String) = o.optDouble(k, 0.0).let { if (it.isNaN()) 0.0 else it }

    fun parse(json: String, sdk: Int): Media {
        var root = JSONObject(json)
        root.optJSONArray("entries")?.let { root = it.optJSONObject(0) ?: error("No video found in this post") }
        val duration = num(root, "duration")
        val arr = root.optJSONArray("formats") ?: error("No downloadable video found")
        val all = (0 until arr.length()).map { F(arr.getJSONObject(it), duration) }.filter { it.plain }
            .let { l -> if (l.any { it.hasVideo && !it.watermark }) l.filter { !it.watermark } else l }

        val audioOrder = compareBy<F>({ !it.drc }, { it.lang }, { it.channels <= 2 }, { it.abr })
        val audioOnly = all.filter { it.hasAudio && !it.hasVideo }
        val aac = audioOnly.filter { it.aac }.maxWithOrNull(audioOrder)

        val best = HashMap<Int, Pair<Int, Option>>()
        val rates = HashMap<Int, Double>()
        for (f in all.filter { it.hasVideo && it.sdr }) {
            // Higher rank wins at the same resolution; H.264 is the easiest for cheap phones to play.
            val (rank, ext, audio) = when {
                f.hasAudio && f.ext == "mp4" -> Triple(if (f.hevc) 1 else 3, "mp4", null) // old phones may not play H.265
                f.h264 && aac != null -> Triple(4, "mp4", aac)
                f.vp9 && f.ext == "webm" && aac != null && sdk >= 29 -> Triple(2, "mp4", aac)
                f.av1 && aac != null && sdk >= 29 -> Triple(1, "mp4", aac)
                f.h264 && !f.hasAudio && audioOnly.isEmpty() -> Triple(1, "mp4", null) // silent video
                else -> continue
            }
            val key = if (f.quality > 0) f.quality else if (f.id.contains("hd", true)) -1 else -2
            val old = best[key]
            if (old != null && (old.first > rank || old.first == rank && rates[key]!! >= f.tbr)) continue
            val label = when (key) {
                -1 -> "HD"; -2 -> "Standard"; 4320 -> "8K"; 2160 -> "4K"; 1440 -> "2K"; else -> "${key}p"
            }
            best[key] = rank to Option(label, true, ext, f.stream, audio?.stream, 0, f.stream.size + (audio?.stream?.size ?: 0))
            rates[key] = f.tbr
        }
        val videos = best.entries.sortedByDescending { it.key }.map { it.value.second }

        // Sound: a separate AAC stream if there is one, otherwise the sound inside the smallest video.
        val source = aac ?: all.filter { it.hasAudio && it.hasVideo && it.ext == "mp4" }.minByOrNull { it.tbr }
            ?: audioOnly.firstOrNull { it.ext == "m4a" } // TikTok photo posts have only music
        val sounds = ArrayList<Option>()
        if (source != null) {
            val kbps = source.abr.toInt()
            val name = if (kbps > 0) "M4A original ($kbps kbps)" else "M4A original"
            sounds += Option(name, false, "m4a", null, source.stream, 0, if (source === aac) source.stream.size else 0)
            // Smaller originals of the same sound (same language and channels).
            if (source === aac) audioOnly.filter { it.aac && it.drc == aac.drc && it.lang == aac.lang && it.channels == aac.channels && it.abr > 0 && it.abr < aac.abr * 0.85 }
                .sortedByDescending { it.abr }.distinctBy { it.abr.toInt() / 8 }.forEach {
                    sounds += Option("M4A ${it.abr.toInt()} kbps", false, "m4a", null, it.stream, 0, it.stream.size)
                }
        }
        val real = audioOnly.filter { it.mp3 }.sortedByDescending { it.abr }.distinctBy { it.abr.toInt() }
        for (f in real) // one plain file, so it is saved like a video without separate sound
            sounds += Option(if (f.abr > 0) "MP3 original (${f.abr.toInt()} kbps)" else "MP3 original", false, "mp3", f.stream, null, 0, f.stream.size)
        if (source != null && real.isEmpty()) {
            val k = mp3Rate(source.abr)
            sounds += Option("MP3 $k kbps", false, "mp3", null, source.stream, k, (k * 125 * duration).toLong())
        }
        if (videos.isEmpty() && sounds.isEmpty()) error("This video has no format the app can save yet")
        return Media(root.optString("title").ifBlank { "Video" }, root.optString("thumbnail").takeIf { it.startsWith("http") }, videos + sounds)
    }

    /** MP3 needs a little more than AAC to sound the same; anything above that only makes the file larger. */
    fun mp3Rate(aac: Double) = if (aac <= 0) 128 else intArrayOf(64, 96, 128, 160, 192, 256).firstOrNull { it >= aac * 1.1 } ?: 320

    /** "1080p" for 1920x1080, 1080x1920 (vertical) and 1920x800 (cinema) alike. */
    fun quality(w: Double, h: Double): Int {
        if (h <= 0) return 0
        if (w <= 0) return h.toInt()
        val q = max(min(w, h), max(w, h) * 9 / 16)
        return intArrayOf(144, 240, 360, 480, 720, 1080, 1440, 2160, 4320).firstOrNull { abs(it - q) <= it * 0.06 } ?: q.toInt()
    }

    private fun headers(o: JSONObject): Map<String, String> {
        val out = HashMap<String, String>()
        o.optJSONObject("http_headers")?.let { h -> h.keys().forEach { out[it] = h.getString(it) } }
        out.remove("Accept-Encoding")
        if (!o.isNull("cookies")) {
            val skip = setOf("domain", "path", "secure", "expires", "discard", "port", "version", "httponly", "samesite")
            val c = o.optString("cookies").split(";").map { it.trim() }
                .filter { it.contains("=") && it.substringBefore("=").lowercase() !in skip }
            // yt-dlp puts quotes around values such as "abc=="; TikTok refuses them like that.
            if (c.isNotEmpty()) out["Cookie"] = c.joinToString("; ") { it.substringBefore("=") + "=" + it.substringAfter("=").removeSurrounding("\"") }
        }
        return out
    }
}
