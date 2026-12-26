package app.videodownloader

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

class Item(
    val id: Long, val title: String, val link: String, val isVideo: Boolean, val quality: String,
    val uri: String?, val bytes: Long, val time: Long, val state: Int, val error: String?, val resume: String?,
)

class Progress(val permille: Int, val text: String)

/** Download history (SQLite) plus live progress for running downloads. */
object Store {
    const val RUNNING = 0
    const val DONE = 1
    const val FAILED = 2
    const val PAUSED = 3

    private lateinit var db: SQLiteDatabase
    private val main = Handler(Looper.getMainLooper())
    val progress = ConcurrentHashMap<Long, Progress>()

    /** Called on the main thread; true = the list changed, false = only progress changed. */
    val listeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    fun open(c: Context) {
        db = object : SQLiteOpenHelper(c, "history.db", null, 2) {
            override fun onCreate(d: SQLiteDatabase) = d.execSQL(
                "CREATE TABLE item(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT, link TEXT, video INTEGER, " +
                    "quality TEXT, uri TEXT, bytes INTEGER DEFAULT 0, time INTEGER, state INTEGER, error TEXT, resume TEXT)")
            override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) = d.execSQL("ALTER TABLE item ADD COLUMN resume TEXT")
        }.writableDatabase
        // Anything still "running" was stopped with the app; it can continue if some of it was saved.
        db.execSQL("UPDATE item SET state=$PAUSED, error='Interrupted' WHERE state=$RUNNING AND resume IS NOT NULL")
        db.execSQL("UPDATE item SET state=$FAILED, error='Interrupted' WHERE state=$RUNNING")
    }

    fun add(title: String, link: String, video: Boolean, quality: String): Long {
        val id = db.insert("item", null, ContentValues().apply {
            put("title", title); put("link", link); put("video", if (video) 1 else 0); put("quality", quality)
            put("time", System.currentTimeMillis()); put("state", RUNNING)
        })
        changed(true)
        return id
    }

    fun done(id: Long, uri: String, bytes: Long) =
        update(id, ContentValues().apply { put("state", DONE); putNull("resume"); put("uri", uri); put("bytes", bytes) })

    fun failed(id: Long, why: String) =
        update(id, ContentValues().apply { put("state", FAILED); putNull("resume"); put("error", why) })

    fun paused(id: Long, resume: Resume, why: String?) =
        update(id, ContentValues().apply { put("state", PAUSED); put("resume", resume.toJson()); put("error", why) })

    fun running(id: Long) = update(id, ContentValues().apply { put("state", RUNNING) })

    /** Saved quietly every few seconds, in case the phone or app stops. */
    fun checkpoint(id: Long, resume: Resume) {
        db.update("item", ContentValues().apply { put("resume", resume.toJson()) }, "id=? AND state=$RUNNING", arrayOf("$id"))
    }

    fun unfinished() = list(null, "").filter { it.resume != null }

    private fun update(id: Long, v: ContentValues) {
        db.update("item", v, "id=?", arrayOf("$id")); progress.remove(id); changed(true)
    }

    fun remove(id: Long) { db.delete("item", "id=?", arrayOf("$id")); progress.remove(id); changed(true) }

    fun report(id: Long, p: Progress) { progress[id] = p; changed(false) }

    private fun changed(list: Boolean) = main.post { listeners.forEach { it(list) } }

    /** [video] null = all categories. Every word of [search] must appear in the title. */
    fun list(video: Boolean?, search: String): List<Item> {
        val where = ArrayList<String>(); val args = ArrayList<String>()
        if (video != null) where += "video=${if (video) 1 else 0}"
        search.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach {
            where += "title LIKE ? ESCAPE '\\'"
            args += "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        }
        val out = ArrayList<Item>()
        db.query("item", null, where.joinToString(" AND ").ifEmpty { null }, args.toTypedArray(), null, null, "id DESC").use { c ->
            while (c.moveToNext()) out += Item(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) == 1, c.getString(4),
                c.getString(5), c.getLong(6), c.getLong(7), c.getInt(8), c.getString(9), c.getString(10))
        }
        return out
    }
}
