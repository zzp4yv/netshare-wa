package com.netsharewa.core

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("netsharewa", Context.MODE_PRIVATE)
    var ssidSuffix: String
        get() = sp.getString("ssid", "NetShareWA") ?: "NetShareWA"
        set(v) = sp.edit().putString("ssid", v).apply()
    var passphrase: String
        get() = sp.getString("pass", "netshare123") ?: "netshare123"
        set(v) = sp.edit().putString("pass", v).apply()
    var proxyPort: Int
        get() = sp.getInt("port", 8282)
        set(v) = sp.edit().putInt("port", v).apply()
}
