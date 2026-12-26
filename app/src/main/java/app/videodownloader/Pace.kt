package app.videodownloader

/** Speed over the last seconds, so the time left follows the connection as it changes. */
class Pace(private val window: Long = 8000) {
    private val seen = ArrayDeque<Pair<Long, Long>>()

    /** Bytes per second; 0 until there is enough to go by. */
    @Synchronized
    fun speed(now: Long, total: Long): Long {
        seen.addLast(now to total)
        while (seen.size > 2 && now - seen[1].first >= window) seen.removeFirst()
        val (t, b) = seen.first()
        return if (now - t < 1500) 0 else (total - b) * 1000 / (now - t)
    }
}

/** "25 sec left"; empty when it cannot be known. */
fun timeLeft(bytes: Long, speed: Long): String {
    if (speed <= 0 || bytes <= 0) return ""
    val s = (bytes + speed - 1) / speed
    return when {
        s < 10 -> "a few sec left"
        s < 60 -> "${(s + 4) / 5 * 5} sec left" // steps of 5, so that it does not flicker
        s < 3600 -> "${(s + 30) / 60} min left"
        s < 24 * 3600 -> "${s / 3600} h ${s % 3600 / 60} min left"
        else -> "over a day left"
    }
}
