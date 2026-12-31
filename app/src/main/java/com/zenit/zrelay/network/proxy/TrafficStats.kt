package com.zenit.zrelay.network.proxy

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class Stats(val bytesUp: Long = 0, val bytesDown: Long = 0,
                 val activeConnections: Int = 0, val totalConnections: Long = 0)

class TrafficStats {
    private val up = AtomicLong(0); private val down = AtomicLong(0)
    private val active = AtomicInteger(0); private val total = AtomicLong(0)
    private val _flow = MutableStateFlow(Stats())
    val flow: StateFlow<Stats> = _flow
    // Sem publish a cada abertura/fechamento: com dezenas de conexoes por
    // segundo isso recompunha a tela inteira sem parar. O ProxyServer
    // publica 1x/s e so quando algo mudou.
    fun connectionOpened() { active.incrementAndGet(); total.incrementAndGet() }
    fun connectionClosed() { active.decrementAndGet() }
    fun addUp(n: Int) { up.addAndGet(n.toLong()) }
    fun addDown(n: Int) { down.addAndGet(n.toLong()) }
    fun publish() {
        val next = Stats(up.get(), down.get(), active.get(), total.get())
        _flow.update { if (it == next) it else next }
    }
}
