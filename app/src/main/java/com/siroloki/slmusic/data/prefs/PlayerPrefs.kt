package com.siroloki.slmusic.data.prefs

import android.content.Context

class PlayerPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("player", Context.MODE_PRIVATE)
    // 2026-11-02: anonymous online fallback is enabled by default; cache remains usable offline.
    var onlineLyrics: Boolean
        get() = prefs.getBoolean("onlineLyrics", true)
        set(value) { prefs.edit().putBoolean("onlineLyrics", value).apply() }
    var lastKey: String
        get() = prefs.getString("key", "").orEmpty()
        set(value) { prefs.edit().putString("key", value).apply() }
    var position: Long
        get() = prefs.getLong("position", 0)
        set(value) { prefs.edit().putLong("position", value).apply() }
    var shuffle: Boolean
        get() = prefs.getBoolean("shuffle", false)
        set(value) { prefs.edit().putBoolean("shuffle", value).apply() }
    var repeat: String
        get() = prefs.getString("repeat", "OFF").orEmpty()
        set(value) { prefs.edit().putString("repeat", value).apply() }
    var volume: Int
        get() = prefs.getInt("volume", 100)
        set(value) { prefs.edit().putInt("volume", value).apply() }
}
