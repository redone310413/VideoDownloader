@file:Suppress("DEPRECATION")
package app.videodownloader

import android.content.Context
import android.net.ConnectivityManager
import android.preference.PreferenceManager

/** The user's choices from the Settings screen. */
class Prefs(private val c: Context) {
    private val p = PreferenceManager.getDefaultSharedPreferences(c)
    val popupStart get() = p.getBoolean("popup_start", true)
    val popupDone get() = p.getBoolean("popup_done", true)
    val progress get() = p.getBoolean("progress", true)
    val autoUpdate get() = p.getBoolean("auto_update", true)
    val wifiOnly get() = p.getBoolean("wifi_only", false)
    /** "last" or a label such as 720p. */
    val videoQuality get() = p.getString("video_quality", "last")!!
    val audioFormat get() = p.getString("audio_format", "last")!!

    /** Versions before 0.4.3 had several MP3 sizes. */
    fun migrate() { if (audioFormat.startsWith("MP3")) p.edit().putString("audio_format", "mp3").apply() }
    val connections get() = p.getString("connections", "6")!!.toInt()
    fun ownPlayer(video: Boolean) = p.getString(if (video) "video_player" else "audio_player", "app") == "app"

    fun mustWaitForWifi() = wifiOnly && (c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered
}
