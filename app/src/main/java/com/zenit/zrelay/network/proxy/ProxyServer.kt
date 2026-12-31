package com.zenit.zrelay.network.proxy

import android.util.Log
import com.zenit.zrelay.core.ConnectionLog
import com.zenit.zrelay.core.Entitlements
import com.zenit.zrelay.network.ClientTracker
import com.zenit.zrelay.network.UpstreamNetwork
import kotlinx.coroutines.*
import java.io.*
import java.net.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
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
    /**
     * Pool dedicado do relay. Dispatchers.IO tem teto de 64 threads e cada
     * conexao bloqueia 2 (sobe/desce): com 125 conexoes ativas, metade dos
     * sentidos ficava sem thread, pendurada ate o cliente desistir (~35 s
     * com 0B descendo no log). Aqui o teto acompanha o gate de conexoes.
     */
    val ioDispatcher: CoroutineDispatcher = Executors.newCachedThreadPool(object : ThreadFactory {
        private val n = AtomicInteger(0)
        override fun newThread(r: Runnable) = Thread(r, "zrelay-io-${n.incrementAndGet()}")
            .apply { isDaemon = true }
    }).asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val gate = Semaphore(MAX_CONNECTIONS)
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
                if (!admit(client, "Proxy generico")) { gate.release(); continue }
                clients += client
                stats.connectionOpened()
                launch {
                    try { handle(client) }
                    catch (e: Exception) { Log.d(TAG, "conexao encerrada: ${e.message}") }
                    finally {
                        ClientTracker.connectionClosed(client.inetAddress?.hostAddress)
                        clients -= client
                        client.closeQuietly()
                        stats.connectionClosed()
                        gate.release()
                    }
                }
            }
        }
        scope.launch { while (isActive) { delay(1_000); stats.publish() } }
    }

    fun stop() {
        server?.closeQuietly()
        clients.forEach { it.closeQuietly() }
        scope.cancel()
        (ioDispatcher as? ExecutorCoroutineDispatcher)?.close()
    }

    /**
     * Porta de entrada de toda conexao (generico e WhatsApp): sessao Free
     * pausada recusa tudo; limite de clientes do Free recusa o IP excedente
     * sem derrubar quem ja esta conectado. Log com throttle para nao
     * inundar a tela com recusas repetidas do mesmo cliente.
     */
    fun admit(client: Socket, protocol: String): Boolean {
        val ip = client.inetAddress?.hostAddress
        if (Entitlements.proxiesPaused) {
            logThrottled("sessao-pausada", protocol, ip ?: "?",
                "recusado: sessao Free expirada (proxies pausados) - renove no app")
            client.closeQuietly()
            return false
        }
        if (!ClientTracker.tryAdmit(ip)) {
            logThrottled("limite-clientes-$ip", protocol, ip ?: "?",
                "recusado: limite de ${Entitlements.MAX_CLIENTS_FREE} cliente(s) do Free " +
                "atingido - ative o Pro para clientes ilimitados")
            Entitlements.postNotice(
                "Cliente ${ip ?: "?"} recusado: o Free permite " +
                "${Entitlements.MAX_CLIENTS_FREE} cliente por vez. Ative o Pro " +
                "para clientes ilimitados.")
            client.closeQuietly()
            return false
        }
        return true
    }

    private val lastBlockLog = ConcurrentHashMap<String, Long>()
    private fun logThrottled(key: String, protocol: String, target: String, detail: String) {
        val now = System.currentTimeMillis()
        val last = lastBlockLog[key] ?: 0L
        if (now - last < 10_000) return
        lastBlockLog[key] = now
        ConnectionLog.add(protocol, target, detail, ok = false)
    }

    /** Rota de midia do WhatsApp bloqueada no Free? (chat sempre passa) */
    fun waMediaBlocked(route: WaRoute): Boolean =
        route.protocol.contains("midia") && !Entitlements.waMediaAllowed

    fun logWaMediaBlocked(via: String) {
        logThrottled("wa-midia-free", "WA-midia via $via", "whatsapp.net:443",
            "WA-midia bloqueado no Free - foto/audio/video sao recurso Pro; chat continua")
        Entitlements.postNotice(
            "Midia do WhatsApp bloqueada no Free (chat funciona). " +
            "Ative o Pro para foto, audio e video.")
    }

    private suspend fun handle(client: Socket) {
        client.tcpNoDelay = true
        client.keepAlive = true
        client.soTimeout = HANDSHAKE_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream(), 8 * 1024)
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

    // Cache DNS curto: navegador pede dezenas de hosts repetidos (beacons,
    // CDNs) e cada resolucao pela rede do navio pode custar centenas de ms.
    private val dnsCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    private fun resolveCached(host: String): List<InetAddress> {
        val isIp = host.contains(':') || (host.contains('.') && host.all { it.isDigit() || it == '.' })
        if (isIp) return listOf(InetAddress.getByName(host))
        val now = System.currentTimeMillis()
        dnsCache[host]?.let { (at, addrs) -> if (now - at < DNS_TTL_MS) return addrs }
        // IPv4 primeiro: redes de navio/hotel costumam quebrar IPv6 no meio.
        val addrs = upstream.resolve(host).sortedBy { if (it is Inet4Address) 0 else 1 }
        if (addrs.isNotEmpty()) dnsCache[host] = now to addrs
        if (dnsCache.size > 512) dnsCache.clear()
        return addrs
    }

    /**
     * Happy eyeballs: tenta os enderecos em paralelo com largada escalonada
     * (300 ms) e fica com o primeiro que conectar, fechando os perdedores.
     * Antes era serial com 15 s por endereco - um IPv6 morto ou um IP
     * filtrado segurava o CONNECT inteiro por dezenas de segundos.
     */
    fun connectUpstream(host: String, port: Int): Socket {
        val addresses = resolveCached(host).take(4)
        if (addresses.isEmpty()) throw UnknownHostException(host)
        if (addresses.size == 1) return connectOne(addresses[0], port, CONNECT_TIMEOUT_MS)
        val winner = CompletableFuture<Socket>()
        val errors = ConcurrentLinkedQueue<IOException>()
        val attempts = addresses.mapIndexed { i, addr ->
            CompletableFuture.supplyAsync({
                if (i > 0) Thread.sleep(300L * i)
                if (winner.isDone) throw IOException("cancelado")
                connectOne(addr, port, CONNECT_TIMEOUT_MS)
            }, ioDispatcher.asExecutor()).whenComplete { socket, err ->
                if (socket != null) {
                    if (!winner.complete(socket)) socket.closeQuietly()
                } else if (err != null) {
                    errors += (err.cause as? IOException) ?: IOException(err.message)
                    if (errors.size == addresses.size) {
                        winner.completeExceptionally(errors.peek() ?: IOException("falha ao conectar em $host"))
                    }
                }
            }
        }
        try {
            return winner.get(CONNECT_TIMEOUT_MS + 2_000L, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            attempts.forEach { it.cancel(true) }
            throw (e.cause as? IOException) ?: IOException("timeout conectando em $host:$port")
        }
    }

    private fun connectOne(addr: InetAddress, port: Int, timeoutMs: Int): Socket {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.receiveBufferSize = 256 * 1024
            socket.sendBufferSize = 256 * 1024
            upstream.bind(socket)
            socket.connect(InetSocketAddress(addr, port), timeoutMs)
            socket.soTimeout = 0
            return socket
        } catch (e: IOException) {
            socket.closeQuietly()
            throw e
        }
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
                onProgress = if (ConnectionLog.enabled) ({ up: Long, down: Long ->
                    ConnectionLog.add(label, target, "progresso - subiu ${up}B, desceu ${down}B")
                }) else null)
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
        idleTimeoutMs: Int = 0,
    ): RelayResult {
        val started = System.currentTimeMillis()
        val clientIp = client.inetAddress?.hostAddress
        // Timeout de ociosidade (so proxy generico): pre-conexoes especulativas
        // do navegador que nunca mandam nada nao seguram thread/socket para
        // sempre. WhatsApp (chat/midia) chama com 0 = sem timeout.
        client.soTimeout = idleTimeoutMs
        remote.soTimeout = idleTimeoutMs
        runCatching { client.tcpNoDelay = true }
        runCatching { remote.tcpNoDelay = true }
        runCatching { client.receiveBufferSize = 256 * 1024 }
        runCatching { client.sendBufferSize = 256 * 1024 }
        val upBytes = java.util.concurrent.atomic.AtomicLong(0)
        val downBytes = java.util.concurrent.atomic.AtomicLong(0)
        var nextProgress = 256L * 1024
        return coroutineScope {
            val up = async(ioDispatcher) {
                val (n, err) = copy(clientIn, remote.getOutputStream()) { chunk ->
                    stats.addUp(chunk)
                    ClientTracker.addBytes(clientIp, up = chunk)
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
            val down = async(ioDispatcher) {
                val (n, err) = copy(remote.getInputStream(), client.getOutputStream()) { chunk ->
                    stats.addDown(chunk)
                    ClientTracker.addBytes(clientIp, down = chunk)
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
        } catch (e: SocketTimeoutException) {
            return total to "ocioso"
        } catch (e: IOException) {
            return total to e.message
        }
        return total to null
    }

    companion object {
        const val TAG = "ProxyServer"
        const val BUFFER = 64 * 1024
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        const val CONNECT_TIMEOUT_MS = 8_000
        const val MAX_CONNECTIONS = 192
        const val GENERIC_IDLE_TIMEOUT_MS = 180_000
        private const val DNS_TTL_MS = 60_000L
    }
}

fun Closeable.closeQuietly() { runCatching { close() } }
