package com.zenit.zrelay.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class HotspotState(
    val running: Boolean = false,
    val ssid: String = "",
    val passphrase: String = "",
    val hostIp: String = "192.168.49.1",
    val proxyPort: Int = 8282,
    val clients: List<String> = emptyList(),
    val bytesUp: Long = 0,
    val bytesDown: Long = 0,
    val activeConnections: Int = 0,
    val status: String = "Parado",
    val waStatus: String = "",
    val error: String? = null,
)

object HotspotStateHolder {
    private val _state = MutableStateFlow(HotspotState())
    val state: StateFlow<HotspotState> = _state
    fun update(transform: (HotspotState) -> HotspotState) = _state.update(transform)
}
