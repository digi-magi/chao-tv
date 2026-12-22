package com.nuvio.app.chao

/** Small key/value store for sync bookkeeping, separate from the app's own settings. */
internal expect object ChaoStore {
    fun load(key: String): String?
    fun save(key: String, value: String)
}

/** The device's own name as the system reports it (iOS gives apps just "iPhone"). */
internal expect fun chaoSystemDeviceName(): String
