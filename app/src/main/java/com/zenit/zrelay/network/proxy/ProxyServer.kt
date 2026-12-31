package com.zenit.zrelay.network.proxy

import android.util.Log
import com.zenit.zrelay.core.ConnectionLog
import com.zenit.zrelay.network.UpstreamNetwork
import kotlinx.coroutines.*
import java.io.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Proxy HTTP + SOCKS5 na mesma porta (sniffing do primeiro byte).
 * Otimizado para midia do WhatsApp: tunel TLS puro sem MITM, buffer de
 * 64 KB, sem timeout de leitura apos o handshake, half-close correto e
 * sockets de saida presos a rede upstream (anti-loop do Wi-Fi Direct).
 */
class ProxyServer(
    private val port: Int = 8282,
    private val upstream: UpstreamNetwork,
    val stats: TrafficStats = TrafficStats(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(256)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var localAddrsCache: Pair<Long, Set<String>> = 0L to emptySet()
    @Volatile private var waTlsContext: Pair<String, SSLContext>? = null

    fun start() {
        scope.launch {
            val ss = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", port))
                }
            } catch (e: IOException) {
                ConnectionLog.add("Proxy generico", "porta $port", "falha ao ouvir: ${e.message}", ok = false)
                Log.e(TAG, "nao consegui ouvir na porta $port: ${e.message}")
                return@launch
            }
            server = ss
            Log.i(TAG, "Proxy ouvindo em 0.0.0.0:$port (HTTP + SOCKS5)")
            ConnectionLog.add("Proxy generico", "porta $port", "listener ativo (bind confirmado) - HTTP/SOCKS5")
            while (isActive) {
                val client = try { ss.accept() } catch (e: IOException) { break }
                if (!gate.tryAcquire()) { client.closeQuietly(); continue }
                clients += client
                stats.connectionOpened()
                launch {
                    try { handle(client) }
                    catch (e: Exception) { Log.d(TAG, "conexao encerrada: ${e.message}") }
                    finally {
                        clients -= client
                        client.closeQuietly()
                        stats.connectionClosed()
                        gate.release()
                    }
                }
            }
        }
        scope.launch { while (isActive) { delay(500); stats.publish() } }
    }

    fun stop() {
        server?.closeQuietly()
        clients.forEach { it.closeQuietly() }
        scope.cancel()
    }

    private suspend fun handle(client: Socket) {
        client.tcpNoDelay = true
        client.keepAlive = true
        client.soTimeout = HANDSHAKE_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream(), BUFFER)
        input.mark(1)
        val first = input.read()
        if (first == -1) return
        input.reset()
        when {
            first == 0x05 -> Socks5Proxy(this).handle(client, input)
            first == 0x16 -> ConnectionLog.add(
                "TLS direto", client.remoteSocketAddress.toString(),
                "cliente falou TLS na porta do proxy generico - para WhatsApp use host com chat 5222 (ou 8443 TLS) e midia 7777",
                ok = false)
            else -> HttpProxy(this).handle(client, input)
        }
    }

    fun connectUpstream(host: String, port: Int): Socket {
        // IPv4 primeiro: redes de navio/hotel costumam quebrar IPv6 no meio.
        val addresses = InetAddress.getAllByName(host)
            .sortedBy { if (it is Inet4Address) 0 else 1 }
        var lastError: IOException? = null
        for (addr in addresses) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.receiveBufferSize = 256 * 1024
                socket.sendBufferSize = 256 * 1024
                upstream.bind(socket)
                socket.connect(InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = 0
                return socket
            } catch (e: IOException) {
                lastError = e
                socket.closeQuietly()
            }
        }
        throw lastError ?: IOException("sem endereco para $host")
    }

    fun bindUpstream(socket: DatagramSocket) = upstream.bind(socket)

    /** PROXY protocol v1, igual ao send-proxy do HAProxy oficial do WhatsApp. */
    fun proxyProtocolHeader(client: Socket, destPort: Int): String {
        val src = client.inetAddress
        val dst = client.localAddress
        val family = if (src is Inet4Address) "TCP4" else "TCP6"
        return "PROXY $family ${src.hostAddress} ${dst.hostAddress} ${client.port} $destPort\r\n"
    }

    data class WaRoute(
        val protocol: String, val destHost: String, val destPort: Int,
        val sendProxyHeader: Boolean, val terminateTls: Boolean, val requestedPort: Int,
    )

    /**
     * Mapeamento loopback: cliente com proxy de sistema apontando para este
     * aparelho pede CONNECT/SOCKS5 para o IP do host nas portas do WhatsApp
     * (inclusive as classicas 443/587, que sem root nao tem listener direto).
     * Encaminhamos internamente para o destino real do chat/midia.
     */
    fun whatsAppRoute(client: Socket, host: String, port: Int): WaRoute? {
        if (!isLocalAddress(client, host)) return null
        return when (port) {
            587, 7777, 8587 -> WaRoute("WA-midia", "whatsapp.net", 443,
                sendProxyHeader = false, terminateTls = false, requestedPort = port)
            5222, 80 -> WaRoute("WA-chat", "g.whatsapp.net", 5222,
                sendProxyHeader = true, terminateTls = false, requestedPort = port)
            443, 8443 -> WaRoute("WA-chat TLS", "g.whatsapp.net", 5222,
                sendProxyHeader = true, terminateTls = true, requestedPort = port)
            else -> null
        }
    }

    private fun isLocalAddress(client: Socket, host: String): Boolean {
        val h = host.trim().trim('[', ']').substringBefore('%').lowercase()
        if (h == "localhost") return true
        if (h == client.localAddress?.hostAddress?.lowercase()) return true
        val isIpLiteral = h.contains(':') || (h.contains('.') && h.all { it.isDigit() || it == '.' })
        if (!isIpLiteral) return false
        val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress) return true
        return h in localAddresses()
    }

    private fun localAddresses(): Set<String> {
        val now = System.currentTimeMillis()
        val (at, cached) = localAddrsCache
        if (now - at < 10_000 && cached.isNotEmpty()) return cached
        val addrs = mutableSetOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val e = ifaces.nextElement().inetAddresses
                while (e.hasMoreElements()) e.nextElement().hostAddress?.let { addrs += it.lowercase() }
            }
        }
        localAddrsCache = now to addrs
        return addrs
    }

    /**
     * Relay de uma rota WhatsApp vinda do proxy generico (CONNECT/SOCKS5).
     * O chamador ja respondeu o handshake do proxy (200/reply SOCKS5).
     * Chat 443/8443: termina o TLS aqui (cert autoassinado) e encaminha o
     * protocolo puro do chat com PROXY protocol v1, igual ao listener direto.
     */
    suspend fun relayWhatsApp(client: Socket, input: InputStream, route: WaRoute, via: String) {
        val label = "${route.protocol} via $via"
        val target = "host:${route.requestedPort} -> ${route.destHost}:${route.destPort}"
        try {
            val remote = connectUpstream(route.destHost, route.destPort)
            if (route.sendProxyHeader) {
                remote.getOutputStream().apply {
                    write(proxyProtocolHeader(client, route.destPort).toByteArray(Charsets.US_ASCII))
                    flush()
                }
            }
            var effectiveClient: Socket = client
            var effectiveIn: InputStream = input
            if (route.terminateTls) {
                val hostIp = client.localAddress?.hostAddress ?: "192.168.49.1"
                val ctx = waTlsContext?.takeIf { it.first == hostIp }?.second
                    ?: SelfSignedCert.sslContext(hostIp).also { waTlsContext = hostIp to it }
                val ssl = ctx.socketFactory.createSocket(client, hostIp, client.localPort, true) as SSLSocket
                ssl.useClientMode = false
                ssl.soTimeout = HANDSHAKE_TIMEOUT_MS
                ssl.startHandshake()
                effectiveClient = ssl
                effectiveIn = ssl.inputStream
            }
            ConnectionLog.add(label, target, "conexao aberta (pipe puro, sem byte extra)")
            val r = relay(effectiveClient, effectiveIn, remote,
                onProgress = { up, down ->
                    ConnectionLog.add(label, target, "progresso - subiu ${up}B, desceu ${down}B")
                })
            remote.closeQuietly()
            ConnectionLog.add(label, target,
                "ok - subiu ${r.up}B, desceu ${r.down}B em ${r.durationMs}ms" +
                (r.error?.let { " (encerramento: $it)" } ?: ""))
        } catch (e: Exception) {
            ConnectionLog.add(label, target, "erro: ${e.message}", ok = false)
        }
    }

    data class RelayResult(val up: Long, val down: Long, val durationMs: Long, val error: String? = null)

    /**
     * Pipe bidirecional puro: buffer 64 KB, flush imediato por chunk,
     * TCP_NODELAY nos dois sockets, sem timeout de leitura e sem limite de
     * bytes (upload de midia grande precisa fluir; CONNECT para hosts mmg/media idem). Half-close correto: EOF num sentido fecha so a escrita
     * do outro; erro (RST) fecha os dois para nao deixar relay zumbi
     * bloqueado para sempre segurando a conexao do cliente.
     * onProgress e chamado a cada 256 KB enviados (diagnostico de upload).
     */
    suspend fun relay(
        client: Socket, clientIn: InputStream, remote: Socket,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): RelayResult {
        val started = System.currentTimeMillis()
        client.soTimeout = 0
        remote.soTimeout = 0
        runCatching { client.tcpNoDelay = true }
        runCatching { remote.tcpNoDelay = true }
        runCatching { client.receiveBufferSize = 256 * 1024 }
        runCatching { client.sendBufferSize = 256 * 1024 }
        val upBytes = java.util.concurrent.atomic.AtomicLong(0)
        val downBytes = java.util.concurrent.atomic.AtomicLong(0)
        var nextProgress = 256L * 1024
        return coroutineScope {
            val up = async(Dispatchers.IO) {
                val (n, err) = copy(clientIn, remote.getOutputStream()) { chunk ->
                    stats.addUp(chunk)
                    val total = upBytes.addAndGet(chunk.toLong())
                    if (onProgress != null && total >= nextProgress) {
                        nextProgress = total + 256L * 1024
                        onProgress(total, downBytes.get())
                    }
                }
                if (err == null) runCatching { remote.shutdownOutput() }
                else { client.closeQuietly(); remote.closeQuietly() }
                n to err
            }
            val down = async(Dispatchers.IO) {
                val (n, err) = copy(remote.getInputStream(), client.getOutputStream()) { chunk ->
                    stats.addDown(chunk)
                    downBytes.addAndGet(chunk.toLong())
                }
                if (err == null) runCatching { client.shutdownOutput() }
                else { client.closeQuietly(); remote.closeQuietly() }
                n to err
            }
            val (upN, upErr) = up.await()
            val (downN, downErr) = down.await()
            RelayResult(upN, downN, System.currentTimeMillis() - started, upErr ?: downErr)
        }
    }

    private fun copy(input: InputStream, output: OutputStream, onBytes: (Int) -> Unit): Pair<Long, String?> {
        val buf = ByteArray(BUFFER)
        var total = 0L
        try {
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                output.write(buf, 0, n)
                output.flush()
                onBytes(n)
                total += n
            }
        } catch (e: IOException) {
            return total to e.message
        }
        return total to null
    }

    companion object {
        const val TAG = "ProxyServer"
        const val BUFFER = 64 * 1024
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val CONNECT_TIMEOUT_MS = 15_000
    }
}

fun Closeable.closeQuietly() { runCatching { close() } }
