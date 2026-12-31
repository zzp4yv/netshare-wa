package com.netsharewa.network.proxy

import android.util.Log
import com.netsharewa.core.ConnectionLog
import kotlinx.coroutines.*
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Proxy compativel com o cliente embutido do WhatsApp.
 *
 * IMPORTANTE: o proxy das configuracoes do WhatsApp NAO e SOCKS5 nem HTTP.
 * E encaminhamento TCP puro, igual ao servidor oficial (WhatsApp/proxy,
 * HAProxy):
 *  - chat 443 (TLS terminado aqui com cert autoassinado) -> g.whatsapp.net:5222
 *  - chat 5222 (puro)                                   -> g.whatsapp.net:5222
 *  - chat 80 (puro)                                     -> g.whatsapp.net:80
 *    (nos tres casos com cabecalho PROXY protocol v1, como o send-proxy)
 *  - midia 587/7777 (puro, TLS ponta a ponta)           -> whatsapp.net:443
 *
 * Era a ausencia disso que fazia o WhatsApp nao conectar: ele falava o
 * protocolo dele direto na porta do proxy generico, que tentava ler HTTP.
 */
class WhatsAppProxy(
    private val server: ProxyServer,
    private val hostIp: () -> String,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = mutableListOf<ServerSocket>()
    @Volatile var boundPorts: List<Int> = emptyList()
        private set

    fun start() {
        scope.launch {
            val bound = mutableListOf<Int>()
            // Midia primeiro: e o que o Mauricio mais usa.
            if (listenPlain(MEDIA_PORT, "WA-midia", "whatsapp.net", 443, sendProxyHeader = false)) bound += MEDIA_PORT
            if (listenPlain(MEDIA_ALT_PORT, "WA-midia", "whatsapp.net", 443, sendProxyHeader = false)) bound += MEDIA_ALT_PORT
            if (listenPlain(CHAT_PLAIN_PORT, "WA-chat", "g.whatsapp.net", 5222, sendProxyHeader = true)) bound += CHAT_PLAIN_PORT
            if (listenPlain(CHAT_HTTP_PORT, "WA-chat", "g.whatsapp.net", 80, sendProxyHeader = true)) bound += CHAT_HTTP_PORT
            if (listenTls(CHAT_TLS_PORT)) bound += CHAT_TLS_PORT
            boundPorts = bound
            Log.i(TAG, "WhatsApp proxy ouvindo nas portas $bound")
            ConnectionLog.add("WhatsApp", "portas $bound", "listeners de chat/midia ativos", bound.isNotEmpty())
        }
    }

    fun stop() {
        listeners.forEach { it.closeQuietly() }
        listeners.clear()
        scope.cancel()
    }

    private fun listenPlain(
        port: Int, protocol: String, destHost: String, destPort: Int, sendProxyHeader: Boolean,
    ): Boolean {
        val ss = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress("0.0.0.0", port)) }
        } catch (e: IOException) {
            Log.w(TAG, "nao consegui ouvir na porta $port: ${e.message}")
            ConnectionLog.add(protocol, "porta $port", "falha ao ouvir: ${e.message}", ok = false)
            return false
        }
        listeners += ss
        scope.launch {
            while (isActive) {
                val client = try { ss.accept() } catch (e: IOException) { break }
                launch { forward(client, protocol, destHost, destPort, sendProxyHeader) }
            }
        }
        return true
    }

    private fun listenTls(port: Int): Boolean {
        val ss = try {
            val ctx = SelfSignedCert.sslContext(hostIp())
            (ctx.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", port))
            }
        } catch (e: Exception) {
            Log.w(TAG, "nao consegui ouvir TLS na porta $port: ${e.message}")
            ConnectionLog.add("WA-chat TLS", "porta $port", "falha ao ouvir: ${e.message} (use porta de chat 5222)", ok = false)
            return false
        }
        listeners += ss
        scope.launch {
            while (isActive) {
                val client = try { ss.accept() as SSLSocket } catch (e: IOException) { break }
                launch {
                    try {
                        client.soTimeout = ProxyServer.HANDSHAKE_TIMEOUT_MS
                        client.startHandshake()
                    } catch (e: Exception) {
                        ConnectionLog.add("WA-chat TLS", client.remoteSocketAddress.toString(),
                            "handshake TLS falhou: ${e.message}", ok = false)
                        client.closeQuietly()
                        return@launch
                    }
                    forward(client, "WA-chat TLS", "g.whatsapp.net", 5222, sendProxyHeader = true)
                }
            }
        }
        return true
    }

    private suspend fun forward(
        client: Socket, protocol: String, destHost: String, destPort: Int, sendProxyHeader: Boolean,
    ) {
        val target = "$destHost:$destPort"
        server.stats.connectionOpened()
        try {
            client.tcpNoDelay = true
            client.keepAlive = true
            val remote = server.connectUpstream(destHost, destPort)
            if (sendProxyHeader) {
                remote.getOutputStream().apply {
                    write(proxyHeader(client, destPort).toByteArray(Charsets.US_ASCII))
                    flush()
                }
            }
            val (up, down) = server.relay(client, client.getInputStream(), remote)
            remote.closeQuietly()
            ConnectionLog.add(protocol, target, "ok - subiu ${up}B, desceu ${down}B")
        } catch (e: Exception) {
            ConnectionLog.add(protocol, target, "erro: ${e.message}", ok = false)
        } finally {
            client.closeQuietly()
            server.stats.connectionClosed()
        }
    }

    /** PROXY protocol v1, igual ao send-proxy do HAProxy oficial. */
    private fun proxyHeader(client: Socket, destPort: Int): String {
        val src = client.inetAddress
        val dst = client.localAddress
        val family = if (src is Inet4Address) "TCP4" else "TCP6"
        return "PROXY $family ${src.hostAddress} ${dst.hostAddress} ${client.port} $destPort\r\n"
    }

    companion object {
        const val TAG = "WhatsAppProxy"
        const val CHAT_TLS_PORT = 443
        const val CHAT_PLAIN_PORT = 5222
        const val CHAT_HTTP_PORT = 80
        const val MEDIA_PORT = 587
        const val MEDIA_ALT_PORT = 7777
    }
}
