package com.siroloki.slmusic.data.prefs

import android.content.Context
import com.siroloki.slmusic.domain.player.*
import java.security.MessageDigest

interface EqStore {
    fun read(key: String): String?
    fun write(values: Map<String, String>)
}

class AndroidEqStore(context: Context) : EqStore {
    private val prefs = context.getSharedPreferences("equalizer", Context.MODE_PRIVATE)
    override fun read(key: String) = prefs.getString(key, null)
    override fun write(values: Map<String, String>) {
        prefs.edit().also { edit -> values.forEach { (key, value) -> edit.putString(key, value) } }.apply()
    }
}

// 2026-11-02: per-song overrides never overwrite the global default when merely visiting a song.
class EqPreferences(private val store: EqStore) {
    var rememberTracks: Boolean
        get() = store.read("remember") == "true"
        set(value) { store.write(mapOf("remember" to value.toString())) }
    private fun trackKey(key: String) = "track:" + MessageDigest.getInstance("SHA-256")
        .digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    fun restore(track: String?): EqProfile {
        val saved = if (rememberTracks && !track.isNullOrEmpty()) store.read(trackKey(track)) else null
        return decode(saved ?: store.read("global"))
    }
    fun select(profile: EqProfile, track: String?) {
        val encoded = encode(profile)
        val values = mutableMapOf("global" to encoded)
        if (rememberTracks && !track.isNullOrEmpty()) values[trackKey(track)] = encoded
        store.write(values)
    }
    private fun encode(profile: EqProfile) = profile.preset.id + ":" + profile.gains.joinToString(",")
    private fun decode(value: String?): EqProfile {
        val parts = value.orEmpty().split(":", limit = 2)
        val preset = EqPreset.fromId(parts[0])
        if (preset != EqPreset.CUSTOM) return EqProfile(preset)
        val gains = parts.getOrNull(1)?.split(",")?.mapNotNull { it.toFloatOrNull()?.takeIf(Float::isFinite) }
        return if (gains?.size == 10) EqProfile(preset, gains.map { it.coerceIn(-12f, 12f) }) else EqProfile(EqPreset.OFF)
    }
}
