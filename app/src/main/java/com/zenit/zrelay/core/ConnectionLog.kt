package com.zenit.zrelay.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

data class LogEntry(
    val time: String,
    val protocol: String,
    val target: String,
    val detail: String,
    val ok: Boolean,
)

/**
 * Ultimas conexoes do proxy, para diagnostico na tela. Sem conteudo nem
 * credenciais. Pode ser desligado (toggle na tela, persistido em Prefs):
 * desligado, add() retorna na hora - nada e gravado nem renderizado, e o
 * caminho quente do relay nao paga formatacao, lista nova nem recomposicao.
 * Contadores de trafego (TrafficStats) funcionam independente do log.
 */
object ConnectionLog {
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries

    @Volatile var enabled: Boolean = true

    /** Teto de entradas retidas: Free basico, Pro completo (Entitlements). */
    @Volatile var maxEntries: Int = 100

    // DateTimeFormatter e thread-safe (SimpleDateFormat compartilhado nao era:
    // add() e chamado de dezenas de threads do relay ao mesmo tempo).
    private val fmt = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun add(protocol: String, target: String, detail: String, ok: Boolean = true) {
        if (!enabled) return
        val entry = LogEntry(LocalTime.now().format(fmt), protocol, target, detail, ok)
        _entries.update { (listOf(entry) + it).take(maxEntries) }
    }

    fun clear() { _entries.value = emptyList() }
}
