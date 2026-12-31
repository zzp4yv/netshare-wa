package com.zenit.zrelay.network

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Peer do grupo Wi-Fi Direct, como o Android expoe (nome/MAC podem vir vazios). */
data class P2pPeer(val name: String?, val mac: String?)

/**
 * Identificacao dos clientes do hotspot combinando fontes, porque nenhuma
 * sozinha e confiavel no Android moderno:
 *  - peers do WifiP2pGroup: deviceName/deviceAddress costumam vir VAZIOS
 *    (privacidade/MAC aleatorio) - era o bug "Clientes: , , ,", a UI juntava
 *    strings vazias com virgulas;
 *  - tabela ARP (/proc/net/arp) e leases DHCP, quando legiveis;
 *  - IPs remotos das conexoes aceitas nos proxies (generico + WhatsApp),
 *    com contagem de conexoes ativas e ultima atividade.
 * Deduplica por IP/MAC e nunca devolve string vazia.
 */
object ClientTracker {
    private data class Seen(var active: Int = 0, var lastSeenMs: Long = 0L)

    private val seen = ConcurrentHashMap<String, Seen>()
    @Volatile private var peers: List<P2pPeer> = emptyList()

    fun setPeers(list: List<P2pPeer>) { peers = list }

    fun connectionOpened(ip: String?) {
        val key = ip?.takeIf { it.isNotBlank() } ?: return
        val s = seen.getOrPut(key) { Seen() }
        synchronized(s) { s.active++; s.lastSeenMs = System.currentTimeMillis() }
    }

    fun connectionClosed(ip: String?) {
        val key = ip?.takeIf { it.isNotBlank() } ?: return
        seen[key]?.let { s ->
            synchronized(s) {
                if (s.active > 0) s.active--
                s.lastSeenMs = System.currentTimeMillis()
            }
        }
    }

    fun clear() { seen.clear(); peers = emptyList() }

    /** Linhas legiveis, uma por cliente, ordenadas por IP. Vazio = nenhum. */
    fun snapshot(hostIp: String): List<String> {
        val prefix = hostIp.substringBeforeLast('.', "")
        val arp = readArp(prefix, hostIp)          // ip -> mac
        val leases = readDhcpLeases(prefix)        // ip -> nome (se houver)
        val peerByMac = peers.mapNotNull { p ->
            val mac = p.mac?.lowercase()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            mac to p.name?.takeIf { it.isNotBlank() }
        }.toMap()

        // Universo de IPs: vistos nos proxies + ARP + leases, so da sub-rede P2P.
        val ips = (seen.keys + arp.keys + leases.keys)
            .filter { prefix.isEmpty() || it.startsWith("$prefix.") }
            .filter { it != hostIp }
            .toSortedSet(compareBy { ipKey(it) })

        val lines = mutableListOf<String>()
        val matchedMacs = mutableSetOf<String>()
        for (ip in ips) {
            val mac = arp[ip]?.lowercase()
            if (mac != null) matchedMacs += mac
            val name = leases[ip] ?: mac?.let { peerByMac[it] }
            val s = seen[ip]
            val status = when {
                s != null && synchronized(s) { s.active } > 0 -> "ativo"
                s != null -> "visto ${ago(synchronized(s) { s.lastSeenMs })}"
                else -> "na rede"
            }
            lines += if (name != null) "$name ($ip) - $status" else "$ip - $status"
        }

        // Peers P2P sem IP conhecido: so entram se tiverem nome ou MAC util.
        for (p in peers) {
            val mac = p.mac?.lowercase()?.takeIf { it.isNotBlank() }
            if (mac != null && mac in matchedMacs) continue
            val name = p.name?.takeIf { it.isNotBlank() }
            when {
                name != null && mac != null -> lines += "$name ($mac)"
                name != null -> lines += name
                mac != null -> lines += "dispositivo $mac"
                // nome e MAC vazios: ignora, e exatamente o bug das virgulas.
            }
        }

        // Grupo diz que ha clientes mas nenhuma fonte identifica: conta, sem virgulas.
        if (lines.isEmpty() && peers.isNotEmpty()) {
            lines += "${peers.size} dispositivo(s) conectado(s), aguardando trafego para identificar"
        }
        return lines
    }

    private fun ago(atMs: Long): String {
        val sec = ((System.currentTimeMillis() - atMs) / 1000).coerceAtLeast(0)
        return when {
            sec < 60 -> "agora ha pouco"
            sec < 3600 -> "ha ${sec / 60} min"
            else -> "ha ${sec / 3600} h"
        }
    }

    private fun ipKey(ip: String): Long =
        ip.split('.').fold(0L) { acc, part -> acc * 256 + (part.toLongOrNull() ?: 0L) }

    /** /proc/net/arp: "IP HWtype Flags MAC Mask Device". Restrito em Android
     *  novo (pode vir vazio/negado) - por isso e so uma das fontes. */
    private fun readArp(prefix: String, hostIp: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        runCatching {
            File("/proc/net/arp").readLines().drop(1).forEach { line ->
                val f = line.trim().split(Regex("\\s+"))
                if (f.size < 4) return@forEach
                val (ip, flags, mac) = Triple(f[0], f[2], f[3])
                if (flags == "0x0" || mac == "00:00:00:00:00:00") return@forEach
                if (ip == hostIp) return@forEach
                if (prefix.isNotEmpty() && !ip.startsWith("$prefix.")) return@forEach
                out[ip] = mac
            }
        }
        return out
    }

    /** Leases dnsmasq ("expira MAC IP nome *"), se o caminho for legivel. */
    private fun readDhcpLeases(prefix: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val paths = listOf(
            "/data/misc/dhcp/dnsmasq.leases",
            "/data/misc/wifi/dnsmasq.leases",
            "/data/misc/dhcp/dhcpcd.leases",
        )
        for (path in paths) {
            runCatching {
                File(path).readLines().forEach { line ->
                    val f = line.trim().split(Regex("\\s+"))
                    if (f.size < 4) return@forEach
                    val ip = f[2]; val name = f[3]
                    if (prefix.isNotEmpty() && !ip.startsWith("$prefix.")) return@forEach
                    if (name.isNotBlank() && name != "*") out[ip] = name
                }
            }
            if (out.isNotEmpty()) break
        }
        return out
    }
}
