package com.zenit.zrelay.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log

data class GroupInfo(val ssid: String, val passphrase: String, val hostIp: String, val peers: List<P2pPeer>)

class WifiDirectManager(
    private val context: Context,
    private val onGroup: (GroupInfo?) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null

    @SuppressLint("MissingPermission") // permissao pedida na UI antes de iniciar
    fun start(ssidSuffix: String, passphrase: String) {
        channel = manager.initialize(context, Looper.getMainLooper(), null)
        registerReceiver()
        // Remove grupo anterior (se houver) e cria o novo.
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = createGroup(ssidSuffix, passphrase)
            override fun onFailure(reason: Int) = createGroup(ssidSuffix, passphrase)
        })
    }

    @SuppressLint("MissingPermission")
    private fun createGroup(ssidSuffix: String, passphrase: String) {
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() { Log.i(TAG, "grupo criado"); refreshGroupInfo() }
            override fun onFailure(reason: Int) { onError("Falha ao criar grupo Wi-Fi Direct (codigo $reason). Verifique se o Wi-Fi esta ligado.") }
        }
        val ch = channel ?: run {
            onError("Canal Wi-Fi Direct nao inicializado.")
            return
        }
        if (Build.VERSION.SDK_INT >= 29) {
            // O nome do grupo P2P precisa seguir o padrao DIRECT-xx-nome.
            val config = WifiP2pConfig.Builder()
                .setNetworkName("DIRECT-ZR-$ssidSuffix")
                .setPassphrase(passphrase)
                .build()
            manager.createGroup(ch, config, listener)
        } else {
            manager.createGroup(ch, listener)
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshGroupInfo() {
        manager.requestGroupInfo(channel) { group: WifiP2pGroup? ->
            if (group == null) { onGroup(null); return@requestGroupInfo }
            manager.requestConnectionInfo(channel) { info ->
                val ip = info?.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                onGroup(
                    GroupInfo(
                        ssid = group.networkName ?: "",
                        passphrase = group.passphrase ?: "",
                        hostIp = ip,
                        // deviceName/deviceAddress vem vazios (nao nulos) no
                        // Android moderno - quem resolve a identidade e o
                        // ClientTracker, combinando ARP/DHCP/IPs dos proxies.
                        peers = group.clientList.map { P2pPeer(it.deviceName, it.deviceAddress) },
                    )
                )
            }
        }
    }

    private fun registerReceiver() {
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) { refreshGroupInfo() }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    fun stop() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        channel?.let { ch ->
            manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {}
                override fun onFailure(reason: Int) {}
            })
        }
        channel = null
    }

    companion object { const val TAG = "WifiDirect" }
}
