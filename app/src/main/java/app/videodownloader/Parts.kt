package app.videodownloader

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Which bytes of one stream are already saved, so a paused download can continue. */
class Part(@Volatile var total: Long = -1) {
    /** Chunk start -> position reached in that chunk. */
    val reached = ConcurrentHashMap<Long, Long>()
    fun saved() = reached.entries.sumOf { it.value - it.key }
    fun clear() { total = -1; reached.clear() }
}

/** Everything needed to continue: the unfinished file and the progress of both streams. */
class Resume(@Volatile var file: String? = null, val video: Part = Part(), val audio: Part = Part()) {
    fun saved() = video.saved() + audio.saved()
    fun clear() { file = null; video.clear(); audio.clear() }

    fun toJson(): String {
        fun part(p: Part) = JSONObject().put("total", p.total).put("reached", JSONArray().apply { p.reached.forEach { (a, b) -> put(a); put(b) } })
        return JSONObject().put("file", file ?: "").put("video", part(video)).put("audio", part(audio)).toString()
    }

    companion object {
        fun from(json: String?): Resume = try {
            val o = JSONObject(json!!)
            fun part(k: String) = o.getJSONObject(k).let { p -> Part(p.getLong("total")).apply {
                val a = p.getJSONArray("reached"); for (i in 0 until a.length() step 2) reached[a.getLong(i)] = a.getLong(i + 1)
            } }
            Resume(o.getString("file").ifEmpty { null }, part("video"), part("audio"))
        } catch (_: Exception) { Resume() }
    }
}
