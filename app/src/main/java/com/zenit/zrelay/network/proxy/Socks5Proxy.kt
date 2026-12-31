package com.zenit.zrelay.network.proxy

import com.zenit.zrelay.core.ConnectionLog
import com.zenit.zrelay.network.ClientTracker
import kotlinx.coroutines.*
import java.io.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap

class Socks5Proxy(private val server: ProxyServer) {

    suspend fun handle(client: Socket, input: BufferedInputStream) {
        val ver = input.read(); val nMethods = input.read()
        if (ver != 0x05 || nMethods <= 0) return
        val methods = ByteArray(nMethods).also { readFully(input, it) }
            .map { it.toInt() and 0xFF }
        val out = client.getOutputStream()
        // Pro com usuario/senha configurados: exige RFC 1929 e valida.
        // Free (ou Pro sem configurar): aceita qualquer credencial, como antes.
        val required = com.zenit.zrelay.core.Entitlements.requiredSocksCredentials()
        when {
            required != null && 0x02 in methods -> {
                out.write(byteArrayOf(0x05, 0x02)); out.flush()
                val authVer = input.read()
                val userLen = input.read()
                if (authVer != 0x01 || userLen < 0) return
                val user = String(ByteArray(userLen).also { readFully(input, it) }, Charsets.UTF_8)
                val passLen = input.read()
                if (passLen < 0) return
                val pass = String(ByteArray(passLen).also { readFully(input, it) }, Charsets.UTF_8)
                val okAuth = user == required.first && pass == required.second
                out.write(byteArrayOf(0x01, if (okAuth) 0x00 else 0x01)); out.flush()
                if (!okAuth) {
                    ConnectionLog.add("SOCKS5", client.inetAddress?.hostAddress ?: "?",
                        "autenticacao recusada (usuario/senha Pro nao conferem)", ok = false)
                    return
                }
            }
            required != null -> { out.write(byteArrayOf(0x05, 0xFF.toByte())); out.flush(); return }
            0x00 in methods -> { out.write(byteArrayOf(0x05, 0x00)); out.flush() }
            0x02 in methods -> {
                // RFC 1929: aceita qualquer credencial (nao registramos no log).
                out.write(byteArrayOf(0x05, 0x02)); out.flush()
                val authVer = input.read()
                val userLen = input.read()
                if (authVer != 0x01 || userLen < 0) return
                readFully(input, ByteArray(userLen))
                val passLen = input.read()
                if (passLen < 0) return
                readFully(input, ByteArray(passLen))
                out.write(byteArrayOf(0x01, 0x00)); out.flush()
            }
            else -> { out.write(byteArrayOf(0x05, 0xFF.toByte())); out.flush(); return }
        }

        val head = ByteArray(4).also { readFully(input, it) }
        if ((head[0].toInt() and 0xFF) != 0x05) return
        val cmd = head[1].toInt() and 0xFF
        val atyp = head[3].toInt() and 0xFF
        val (host, port) = readAddress(input, atyp) ?: return fail(out, 0x08)

        when (cmd) {
            0x01 -> {
                val waRoute = server.whatsAppRoute(client, host, port)
                if (waRoute != null && server.waMediaBlocked(waRoute)) {
                    server.logWaMediaBlocked("SOCKS5")
                    return fail(out, 0x02)
                }
                if (waRoute != null) {
                    reply(out, 0x00, client.localAddress, client.localPort)
                    server.relayWhatsApp(client, input, waRoute, "SOCKS5")
                    return
                }
                val remote = try { server.connectUpstream(host, port) }
                             catch (e: IOException) {
                                 ConnectionLog.add("SOCKS5", "$host:$port", "erro: ${e.message}", ok = false)
                                 return fail(out, 0x05)
                             }
                reply(out, 0x00, remote.localAddress, remote.localPort)
                val r = server.relay(client, input, remote, idleTimeoutMs = ProxyServer.GENERIC_IDLE_TIMEOUT_MS)
                remote.closeQuietly()
                ConnectionLog.add("SOCKS5", "$host:$port",
                    "ok - subiu ${r.up}B, desceu ${r.down}B em ${r.durationMs}ms")
            }
            0x03 -> { ConnectionLog.add("SOCKS5 UDP", "$host:$port", "UDP ASSOCIATE aberto"); udpAssociate(client, out) }
            else -> fail(out, 0x07)
        }
    }

