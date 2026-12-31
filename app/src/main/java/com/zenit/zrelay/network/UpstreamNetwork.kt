package com.zenit.zrelay.network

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
        // Pontua as redes candidatas: o que importa e ter internet de verdade
        // (VALIDATED), nao o tipo. A bordo de navio, por exemplo, o upstream
        // real e o Wi-Fi e os dados moveis podem estar sem sinal - preferir
        // celular cegamente matava a saida (inclusive UDP/QUIC).
        val scored = cm.allNetworks.mapNotNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
            var score = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 100
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) score += 10
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) score += 5
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) score += 5
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) score += 20
            net to score
        }
        current = scored.maxByOrNull { it.second }?.first
    }

    fun bind(socket: Socket) { runCatching { current?.bindSocket(socket) } }
    fun bind(socket: DatagramSocket) { runCatching { current?.bindSocket(socket) } }

    /**
     * Resolve DNS PELA rede upstream. InetAddress.getAllByName usa a rede
     * padrao do aparelho, que com o grupo Wi-Fi Direct ativo pode ser a
     * interface P2P (sem DNS) ou outra rede lenta - cada CONNECT pagava
     * essa espera antes mesmo de conectar.
     */
    fun resolve(host: String): Array<java.net.InetAddress> {
        val net = current
        if (net != null) {
            runCatching { return net.getAllByName(host) }
        }
        return java.net.InetAddress.getAllByName(host)
    }
}
