package com.pocketdav.app.data

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom

data class AppSettings(
    val port: Int,
    val rootPath: String,
    val readOnly: Boolean,
    val requireAuth: Boolean,
    val username: String,
    val password: String,
    val driveLetter: String,
    val smbEnabled: Boolean,
    val smbPort: Int,
    val smbDriveLetter: String,
)

class SettingsRepository private constructor(context: Context) {

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val current: AppSettings get() = _settings.value

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putInt("port", next.port)
            .putString("rootPath", next.rootPath)
            .putBoolean("readOnly", next.readOnly)
            .putBoolean("requireAuth", next.requireAuth)
            .putString("username", next.username)
            .putString("password", next.password)
            .putString("driveLetter", next.driveLetter)
            .putBoolean("smbEnabled", next.smbEnabled)
            .putInt("smbPort", next.smbPort)
            .putString("smbDriveLetter", next.smbDriveLetter)
            .apply()
    }

    private fun load(): AppSettings {
        val defaultRoot = Environment.getExternalStorageDirectory().absolutePath
        val password = prefs.getString("password", null) ?: generatePassword().also {
            prefs.edit().putString("password", it).apply()
        }
        return AppSettings(
            port = prefs.getInt("port", 8080),
            rootPath = prefs.getString("rootPath", null) ?: defaultRoot,
            readOnly = prefs.getBoolean("readOnly", false),
            requireAuth = prefs.getBoolean("requireAuth", true),
            username = prefs.getString("username", null) ?: "android",
            password = password,
            driveLetter = prefs.getString("driveLetter", null) ?: "P",
            smbEnabled = prefs.getBoolean("smbEnabled", true),
            smbPort = prefs.getInt("smbPort", 4450),
            smbDriveLetter = prefs.getString("smbDriveLetter", null) ?: "S",
        )
    }

    companion object {
        @Volatile private var instance: SettingsRepository? = null

        fun get(context: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(context.applicationContext).also { instance = it }
            }

        /** Easy-to-type password: no look-alike characters. */
        fun generatePassword(length: Int = 8): String {
            val chars = "abcdefghjkmnpqrstuvwxyz23456789"
            val rnd = SecureRandom()
            return (1..length).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
        }
    }
}
