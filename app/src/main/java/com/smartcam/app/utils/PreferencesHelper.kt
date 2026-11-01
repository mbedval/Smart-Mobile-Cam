package com.smartcam.app.utils

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.smartcam.app.model.StreamSettings
import com.smartcam.app.model.VideoResolution

class PreferencesHelper(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences("smart_cam_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    companion object {
        private const val KEY_SETTINGS = "key_stream_settings"
        private const val KEY_LAST_IP = "key_last_ip"
        private const val KEY_LAST_PORT = "key_last_port"
        private const val KEY_RECENT_IPS = "key_recent_ips"
    }

    fun saveSettings(settings: StreamSettings) {
        val json = gson.toJson(settings)
        prefs.edit().putString(KEY_SETTINGS, json).apply()
    }

    fun getSettings(): StreamSettings {
        val json = prefs.getString(KEY_SETTINGS, null)
        return if (json != null) {
            try {
                gson.fromJson(json, StreamSettings::class.java)
            } catch (e: Exception) {
                StreamSettings()
            }
        } else {
            StreamSettings()
        }
    }

    fun saveLastConnection(ip: String, port: Int) {
        prefs.edit()
            .putString(KEY_LAST_IP, ip)
            .putInt(KEY_LAST_PORT, port)
            .apply()
        addRecentIp("$ip:$port")
    }

    fun getLastIp(): String {
        return prefs.getString(KEY_LAST_IP, "") ?: ""
    }

    fun getLastPort(): Int {
        return prefs.getInt(KEY_LAST_PORT, 8080)
    }

    private fun addRecentIp(entry: String) {
        val list = getRecentIps().toMutableList()
        list.remove(entry)
        list.add(0, entry)
        if (list.size > 5) {
            list.removeAt(list.size - 1)
        }
        val json = gson.toJson(list)
        prefs.edit().putString(KEY_RECENT_IPS, json).apply()
    }

    fun getRecentIps(): List<String> {
        val json = prefs.getString(KEY_RECENT_IPS, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<String>>() {}.type
            gson.fromJson(json, type)
        } catch (e: Exception) {
            emptyList()
        }
    }
}
