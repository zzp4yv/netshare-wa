package com.zenit.zrelay.core

import android.app.Activity

/**
 * Fronteira de billing. A UI fala so com esta interface; trocar a
 * implementacao de teste pela do Google Play Billing nao muda a tela
 * nem os entitlements.
 *
 * Para publicar (passo a passo completo no README):
 *  1. Play Console > Monetizar > Produtos > Produtos no app: criar
 *     produto gerenciado com ID [Entitlements.PRODUCT_ID] ("zrelay_pro"),
 *     preco sugerido R$ 29,90 (compra unica).
 *  2. Adicionar a dependencia com.android.billingclient:billing-ktx
 *     e implementar [PlayBillingRepository] de verdade (BillingClient,
 *     queryProductDetails, launchBillingFlow, acknowledgePurchase,
 *     queryPurchases para restaurar).
 *  3. Trocar [Billing.provider] para PlayBillingRepository e REMOVER
 *     o desbloqueio de teste da tela de upgrade.
 */
interface BillingRepository {
    val productId: String get() = Entitlements.PRODUCT_ID
    val priceText: String get() = Entitlements.PRICE_TEXT

    /** Inicia a compra; em sucesso ativa o Pro via Entitlements. */
    suspend fun purchase(activity: Activity): Result<Unit>

    /** Restaura compra anterior (reinstalacao / troca de aparelho). */
    suspend fun restore(activity: Activity): Result<Boolean>
}

/**
 * Implementacao de TESTE, enquanto nao ha produto no Play Console.
 * Ativa o Pro localmente e deixa claro na UI que e teste.
 * REMOVER antes de publicar.
 */
object TestBillingRepository : BillingRepository {
    override suspend fun purchase(activity: Activity): Result<Unit> {
        Entitlements.setTier(Tier.PRO, TierSource.TEST)
        return Result.success(Unit)
    }

    override suspend fun restore(activity: Activity): Result<Boolean> {
        val wasPro = Entitlements.isPro
        if (!wasPro) Entitlements.setTier(Tier.PRO, TierSource.TEST)
        return Result.success(true)
    }
}

/**
 * Esqueleto do Play Billing real. Sem a dependencia do BillingClient
 * ainda (build offline / produto nao criado), purchase/restore falham
 * com mensagem clara em vez de fingir sucesso.
 */
object PlayBillingRepository : BillingRepository {
    override suspend fun purchase(activity: Activity): Result<Unit> =
        Result.failure(IllegalStateException(
            "Play Billing ainda nao conectado: crie o produto " +
            "${Entitlements.PRODUCT_ID} no Play Console e implemente " +
            "PlayBillingRepository (ver README)."))

    override suspend fun restore(activity: Activity): Result<Boolean> =
        Result.failure(IllegalStateException(
            "Play Billing ainda nao conectado (ver README)."))
}

object Billing {
    /** Trocar para PlayBillingRepository ao publicar. */
    var provider: BillingRepository = TestBillingRepository
    val isTestMode: Boolean get() = provider === TestBillingRepository
}
