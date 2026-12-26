package app.videodownloader

import android.app.Application
import kotlin.concurrent.thread

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.open(this)
        Notes.setup(this)
        // The app has only just started, so nothing can be downloading yet.
        thread { Saver.removeUnfinished(this) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Leaving the screen (UI_HIDDEN) is fine; the others mean that memory is running out.
        if (level != TRIM_MEMORY_UI_HIDDEN && level >= TRIM_MEMORY_RUNNING_LOW) kotlin.concurrent.thread { Worker.trim() }
    }
}
