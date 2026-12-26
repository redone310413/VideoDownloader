package app.videodownloader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Title and picture for the sheet, shown while the qualities are still loading. */
object Preview {
    private fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        try { return c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
    }

    /** YouTube answers this in well under a second. Null for other sites. */
    fun youtube(link: String): Pair<String, String>? {
        if (!link.contains("youtu", true)) return null
        val o = JSONObject(String(get("https://www.youtube.com/oembed?format=json&url=" + URLEncoder.encode(link, "UTF-8"))))
        return o.getString("title") to o.getString("thumbnail_url")
    }

    fun picture(url: String): Bitmap? {
        val b = get(url)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        var s = 1
        while (o.outWidth / (s * 2) >= 320) s *= 2
        return BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })
    }
}
