package com.zenit.zrelay.core

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("zrelay", Context.MODE_PRIVATE)
    var ssidSuffix: String
        get() = sp.getString("ssid", "ZRelay") ?: "ZRelay"
        set(v) = sp.edit().putString("ssid", v).apply()
    var passphrase: String
        get() = sp.getString("pass", "zenit123") ?: "zenit123"
        set(v) = sp.edit().putString("pass", v).apply()
    var proxyPort: Int
        get() = sp.getInt("port", 8282)
        set(v) = sp.edit().putInt("port", v).apply()
    var logEnabled: Boolean
        get() = sp.getBoolean("log", true)
        set(v) = sp.edit().putBoolean("log", v).apply()
}
