package com.zenit.zrelay.network.proxy

import com.zenit.zrelay.core.ConnectionLog
import java.io.*
import java.net.Socket

class HttpProxy(private val server: ProxyServer) {

    suspend fun handle(client: Socket, input: BufferedInputStream) {
        val header = readHeader(input) ?: return
        val lines = header.toString(Charsets.ISO_8859_1).split("\r\n")
        val parts = lines.first().split(" ")
        if (parts.size < 2) return reply(client, 400, "Bad Request")
        val method = parts[0]; val target = parts[1]

        if (method.equals("CONNECT", ignoreCase = true)) {
            // Tunel TLS puro: *.whatsapp.net, *.fbcdn.net, media.*.fna.whatsapp.net
            val (host, port) = parseHostPort(target, 443)
            // Cliente pedindo o proprio host nas portas do WhatsApp (ex.: 587,
            // que sem root nao tem listener): mapeia para chat/midia reais.
            val waRoute = server.whatsAppRoute(client, host, port)
            if (waRoute != null && server.waMediaBlocked(waRoute)) {
                server.logWaMediaBlocked("CONNECT")
                return reply(client, 403, "Forbidden - WA-midia e recurso Pro")
            }
            if (waRoute != null) {
                client.getOutputStream().apply {
                    write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                    flush()
                }
                server.relayWhatsApp(client, input, waRoute, "CONNECT")
                return
            }
            val remote = try { server.connectUpstream(host, port) }
                         catch (e: IOException) {
                             ConnectionLog.add("HTTP CONNECT", "$host:$port", "erro: ${e.message}", ok = false)
                             return reply(client, 502, "Bad Gateway")
                         }
            client.getOutputStream().apply {
                write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                flush()
            }
            val r = server.relay(client, input, remote, idleTimeoutMs = ProxyServer.GENERIC_IDLE_TIMEOUT_MS)
            remote.closeQuietly()
            ConnectionLog.add("HTTP CONNECT", "$host:$port",
                "ok - subiu ${r.up}B, desceu ${r.down}B em ${r.durationMs}ms")
            return
        }

        val uri = runCatching { java.net.URI(target) }.getOrNull()
            ?: return reply(client, 400, "Bad Request")
        val host = uri.host ?: return reply(client, 400, "Bad Request")
        val port = if (uri.port == -1) 80 else uri.port
        val remote = try { server.connectUpstream(host, port) }
                     catch (e: IOException) { return reply(client, 502, "Bad Gateway") }
        val path = ((uri.rawPath ?: "").ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
        val rewritten = buildString {
            append("$method $path HTTP/1.1\r\n")
            lines.drop(1).forEach { line ->
                if (line.isBlank()) return@forEach
                val name = line.substringBefore(':').trim().lowercase()
                if (name in setOf("proxy-connection", "proxy-authorization", "connection")) return@forEach
                append(line).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        remote.getOutputStream().apply {
            write(rewritten.toByteArray(Charsets.ISO_8859_1)); flush()
        }
        val r = server.relay(client, input, remote, idleTimeoutMs = ProxyServer.GENERIC_IDLE_TIMEOUT_MS)
        remote.closeQuietly()
        ConnectionLog.add("HTTP", "$host:$port",
            "ok - subiu ${r.up}B, desceu ${r.down}B em ${r.durationMs}ms")
    }

    private fun readHeader(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (out.size() < 64 * 1024) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else 0
            if (matched == 4) return out.toByteArray()
        }
        return null
    }

    private fun reply(client: Socket, code: Int, text: String) {
        runCatching {
            client.getOutputStream().apply {
                write("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
        }
    }

    companion object {
        fun parseHostPort(target: String, defaultPort: Int): Pair<String, Int> {
            if (target.startsWith("[")) {
                val close = target.indexOf(']')
                val host = target.substring(1, close)
                val port = target.substring(close + 1).removePrefix(":").toIntOrNull() ?: defaultPort
                return host to port
            }
            val idx = target.lastIndexOf(':')
            return if (idx > 0) target.substring(0, idx) to (target.substring(idx + 1).toIntOrNull() ?: defaultPort)
                   else target to defaultPort
        }
    }
}
