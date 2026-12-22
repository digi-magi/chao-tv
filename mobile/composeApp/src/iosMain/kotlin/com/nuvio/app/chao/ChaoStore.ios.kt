package com.nuvio.app.chao

import platform.Foundation.NSUserDefaults
import platform.UIKit.UIDevice

internal actual object ChaoStore {
    private const val PREFIX = "chaotv."

    actual fun load(key: String): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(PREFIX + key)

    actual fun save(key: String, value: String) {
        NSUserDefaults.standardUserDefaults.setObject(value, forKey = PREFIX + key)
    }
}

internal actual fun chaoSystemDeviceName(): String = UIDevice.currentDevice.name
