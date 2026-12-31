package com.netsharewa.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.DatagramSocket
import java.net.Socket

/**
 * Mantem a rede com internet (dados moveis ou Wi-Fi) para prender nela
 * todo socket de saida do proxy. Sem isso, com o grupo Wi-Fi Direct ativo,
 * o Android pode rotear a saida pela interface P2P e criar um loop.
 */
class UpstreamNetwork(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    @Volatile var current: Network? = null
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { refresh() }
        override fun onLost(network: Network) { refresh() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { refresh() }
    }

    fun start() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(request, callback) }
        refresh()
    }

    fun stop() { runCatching { cm.unregisterNetworkCallback(callback) } }

    private fun refresh() {
        val candidates = cm.allNetworks.filter { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@filter false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        // Prefere dados moveis: e o cenario classico do NetShare e evita
        // disputar o radio Wi-Fi com o grupo P2P quando possivel.
        current = candidates.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        } ?: candidates.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: candidates.firstOrNull()
    }

    fun bind(socket: Socket) { current?.bindSocket(socket) }
    fun bind(socket: DatagramSocket) { current?.bindSocket(socket) }
}