    /**
     * Relay UDP (QUIC/HTTP3 e midia de chamada), RFC 1928.
     * Uma sessao por destino; vive enquanto o TCP de controle estiver aberto.
     */
    private suspend fun udpAssociate(client: Socket, out: OutputStream) {
        val relay = DatagramSocket(0, InetAddress.getByName("0.0.0.0"))
        relay.soTimeout = 1_000
        reply(out, 0x00, client.localAddress, relay.localPort)
        val sessions = ConcurrentHashMap<InetSocketAddress, DatagramSocket>()
        val scope = CoroutineScope(SupervisorJob() + server.ioDispatcher)
        try {
            val buf = ByteArray(65_535)
            client.soTimeout = 0
            while (!client.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                try { relay.receive(packet) } catch (e: SocketTimeoutException) { continue }
                val (dest, payloadOffset) = parseUdpHeader(packet.data, packet.length) ?: continue
                val clientAddr = packet.socketAddress as InetSocketAddress
                val session = sessions.getOrPut(dest) {
                    DatagramSocket().also { s ->
                        s.soTimeout = 60_000
                        server.bindUpstream(s)
                        scope.launch {
                            pumpBack(s, relay, clientAddr, dest)
                            sessions.remove(dest); s.closeQuietly()
                        }
                    }
                }
                session.send(DatagramPacket(packet.data, payloadOffset, packet.length - payloadOffset, dest))
                server.stats.addUp(packet.length - payloadOffset)
                ClientTracker.addBytes(client.inetAddress?.hostAddress, up = packet.length - payloadOffset)
            }
        } catch (_: IOException) {
        } finally {
            scope.cancel()
            sessions.values.forEach { it.closeQuietly() }
            relay.closeQuietly()
        }
    }

    private fun pumpBack(session: DatagramSocket, relay: DatagramSocket,
                         clientAddr: InetSocketAddress, remote: InetSocketAddress) {
        val buf = ByteArray(65_535)
        try {
            while (true) {
                val p = DatagramPacket(buf, buf.size)
                session.receive(p)
                val wrapped = udpHeader(remote) + p.data.copyOf(p.length)
                relay.send(DatagramPacket(wrapped, wrapped.size, clientAddr))
                server.stats.addDown(p.length)
            }
        } catch (_: IOException) { }
    }

    private fun readAddress(input: InputStream, atyp: Int): Pair<String, Int>? {
        val host = when (atyp) {
            0x01 -> InetAddress.getByAddress(ByteArray(4).also { readFully(input, it) }).hostAddress
            0x03 -> {
                val len = input.read(); if (len <= 0) return null
                String(ByteArray(len).also { readFully(input, it) }, Charsets.UTF_8)
            }
            0x04 -> InetAddress.getByAddress(ByteArray(16).also { readFully(input, it) }).hostAddress
            else -> return null
        } ?: return null
        val p = ByteArray(2).also { readFully(input, it) }
        val port = ((p[0].toInt() and 0xFF) shl 8) or (p[1].toInt() and 0xFF)
        return host to port
    }

    private fun parseUdpHeader(data: ByteArray, length: Int): Pair<InetSocketAddress, Int>? {
        if (length < 4 || data[2].toInt() != 0) return null // FRAG != 0: descartar
        var offset = 4
        val host: String = when (data[3].toInt() and 0xFF) {
            0x01 -> { if (length < offset + 6) return null
                      InetAddress.getByAddress(data.copyOfRange(offset, offset + 4)).hostAddress!!.also { offset += 4 } }
            0x03 -> { val len = data[offset].toInt() and 0xFF; offset++
                      if (length < offset + len + 2) return null
                      String(data, offset, len, Charsets.UTF_8).also { offset += len } }
            0x04 -> { if (length < offset + 18) return null
                      InetAddress.getByAddress(data.copyOfRange(offset, offset + 16)).hostAddress!!.also { offset += 16 } }
            else -> return null
        }
        val port = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        offset += 2
        return InetSocketAddress(InetAddress.getByName(host), port) to offset
    }

    private fun udpHeader(remote: InetSocketAddress): ByteArray {
        val ip = remote.address.address
        val atyp: Byte = if (ip.size == 4) 0x01 else 0x04
        return byteArrayOf(0, 0, 0, atyp) + ip +
               byteArrayOf((remote.port shr 8).toByte(), remote.port.toByte())
    }

    private fun reply(out: OutputStream, rep: Int, addr: InetAddress, port: Int) {
        val ip = addr.address
        val atyp: Byte = if (ip.size == 4) 0x01 else 0x04
        out.write(byteArrayOf(0x05, rep.toByte(), 0x00, atyp) + ip +
                  byteArrayOf((port shr 8).toByte(), port.toByte()))
        out.flush()
    }

    private fun fail(out: OutputStream, rep: Int) =
        reply(out, rep, InetAddress.getByName("0.0.0.0"), 0)

    private fun readFully(input: InputStream, buf: ByteArray) {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n == -1) throw EOFException()
            read += n
        }
    }
}
