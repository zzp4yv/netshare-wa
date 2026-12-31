package com.zenit.zrelay.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val time: String,
    val protocol: String,
    val target: String,
    val detail: String,
    val ok: Boolean,
)

/** Ultimas conexoes do proxy, para diagnostico na tela. Sem conteudo nem credenciais. */
object ConnectionLog {
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun add(protocol: String, target: String, detail: String, ok: Boolean = true) {
        val entry = LogEntry(fmt.format(Date()), protocol, target, detail, ok)
        _entries.update { (listOf(entry) + it).take(100) }
    }

    fun clear() { _entries.value = emptyList() }
}
