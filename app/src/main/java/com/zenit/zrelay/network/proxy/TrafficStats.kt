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
    fun connectionOpened() { active.incrementAndGet(); total.incrementAndGet(); publish() }
    fun connectionClosed() { active.decrementAndGet(); publish() }
    fun addUp(n: Int) { up.addAndGet(n.toLong()) }
    fun addDown(n: Int) { down.addAndGet(n.toLong()) }
    fun publish() = _flow.update { Stats(up.get(), down.get(), active.get(), total.get()) }
}
