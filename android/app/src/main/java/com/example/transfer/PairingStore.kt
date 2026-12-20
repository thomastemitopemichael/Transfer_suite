package com.example.transfer

import android.content.Context
import java.util.UUID

class PairingStore(context: Context) {
    private val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    /** Identifies this phone to the PC. Created once and kept. */
    val deviceId: String
        get() = prefs.getString("device_id", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("device_id", it).apply() }

    fun load(): Pairing? = prefs.getString("pairing", null)?.let(Pairing::parse)

    fun save(p: Pairing) {
        prefs.edit().putString("pairing", p.toJson()).apply()
    }

    /** After the PC approves this phone it hands out a personal token that replaces the QR key. */
    fun updateKey(key: String) {
        load()?.let { save(it.copy(key = key)) }
    }

    fun clear() {
        prefs.edit().remove("pairing").apply()
    }

    /** Simple mode (one-tap send) or Pro mode (file manager). Remembered between launches. */
    var simpleMode: Boolean
        get() = prefs.getBoolean("simple", true)
        set(value) {
            prefs.edit().putBoolean("simple", value).apply()
        }

    var batteryPromptDismissed: Boolean
        get() = prefs.getBoolean("battery_dismissed", false)
        set(value) {
            prefs.edit().putBoolean("battery_dismissed", value).apply()
        }

    /** The one-time "allow file access" explanation after install has been shown. */
    var askedStorage: Boolean
        get() = prefs.getBoolean("asked_storage", false)
        set(value) {
            prefs.edit().putBoolean("asked_storage", value).apply()
        }

    var askedNotifications: Boolean
        get() = prefs.getBoolean("asked_notifications", false)
        set(value) {
            prefs.edit().putBoolean("asked_notifications", value).apply()
        }
}
