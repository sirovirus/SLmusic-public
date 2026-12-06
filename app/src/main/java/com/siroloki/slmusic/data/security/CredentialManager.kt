package com.siroloki.slmusic.data.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.siroloki.slmusic.data.log.AppLog

class CredentialManager(context: Context) {

    private val sharedPreferences: SharedPreferences

    init {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        sharedPreferences = EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    // 2026-11-01: Every password the app handles is registered so the debug log scrubs it.
    fun savePassword(serverId: Long, password: String) {
        AppLog.registerSecret(password)
        sharedPreferences.edit()
            .putString(getKey(serverId), password)
            .apply()
    }

    fun getPassword(serverId: Long): String? {
        return sharedPreferences.getString(getKey(serverId), null).also { AppLog.registerSecret(it) }
    }

    fun deletePassword(serverId: Long) {
        sharedPreferences.edit()
            .remove(getKey(serverId))
            .apply()
    }

    private fun getKey(serverId: Long): String = "server_${serverId}_password"

    companion object {
        private const val PREFS_NAME = "slmusic_secure_creds"

        @Volatile
        private var instance: CredentialManager? = null

        fun getInstance(context: Context): CredentialManager {
            return instance ?: synchronized(this) {
                instance ?: CredentialManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
