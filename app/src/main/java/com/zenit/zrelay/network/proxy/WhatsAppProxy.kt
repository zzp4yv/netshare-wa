package com.zenit.zrelay.network.proxy

import android.util.Log
import com.zenit.zrelay.core.ConnectionLog
import com.zenit.zrelay.core.Entitlements
import com.zenit.zrelay.network.ClientTracker
import kotlinx.coroutines.*
import java.io.IOException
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
 *  - chat 8443 (TLS terminado aqui com cert autoassinado) -> g.whatsapp.net:5222
 *  - chat 5222 (puro)                                     -> g.whatsapp.net:5222
 *    (nos dois casos com cabecalho PROXY protocol v1, como o send-proxy)
 *  - midia 7777/8587 (puro, TLS ponta a ponta)            -> whatsapp.net:443
 *
 * Portas privilegiadas (<1024: 443, 80, 587) NAO podem ser abertas por app
 * Android sem root (CAP_NET_BIND_SERVICE) - era isso que derrubava a v1.1:
 * os listeners 443/80/587 nunca subiam e o cliente recebia ECONNREFUSED.
 * Por isso os listeners usam portas altas; e o proxy generico (8282) mapeia
 * pedidos CONNECT/SOCKS5 para o IP do proprio aparelho nas portas classicas
 * 443/80/5222/8443 (chat) e 587/7777/8587 (midia) para os destinos certos,
 * entao cliente configurado com 443/587 + proxy de sistema tambem funciona.
 */
class WhatsAppProxy(
    private val server: ProxyServer,
    private val hostIp: () -> String,
    private val onStatus: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + server.ioDispatcher)
    private val listeners = mutableListOf<ServerSocket>()
    @Volatile var boundPorts: List<Int> = emptyList()
        private set
    @Volatile var failedPorts: List<String> = emptyList()
        private set
    @Volatile var statusText: String = "WhatsApp: subindo listeners..."
        private set

    fun start() {
        scope.launch {
            val bound = mutableListOf<Int>()
            val failed = mutableListOf<String>()
            // So portas altas (>=1024): 443/80/587 exigiriam root.
            // Midia primeiro: e o que o Mauricio mais usa.
            fun attempt(ok: Boolean, label: String) { if (!ok) failed += label }
            attempt(listenPlain(MEDIA_PORT, "WA-midia", "whatsapp.net", 443, sendProxyHeader = false).also { if (it) bound += MEDIA_PORT }, "midia $MEDIA_PORT")
            attempt(listenPlain(MEDIA_ALT_PORT, "WA-midia", "whatsapp.net", 443, sendProxyHeader = false).also { if (it) bound += MEDIA_ALT_PORT }, "midia $MEDIA_ALT_PORT")
            attempt(listenPlain(CHAT_PLAIN_PORT, "WA-chat", "g.whatsapp.net", 5222, sendProxyHeader = true).also { if (it) bound += CHAT_PLAIN_PORT }, "chat $CHAT_PLAIN_PORT")
            attempt(listenTls(CHAT_TLS_PORT).also { if (it) bound += CHAT_TLS_PORT }, "chat TLS $CHAT_TLS_PORT")
            boundPorts = bound
            failedPorts = failed
            statusText = buildString {
                if (bound.isEmpty()) append("WhatsApp: nenhum listener subiu")
                else if (Entitlements.waMediaAllowed)
                    append("WhatsApp listeners ativos (bind confirmado): chat 5222/8443 TLS, midia 7777/8587 - portas $bound")
                else
                    append("WhatsApp chat ativo (5222/8443 TLS); midia bloqueada no Free " +
                        "(foto/audio/video sao Pro) - portas $bound")
                if (failed.isNotEmpty()) append(" | falhou: ${failed.joinToString()} (veja logs)")
            }
            Log.i(TAG, statusText)
            ConnectionLog.add("WhatsApp", "listeners", statusText, ok = bound.isNotEmpty() && failed.isEmpty())
            onStatus(statusText)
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
        ConnectionLog.add(protocol, "porta $port", "listener ativo (bind confirmado) -> $destHost:$destPort")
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
        ConnectionLog.add("WA-chat TLS", "porta $port", "listener ativo (bind confirmado) -> g.whatsapp.net:5222")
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
        if (protocol.contains("midia") && !Entitlements.waMediaAllowed) {
            server.logWaMediaBlocked("listener direto")
            client.closeQuietly()
            return
        }
        if (!server.admit(client, protocol)) return
        server.stats.connectionOpened()
        try {
            client.tcpNoDelay = true
            client.keepAlive = true
            val remote = server.connectUpstream(destHost, destPort)
            if (sendProxyHeader) {
                remote.getOutputStream().apply {
                    write(server.proxyProtocolHeader(client, destPort).toByteArray(Charsets.US_ASCII))
                    flush()
                }
            }
            // Midia: pipe puro byte a byte, SEM cabecalho PROXY (o backend
            // wa_whatsapp_net do HAProxy oficial nao usa send-proxy; so o
            // chat usa). Qualquer byte extra antes do ClientHello TLS
            // derrubaria o upload de midia apos o handshake.
            ConnectionLog.add(protocol, target, "conexao aberta")
            val r = server.relay(client, client.getInputStream(), remote,
                onProgress = if (protocol.contains("midia") && ConnectionLog.enabled) ({ up: Long, down: Long ->
                    ConnectionLog.add(protocol, target, "progresso upload - subiu ${up}B, desceu ${down}B")
                }) else null)
            remote.closeQuietly()
            ConnectionLog.add(protocol, target,
                "ok - subiu ${r.up}B, desceu ${r.down}B em ${r.durationMs}ms" +
                (r.error?.let { " (encerramento: $it)" } ?: ""))
        } catch (e: Exception) {
            ConnectionLog.add(protocol, target, "erro: ${e.message}", ok = false)
        } finally {
            ClientTracker.connectionClosed(client.inetAddress?.hostAddress)
            client.closeQuietly()
            server.stats.connectionClosed()
        }
    }

    companion object {
        const val TAG = "WhatsAppProxy"
        // Portas altas: app sem root nao abre <1024 (443/80/587 recusam bind).
        const val CHAT_TLS_PORT = 8443
        const val CHAT_PLAIN_PORT = 5222
        const val MEDIA_PORT = 7777
        const val MEDIA_ALT_PORT = 8587
    }
}
