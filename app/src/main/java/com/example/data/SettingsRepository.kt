package com.example.data

import android.content.Context
import com.example.model.AppSettings

class SettingsRepository(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSettings(): AppSettings {
        val ip = prefs.getString(KEY_SERVER_IP, AppSettings.DEFAULT_SERVER_IP)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: AppSettings.DEFAULT_SERVER_IP
        val port = prefs.getInt(KEY_SERVER_PORT, AppSettings.DEFAULT_SERVER_PORT)
            .takeIf { it in 1..65535 }
            ?: AppSettings.DEFAULT_SERVER_PORT
        val filterOnly = prefs.getBoolean(KEY_FILTER_GAME_ONLY, true)
        return AppSettings(
            serverIp = ip,
            serverPort = port,
            filterGameTrafficOnly = filterOnly
        )
    }

    fun saveSettings(settings: AppSettings) {
        prefs.edit()
            .putString(KEY_SERVER_IP, settings.serverIp.trim())
            .putInt(KEY_SERVER_PORT, settings.serverPort)
            .putBoolean(KEY_FILTER_GAME_ONLY, settings.filterGameTrafficOnly)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "ksatria_log_settings"
        private const val KEY_SERVER_IP = "server_ip"
        private const val KEY_SERVER_PORT = "server_port"
        private const val KEY_FILTER_GAME_ONLY = "filter_game_only"
    }
}
