package io.github.sheikhmehraann.onepeek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionPolicyTest {
    private fun record(
        orderId: String = "SOP.1111-2222-3333-44444",
        packageName: String = SubscriptionPolicy.GOOGLE_ONE_PACKAGE,
        products: List<String> = listOf("g1.2tb.ai.subs_variant"),
        purchaseToken: String = "tok_active_1",
        purchaseState: Int = SubscriptionRecord.STATE_PURCHASED,
        isAutoRenewing: Boolean = true,
        isAcknowledged: Boolean = true,
        purchaseTime: Long = 1_700_000_000_000L,
    ): SubscriptionRecord = SubscriptionRecord(
        orderId = orderId,
        packageName = packageName,
        products = products,
        purchaseToken = purchaseToken,
        purchaseState = purchaseState,
        isAutoRenewing = isAutoRenewing,
        isAcknowledged = isAcknowledged,
        purchaseTime = purchaseTime,
    )

    @Test
    fun selectsAutoRenewingNonUltraUpgradeSourcesAndRegularMonthlyOffers() {
        val ultra = setOf("g1.20tb.v2", "g1.ai.pro")
        val pro = record(purchaseToken = "tok_pro")
        val canceled = record(purchaseToken = "tok_off", isAutoRenewing = false)
        val already = record(purchaseToken = "tok_ultra", products = listOf("g1.ai.pro"))
        val pending = record(purchaseToken = "tok_pend", purchaseState = SubscriptionRecord.STATE_PENDING)
        assertEquals(listOf(pro), SubscriptionPolicy.findUpgradeSources(listOf(pro, canceled, already, pending), ultra))

        val monthly = OfferPhase(249_990_000L, "$249.99", "P1M", 0, OfferPhase.RECURRENCE_INFINITE)
        assertTrue(SubscriptionPolicy.isRegularMonthlyPaid(listOf(monthly)))
        assertFalse(SubscriptionPolicy.isRegularMonthlyPaid(listOf(monthly.copy(amountMicros = 0L))))
        assertFalse(SubscriptionPolicy.isRegularMonthlyPaid(listOf(monthly.copy(billingPeriod = "P1Y"))))
        assertFalse(SubscriptionPolicy.isRegularMonthlyPaid(listOf(monthly.copy(amountMicros = 0L, billingPeriod = "P1M"), monthly)))
        assertFalse(SubscriptionPolicy.isRegularMonthlyPaid(emptyList()))
    }

    @Test
    fun acceptsOnlyAcknowledgedPurchasedGoogleOneSubscriptionsForReplacement() {
        assertTrue(SubscriptionPolicy.isReplaceable(record()))
        assertFalse(SubscriptionPolicy.isReplaceable(record(isAcknowledged = false)))
        assertFalse(SubscriptionPolicy.isReplaceable(record(purchaseState = SubscriptionRecord.STATE_PENDING)))
        assertFalse(SubscriptionPolicy.isReplaceable(record(packageName = "com.example.other")))
        assertFalse(SubscriptionPolicy.isReplaceable(record(purchaseToken = "")))
        assertFalse(SubscriptionPolicy.isReplaceable(record(products = emptyList())))
    }

    @Test
    fun detectsConflictsForActiveOrPendingGoogleOnePlans() {
        val activeDifferent = listOf(record(products = listOf("g1.100gb")))
        assertTrue(SubscriptionPolicy.hasConflictForNewPurchase(activeDifferent, "g1.5tb.ai.12months_eft"))

        val canceledDifferent = listOf(record(products = listOf("g1.100gb"), isAutoRenewing = false))
        assertTrue(SubscriptionPolicy.hasConflictForNewPurchase(canceledDifferent, "g1.5tb.ai.12months_eft"))

        val canceledSame = listOf(record(products = listOf("g1.5tb.ai.12months_eft"), isAutoRenewing = false))
        assertFalse(SubscriptionPolicy.hasConflictForNewPurchase(canceledSame, "g1.5tb.ai.12months_eft"))

        val pendingSame = listOf(
            record(
                products = listOf("g1.5tb.ai.12months_eft"),
                purchaseState = SubscriptionRecord.STATE_PENDING,
                isAutoRenewing = true,
                isAcknowledged = false,
            ),
        )
        assertTrue(SubscriptionPolicy.hasConflictForNewPurchase(pendingSame, "g1.5tb.ai.12months_eft"))

        val otherApp = listOf(record(packageName = "com.other.app"))
        assertFalse(SubscriptionPolicy.hasConflictForNewPurchase(otherApp, "g1.5tb.ai.12months_eft"))
    }

    @Test
    fun filtersReplaceableAndMatchesUnchangedSubscription() {
        val valid = record(purchaseToken = "tok_1", products = listOf("g1.100gb"))
        val pending = record(purchaseToken = "tok_2", purchaseState = SubscriptionRecord.STATE_PENDING)
        val unack = record(purchaseToken = "tok_3", isAcknowledged = false)

        val replaceable = SubscriptionPolicy.findReplaceable(listOf(valid, pending, unack))
        assertEquals(listOf(valid), replaceable)

        assertTrue(SubscriptionPolicy.isSameSubscription(valid, valid.copy(orderId = "SOP.9999")))
        assertFalse(SubscriptionPolicy.isSameSubscription(valid, valid.copy(purchaseToken = "tok_changed")))
        assertFalse(SubscriptionPolicy.isSameSubscription(valid, valid.copy(isAutoRenewing = false)))
        assertFalse(SubscriptionPolicy.isSameSubscription(valid, valid.copy(products = listOf("g1.2tb"))))
    }

    @Test
    fun detectsPriorPurchaseHistoryBySku() {
        val history = listOf(
            HistoryRecord(products = listOf("g1.5tb.ai.12months_eft"), purchaseTime = 1_700_000_000_000L),
            HistoryRecord(products = listOf("g1.100gb"), purchaseTime = 1_690_000_000_000L),
        )
        assertTrue(SubscriptionPolicy.hasPriorHistoryForSku(history, "g1.5tb.ai.12months_eft"))
        assertFalse(SubscriptionPolicy.hasPriorHistoryForSku(history, "g1.2tb.ai"))
        assertFalse(SubscriptionPolicy.hasPriorHistoryForSku(history, ""))
    }

    @Test
    fun matchesCheckoutRecordsAcrossSingleStackAndRevocationScenarios() {
        val oldSub = record(purchaseToken = "tok_old", products = listOf("g1.100gb"))
        val newStack = record(purchaseToken = "tok_new", products = listOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.12months_eft"))

        val found = SubscriptionPolicy.findCheckoutRecords(
            records = listOf(oldSub, newStack),
            expectedProducts = setOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.12months_eft"),
            baselineTokens = setOf("tok_old"),
        )
        assertEquals(listOf(newStack), found)

        // When the newly purchased order is revoked server-side and only the old baseline plan remains, return empty.
        val afterRevocation = SubscriptionPolicy.findCheckoutRecords(
            records = listOf(oldSub),
            expectedProducts = setOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.12months_eft"),
            baselineTokens = setOf("tok_old"),
        )
        assertTrue(afterRevocation.isEmpty())
    }

    @Test
    fun parsesAndMergesHarvestedHostPurchaseJson() {
        SubscriptionPolicy.clearHarvested()
        val raw = """{"orderId":"SOP.1234-5678","packageName":"com.google.android.apps.subscriptions.red","productId":"g1.2tb.ai.subs_variant","purchaseTime":1700000005000,"purchaseState":0,"purchaseToken":"tok_harvested_1234567890abcdef","autoRenewing":true,"acknowledged":true}"""
        assertTrue(SubscriptionPolicy.recordHarvestedJson(raw))
        val merged = SubscriptionPolicy.mergeWithHarvested(emptyList())
        assertEquals(1, merged.size)
        assertEquals("tok_harvested_1234567890abcdef", merged.first().purchaseToken)
        assertEquals(listOf("g1.2tb.ai.subs_variant"), merged.first().products)
        assertTrue(merged.first().isPurchased)
        assertTrue(merged.first().isAutoRenewing)

        val live = record(purchaseToken = "tok_live_query_1234567890")
        assertEquals(listOf(live), SubscriptionPolicy.mergeWithHarvested(listOf(live)))
        SubscriptionPolicy.clearHarvested()
    }
}
