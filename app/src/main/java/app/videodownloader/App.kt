package app.videodownloader

import android.app.Application
import kotlin.concurrent.thread

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.open(this)
        Notes.setup(this)
        Prefs(this).migrate()
        // The app has only just started, so nothing can be downloading yet.
        thread { Saver.removeUnfinished(this); Saver.repairSound(this) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Android also sends this when another app opens and there is plenty left. Closing the engine
        // then would make the next link slow, so only do it when memory is really short.
        val m = android.app.ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(m)
        if (m.lowMemory) thread { Worker.trim() }
    }
}
