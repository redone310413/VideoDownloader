package app.videodownloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build

/** Notifications: one per download, popping up at the start and when it is finished. */
object Notes {
    const val SUMMARY = 1
    private const val QUIET = "dl"
    private const val POPUP = "popup"
    private const val GROUP = "downloads"

    private fun manager(c: Context) = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun number(id: Long) = 1000 + id.toInt()

    fun post(c: Context, number: Int, n: Notification) = manager(c).notify(number, n)
    fun cancel(c: Context, number: Int) = manager(c).cancel(number)
    fun quiet(c: Context): Notification.Builder = builder(c, QUIET).setGroup("audio")

    fun setup(c: Context) {
        if (Build.VERSION.SDK_INT >= 26) manager(c).run {
            createNotificationChannel(NotificationChannel(QUIET, "Background work", NotificationManager.IMPORTANCE_LOW))
            // High importance makes it pop up; no sound, because the user just tapped Download.
            createNotificationChannel(NotificationChannel(POPUP, "Download status", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false)
            })
        }
        // Progress from a run that was stopped would otherwise stay on screen forever.
        for (n in manager(c).activeNotifications) if (n.isOngoing) manager(c).cancel(n.id)
    }

    private fun builder(c: Context, channel: String): Notification.Builder {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, channel)
            else @Suppress("DEPRECATION") Notification.Builder(c).setPriority(if (channel == POPUP) Notification.PRIORITY_HIGH else Notification.PRIORITY_LOW)
                .setVibrate(if (channel == POPUP) longArrayOf(0) else null) // Android 7 pops up only with a vibration set
        return b.setSmallIcon(R.drawable.ic_stat).setColor(0xFFE5484D.toInt()).setGroup(GROUP).setShowWhen(false)
    }

    private fun home(c: Context) = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    private fun openApp(c: Context) = PendingIntent.getActivity(c, 0, home(c), PendingIntent.FLAG_IMMUTABLE)

    private fun button(c: Context, text: String, what: String, id: Long): Notification.Action {
        val i = Intent(c, DownloadService::class.java).setAction(what).setData(Uri.parse("download:$id")).putExtra("id", id)
        val p = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(c, 0, i, PendingIntent.FLAG_IMMUTABLE)
            else PendingIntent.getService(c, 0, i, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_stat), text, p).build()
    }

    /** Keeps the download running in the background; Android shows the per-download ones under it. */
    fun summary(c: Context): Notification = builder(c, QUIET).setGroupSummary(true).setContentTitle("Downloading").setOngoing(true)
        .setContentIntent(openApp(c)).apply { if (Build.VERSION.SDK_INT >= 26) setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN) }.build()

    /** Pops up the first time; later updates only change the progress quietly. */
    fun progress(c: Context, id: Long, title: String, permille: Int, text: String) {
        val p = Prefs(c)
        if (!p.progress) return
        manager(c).notify(number(id), builder(c, if (p.popupStart) POPUP else QUIET).setContentTitle(title).setContentText(text).setProgress(1000, permille, permille <= 0)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(openApp(c)).setCategory(Notification.CATEGORY_PROGRESS)
            .addAction(button(c, "Pause", DownloadService.PAUSE, id)).addAction(button(c, "Cancel", DownloadService.CANCEL, id)).build())
    }

    fun paused(c: Context, id: Long, title: String, why: String?) = manager(c).notify(number(id),
        builder(c, if (why == null) QUIET else POPUP).setContentTitle(title).setContentText(why?.let { "$it. Paused" } ?: "Paused").setAutoCancel(true)
            .setContentIntent(openApp(c)).addAction(button(c, "Continue", DownloadService.RESUME, id)).addAction(button(c, "Cancel", DownloadService.CANCEL, id)).build())

    fun failed(c: Context, id: Long, title: String, why: String) { clear(c, id); manager(c).notify(number(id),
        builder(c, POPUP).setContentTitle(title).setContentText("Download failed: $why").setAutoCancel(true).setContentIntent(openApp(c)).build()) }

    /** Tap to play; the back button then leads to the downloads list. */
    fun done(c: Context, id: Long, title: String, video: Boolean, uri: String, info: String) {
        clear(c, id) // a new notification, so that it pops up again
        val play = Open.intent(c, id, title, video, Uri.parse(uri))
        manager(c).notify(number(id), builder(c, if (Prefs(c).popupDone) POPUP else QUIET).setContentTitle(title).setContentText("Download finished · $info. Tap to play").setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivities(c, id.toInt(), arrayOf(home(c), play), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
    }

    fun clear(c: Context, id: Long) = manager(c).cancel(number(id))
}
