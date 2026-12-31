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
    // Tier Free/Pro (null = primeira execucao com tiers; ver Entitlements)
    var tierName: String?
        get() = sp.getString("tier", null)
        set(v) = sp.edit().putString("tier", v).apply()
    var tierSourceName: String?
        get() = sp.getString("tier_source", null)
        set(v) = sp.edit().putString("tier_source", v).apply()
    // Credenciais SOCKS5 configuraveis (recurso Pro)
    var socksUser: String
        get() = sp.getString("socks_user", "") ?: ""
        set(v) = sp.edit().putString("socks_user", v).apply()
    var socksPass: String
        get() = sp.getString("socks_pass", "") ?: ""
        set(v) = sp.edit().putString("socks_pass", v).apply()
}
