package com.zenit.zrelay.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Tier { FREE, PRO }

/** Origem do tier atual: compra real, desbloqueio de teste ou padrao. */
enum class TierSource { PURCHASE, TEST, DEFAULT }

/**
 * Modulo unico de entitlements Free/Pro. TODOS os limites vivem aqui como
 * constantes nomeadas e UI/proxies consultam este objeto - nada de
 * `if (pro)` espalhado pelo codigo.
 *
 * Free: hotspot + proxy generico de verdade, com tetos (1 cliente,
 * sessoes de 30 min renovaveis, WhatsApp so chat, log basico).
 * Pro: sem tetos, WhatsApp completo, SOCKS5 com usuario/senha,
 * estatisticas por cliente, log completo exportavel.
 *
 * Padrao ao atualizar da v1.4: Pro de TESTE ativo (quem ja usava com
 * varios clientes nao e bloqueado de surpresa). Antes de publicar,
 * remover o desbloqueio de teste e ligar o Play Billing real
 * (ver Billing.kt e o README).
 */
object Entitlements {
    // ---- Limites e preco (um lugar so) ----
    const val MAX_CLIENTS_FREE = 1
    const val SESSION_FREE_MINUTES = 30
    const val SESSION_WARNING_MINUTES = 5
    const val LOG_LIMIT_FREE = 20
    const val LOG_LIMIT_PRO = 100
    const val PRICE_TEXT = "R$ 29,90"          // compra unica, texto configuravel
    const val PRODUCT_ID = "zrelay_pro"        // produto in-app no Play Console

    private val _tier = MutableStateFlow(Tier.PRO)
    val tier: StateFlow<Tier> = _tier
    private val _source = MutableStateFlow(TierSource.DEFAULT)
    val source: StateFlow<TierSource> = _source

    /** Aviso do ultimo bloqueio (cliente alem do limite, midia no Free...). */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice

    // ---- Sessao Free ----
    private val _sessionEndsAtMs = MutableStateFlow<Long?>(null)
    val sessionEndsAtMs: StateFlow<Long?> = _sessionEndsAtMs
    private val _sessionPaused = MutableStateFlow(false)
    val sessionPaused: StateFlow<Boolean> = _sessionPaused

    @Volatile private var prefs: Prefs? = null
    @Volatile var socksUser: String = ""
        private set
    @Volatile var socksPass: String = ""
        private set

    val isPro: Boolean get() = _tier.value == Tier.PRO
    val maxClients: Int get() = if (isPro) Int.MAX_VALUE else MAX_CLIENTS_FREE
    val waMediaAllowed: Boolean get() = isPro
    val logLimit: Int get() = if (isPro) LOG_LIMIT_PRO else LOG_LIMIT_FREE
    val perClientStats: Boolean get() = isPro
    val socksAuthConfigurable: Boolean get() = isPro
    val logExportable: Boolean get() = isPro

    /** Credenciais SOCKS5 exigidas: so no Pro e so se configuradas. */
    fun requiredSocksCredentials(): Pair<String, String>? =
        if (isPro && socksUser.isNotBlank()) socksUser to socksPass else null

    fun init(context: Context) {
        val p = Prefs(context.applicationContext)
        prefs = p
        socksUser = p.socksUser
        socksPass = p.socksPass
        val saved = p.tierName
        if (saved == null) {
            // Primeira execucao desta versao (instalacao nova ou update da
            // v1.4): Pro de teste ativo para nao bloquear quem ja usa.
            setTier(Tier.PRO, TierSource.TEST)
        } else {
            _tier.value = runCatching { Tier.valueOf(saved) }.getOrDefault(Tier.FREE)
            _source.value = runCatching { TierSource.valueOf(p.tierSourceName ?: "") }
                .getOrDefault(TierSource.DEFAULT)
            applyTierSideEffects()
        }
    }

    fun setTier(tier: Tier, source: TierSource) {
        _tier.value = tier
        _source.value = source
        prefs?.let { it.tierName = tier.name; it.tierSourceName = source.name }
        applyTierSideEffects()
        if (tier == Tier.PRO) {
            // Pro nao tem sessao: despausa na hora, sem reconectar ninguem.
            _sessionPaused.value = false
            _sessionEndsAtMs.value = null
        }
    }

    private fun applyTierSideEffects() {
        ConnectionLog.maxEntries = logLimit
    }

    fun setSocksCredentials(user: String, pass: String) {
        socksUser = user; socksPass = pass
        prefs?.let { it.socksUser = user; it.socksPass = pass }
    }

    fun postNotice(text: String) { _notice.value = text }
    fun clearNotice() { _notice.value = null }

    // ---- Sessao Free de 30 min ----

    /** Chamado ao ligar o hotspot. No Pro nao faz nada. */
    fun onHotspotStarted() {
        if (isPro) { _sessionPaused.value = false; _sessionEndsAtMs.value = null; return }
        _sessionPaused.value = false
        _sessionEndsAtMs.value = System.currentTimeMillis() + SESSION_FREE_MINUTES * 60_000L
    }

    fun onHotspotStopped() {
        _sessionPaused.value = false
        _sessionEndsAtMs.value = null
    }

    /** Renova +30 min e despausa; hotspot e clientes seguem conectados. */
    fun renewSession() {
        if (isPro) return
        _sessionPaused.value = false
        _sessionEndsAtMs.value = System.currentTimeMillis() + SESSION_FREE_MINUTES * 60_000L
        ConnectionLog.add("Sessao Free", "renovacao",
            "sessao renovada por mais $SESSION_FREE_MINUTES min")
        clearNotice()
    }

    /**
     * Tick de 1 s do servico: expira a sessao Free pausando os proxies
     * (hotspot continua de pe). Retorna true se acabou de pausar.
     */
    fun tickSession(): Boolean {
        if (isPro || _sessionPaused.value) return false
        val ends = _sessionEndsAtMs.value ?: return false
        if (System.currentTimeMillis() < ends) return false
        _sessionPaused.value = true
        ConnectionLog.add("Sessao Free", "expirada",
            "proxies pausados apos $SESSION_FREE_MINUTES min - toque em Renovar no app",
            ok = false)
        postNotice("Sessao Free expirada: proxies pausados. Toque em " +
            "\"Renovar +$SESSION_FREE_MINUTES min\" ou ative o Pro.")
        return true
    }

    fun sessionRemainingMs(): Long? {
        if (isPro) return null
        if (_sessionPaused.value) return 0L
        val ends = _sessionEndsAtMs.value ?: return null
        return (ends - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    /** Proxies devem recusar conexoes novas agora? (sessao Free pausada) */
    val proxiesPaused: Boolean get() = !isPro && _sessionPaused.value
}
