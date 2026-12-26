@file:Suppress("DEPRECATION")
package app.videodownloader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.preference.ListPreference
import android.preference.PreferenceFragment
import android.provider.Settings
import android.view.View

class SettingsActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.settings)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        if (b == null) fragmentManager.beginTransaction().replace(R.id.content, Screen()).commit()
    }

    class Screen : PreferenceFragment() {
        override fun onCreate(b: Bundle?) {
            super.onCreate(b)
            addPreferencesFromResource(R.xml.settings)
            // Show the current choice under each list setting.
            for (k in listOf("video_quality", "audio_format", "connections", "video_player", "audio_player"))
                (findPreference(k) as ListPreference).summary = "%s"
            findPreference("system").setOnPreferenceClickListener { startActivity(system(activity)); true }
        }
    }

    companion object {
        fun system(c: Context): Intent =
            if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}"))
    }
}
