package app.videodownloader

import android.content.Context
import android.content.Intent
import android.net.Uri

object Open {
    fun outside(c: Context, uri: Uri, video: Boolean): Intent {
        val type = try { c.contentResolver.getType(uri) } catch (_: Exception) { null } ?: if (video) "video/*" else "audio/*"
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun inside(c: Context, id: Long, title: String, video: Boolean, uri: Uri): Intent =
        Intent(c, if (video) PlayerActivity::class.java else AudioActivity::class.java).setData(uri).putExtra("title", title).putExtra("id", id)

    /** Follows the "Open with" choice in Settings. */
    fun intent(c: Context, id: Long, title: String, video: Boolean, uri: Uri) =
        if (Prefs(c).ownPlayer(video)) inside(c, id, title, video, uri) else outside(c, uri, video)
}
