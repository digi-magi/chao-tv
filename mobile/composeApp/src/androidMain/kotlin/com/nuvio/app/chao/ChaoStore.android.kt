package com.nuvio.app.chao

import android.content.Context
import android.content.SharedPreferences
import android.os.Build

internal actual object ChaoStore {
    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences("chaotv", Context.MODE_PRIVATE)
    }

    actual fun load(key: String): String? = preferences?.getString(key, null)

    actual fun save(key: String, value: String) {
        preferences?.edit()?.putString(key, value)?.apply()
    }
}

internal actual fun chaoSystemDeviceName(): String = Build.MODEL ?: "Android"
