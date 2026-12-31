package com.netsharewa.network.proxy

import android.util.Log
import com.netsharewa.core.ConnectionLog
import com.netsharewa.network.UpstreamNetwork
import kotlinx.coroutines.*
import java.io.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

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

    fun start() {
        scope.launch {
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", port))
            }
            server = ss
            Log.i(TAG, "Proxy ouvindo em 0.0.0.0:$port (HTTP + SOCKS5)")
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
                "cliente falou TLS na porta do proxy generico - para WhatsApp use host com chat 443/5222 e midia 587",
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

    /** Retorna (bytes enviados, bytes recebidos). */
    suspend fun relay(client: Socket, clientIn: InputStream, remote: Socket): Pair<Long, Long> {
        client.soTimeout = 0
        return coroutineScope {
            val up = async(Dispatchers.IO) {
                val n = copy(clientIn, remote.getOutputStream()) { stats.addUp(it) }
                runCatching { remote.shutdownOutput() }
                n
            }
            val down = async(Dispatchers.IO) {
                val n = copy(remote.getInputStream(), client.getOutputStream()) { stats.addDown(it) }
                runCatching { client.shutdownOutput() }
                n
            }
            up.await() to down.await()
        }
    }

    private fun copy(input: InputStream, output: OutputStream, onBytes: (Int) -> Unit): Long {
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
        } catch (_: IOException) { /* par fechou */ }
        return total
    }

    companion object {
        const val TAG = "ProxyServer"
        const val BUFFER = 64 * 1024
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val CONNECT_TIMEOUT_MS = 15_000
    }
}

fun Closeable.closeQuietly() { runCatching { close() } }
