package com.siroloki.slmusic

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.security.ServerCertificateStore
import com.siroloki.slmusic.data.source.MediaSourceResolver
import java.io.File

class SLMusicApplication : Application() {
    // 2026-11-03: playback and user downloads share the same temporary bytes and completed-file lookup.
    val sources by lazy { MediaSourceResolver(this, offline) }
    val offline by lazy { com.siroloki.slmusic.data.source.OfflineLibrary(File(filesDir, "offline")) }
    val coverArtClient by lazy { com.siroloki.slmusic.domain.player.CoverArtClient() }
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        AppLog.init(File(filesDir, "logs")); ServerCertificateStore.initialize(this)
        // 2026-11-01: diagnostics follow installed APK metadata instead of a stale hardcoded version.
        @Suppress("DEPRECATION") val version = packageManager.getPackageInfo(packageName, 0).versionName
        AppLog.i("App", "SLmusic $version 시작")
    }
}
