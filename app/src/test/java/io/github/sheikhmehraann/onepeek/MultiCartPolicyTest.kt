package io.github.sheikhmehraann.onepeek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiCartPolicyTest {
    private fun phase(
        micros: Long,
        period: String,
        cycles: Int = 1,
        recurrence: Int = OfferPhase.RECURRENCE_FINITE,
        currency: String = "USD",
    ): OfferPhase = OfferPhase(
        amountMicros = micros,
        formattedPrice = if (micros == 0L) "$0.00" else "$19.99",
        billingPeriod = period,
        billingCycles = cycles,
        recurrenceMode = recurrence,
        currencyCode = currency,
    )

    private fun item(
        productId: String,
        offerId: String? = "eft",
        basePlanId: String = "monthly",
        offerToken: String = "tok_$productId",
        firstMicros: Long = 0L,
        firstPeriod: String = "P3M",
        recurringPeriod: String = "P1M",
        currency: String = "USD",
        hasInstallment: Boolean = false,
        offerTags: List<String> = listOf("eft", "promotional"),
    ): MultiCartItem = MultiCartItem(
        productId = productId,
        basePlanId = basePlanId,
        offerId = offerId,
        offerToken = offerToken,
        phases = listOf(
            phase(firstMicros, firstPeriod, cycles = 1, recurrence = OfferPhase.RECURRENCE_FINITE, currency = currency),
            phase(19_990_000L, recurringPeriod, cycles = 0, recurrence = OfferPhase.RECURRENCE_INFINITE, currency = currency),
        ),
        hasInstallmentPlan = hasInstallment,
        offerTags = offerTags,
    )

    @Test
    fun validatesMultiSkuCartConstraints() {
        val a = item("g1.2tb.ai.2months_eft", firstPeriod = "P2M")
        val b = item("g1.2tb.ai.12months_ip_75p", firstMicros = 4_990_000L, firstPeriod = "P1M")
        assertNull(MultiCartPolicy.validate(listOf(a, b)))

        assertEquals(MultiCartPolicy.ValidationError.TOO_FEW, MultiCartPolicy.validate(listOf(a)))
        assertEquals(MultiCartPolicy.ValidationError.DUPLICATE_PRODUCT, MultiCartPolicy.validate(listOf(a, a.copy(offerId = "other"))))
        assertEquals(MultiCartPolicy.ValidationError.MISSING_OFFER_TOKEN, MultiCartPolicy.validate(listOf(a, b.copy(offerToken = ""))))
        assertEquals(MultiCartPolicy.ValidationError.NO_PRICING_PHASES, MultiCartPolicy.validate(listOf(a, b.copy(phases = emptyList()))))
        assertEquals(MultiCartPolicy.ValidationError.INSTALLMENT_UNSUPPORTED, MultiCartPolicy.validate(listOf(a, b.copy(hasInstallmentPlan = true))))
        assertEquals(
            MultiCartPolicy.ValidationError.DIFFERENT_RECURRENCE,
            MultiCartPolicy.validate(listOf(a, item("g1.2tb.ai.annual", recurringPeriod = "P1Y"))),
        )
        assertEquals(
            MultiCartPolicy.ValidationError.MIXED_CURRENCIES,
            MultiCartPolicy.validate(listOf(a, item("g1.play.helium", currency = "INR"))),
        )
    }

    @Test
    fun matchesExactTermsAcrossRotatedTokensAndRejectsSilentSwaps() {
        val reviewed = item("g1.2tb.ai.subs_variant", offerId = "12months-eft", firstPeriod = "P1Y")
        val rotated = reviewed.copy(offerToken = "tok_fresh_rotated")
        assertTrue(MultiCartPolicy.termsMatch(reviewed, rotated))
        assertEquals(MultiCartPolicy.cartDigest(listOf(reviewed)), MultiCartPolicy.cartDigest(listOf(rotated)))

        assertFalse(MultiCartPolicy.termsMatch(reviewed, reviewed.copy(offerId = "6months-eft")))
        assertFalse(MultiCartPolicy.termsMatch(reviewed, item("g1.2tb.ai.subs_variant", offerId = "12months-eft", firstPeriod = "P6M")))
        assertFalse(MultiCartPolicy.termsMatch(reviewed, item("g1.2tb.ai.subs_variant", offerId = "12months-eft", firstMicros = 9_990_000L, firstPeriod = "P1Y")))
        assertFalse(MultiCartPolicy.termsMatch(reviewed, item("g1.2tb.ai.subs_variant", offerId = "12months-eft", firstPeriod = "P1Y", currency = "INR")))
    }

    @Test
    fun plansSafeCrossTierMegaCartPreferringExpectedFreeOffersAndConsistentRecurrence() {
        val candidates = listOf(
            item("g1.play.helium", offerId = "eft-1mo", firstPeriod = "P1M"),
            item("g1.play.helium", offerId = "eft-12mo", firstPeriod = "P1Y"),
            item("g1.2tb.ai.subs_variant", offerId = "6months-eft", firstPeriod = "P6M"),
            item("g1.2tb.ai.subs_variant", offerId = "12months-eft", firstPeriod = "P1Y"),
            item("g1.30gb.1month_eft", offerId = "freetrial-fallback", firstPeriod = "P1M"),
            item("g1.2tb.1year_eft", offerId = "freetrial", firstPeriod = "P1Y", recurringPeriod = "P1Y"),
            item("g1.play.2tb.ai", offerId = "eft-3mo", firstPeriod = "P3M", hasInstallment = true),
        )
        val plan = MultiCartPolicy.selectMegaCart(candidates, safe = true)
        // Ordered shortest-to-longest: 30gb (1m), subs_variant (12m), helium (12m); P1Y-recurring & installment excluded.
        assertEquals(listOf(4, 3, 1), plan.selectedIndices)
        assertEquals(listOf("g1.play.2tb.ai", "g1.2tb.1year_eft"), plan.missingProducts)
        assertEquals(listOf("g1.30gb.1month_eft"), plan.fallbackProducts)
        assertNull(MultiCartPolicy.validate(plan.selectedIndices.map(candidates::get)))
    }

    @Test
    fun picksTrueLongestOfferAndSortsMultiLineCheckoutShortestToLongest() {
        val mixed = listOf(
            item("g1.2tb.ai.12months_ip_75p", firstMicros = 4_990_000L, firstPeriod = "P1Y"),
            item("g1.2tb.ai.2months_eft", firstMicros = 0L, firstPeriod = "P2M"),
            item("g1.2tb.ai.subs_variant", offerId = "12months-eft", firstMicros = 0L, firstPeriod = "P1Y"),
            item("g1.play.2tb.ai", offerId = "eft-3mo", firstMicros = 0L, firstPeriod = "P3M"),
        )
        assertEquals(2, MultiCartPolicy.longestOfferIndex(mixed))
        assertEquals(listOf(1, 3, 2, 0), MultiCartPolicy.sortIndicesForMultiLine(mixed))
    }

    @Test
    fun deduplicatesPickerFiltersConflictSkusAndSelectsMinimalSafePair() {
        val scan = listOf(
            item("g1.2tb.ai.subs_variant", offerId = "12months-eft", firstPeriod = "P1Y"),
            item("g1.2tb.ai.subs_variant", offerId = "6months-eft", firstPeriod = "P6M"),
            item("g1.2tb.ai.1month_eft.wb", offerId = "eft-1month", firstPeriod = "P1M"),
            item("g1.2tb.ai.12months_eft.3", offerId = "eft-12months", firstPeriod = "P1Y"),
            item("g1.2tb.ai.15months_eft", offerId = "eft-15months", firstPeriod = "P15M"),
            item("g1.2tb.ai.2months_eft", offerId = "eft-2months", firstPeriod = "P2M"),
            item("g1.play.2tb.ai", offerId = "eft-3mo", firstPeriod = "P3M"),
            item("g1.2tb.ai.12months_eft", offerId = "eft-12months", firstPeriod = "P1Y"),
            item("g1.2tb.ai.annual.1month_eft", offerId = "eft-1month", firstPeriod = "P4W3D", recurringPeriod = "P1Y"),
        )
        val picker = MultiCartPolicy.selectPickerIndices(scan)
        // Deduped by productId, P1M-only, 15m excluded, clean core SKUs before winback (.wb), OEM (.3), and subs_variant.
        assertEquals(
            listOf(
                "g1.2tb.ai.2months_eft",
                "g1.play.2tb.ai",
                "g1.2tb.ai.12months_eft",
                "g1.2tb.ai.1month_eft.wb",
                "g1.2tb.ai.12months_eft.3",
                "g1.2tb.ai.subs_variant",
            ),
            picker.map { scan[it].productId },
        )
        val pickedItems = picker.map(scan::get)
        val clean = MultiCartPolicy.stripConflictIndices(pickedItems)
        assertEquals(
            listOf(
                "g1.2tb.ai.2months_eft",
                "g1.play.2tb.ai",
                "g1.2tb.ai.12months_eft",
            ),
            clean.map { pickedItems[it].productId },
        )
        assertTrue(MultiCartPolicy.isWinbackSku("g1.2tb.ai.1month_eft.wb"))
        assertFalse(MultiCartPolicy.isWinbackSku("g1.2tb.ai.1month_eft"))
        assertFalse(item("g1.2tb.ai.1month_eft.wb", offerId = "eft-1month", firstPeriod = "P1M", offerTags = emptyList()).isOpenUnrestricted)
        val pair = MultiCartPolicy.minimalSafePairIndices(pickedItems)
        assertEquals(listOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.12months_eft"), pair.map { pickedItems[it].productId })
        assertEquals(listOf(3, 4, 5), MultiCartPolicy.secondHalfIndices(pickedItems))

        val p1yPicker = MultiCartPolicy.selectPickerIndices(scan, targetRecurringPeriod = "P1Y")
        assertEquals(listOf("g1.2tb.ai.annual.1month_eft"), p1yPicker.map { scan[it].productId })
    }

    @Test
    fun prioritizesOpenUnrestrictedOffersAndValidatesLivePools() {
        assertEquals(17, MultiCartPolicy.liveAllP1yTrialSkus.size)
        assertEquals(22, MultiCartPolicy.liveProP1mTrialSkus.size)
        assertTrue(MultiCartPolicy.liveAllP1mTrialSkus.contains("g1.2tb.ai.12months_eft.3"))
        assertTrue(MultiCartPolicy.liveAllP1yTrialSkus.contains("g1.10tb.annual.1month_eft"))

        val scan = listOf(
            item("g1.2tb.ai.12months_eft", offerId = "eft-12months", firstPeriod = "P1Y", offerTags = listOf("eft", "promotional")),
            item("g1.2tb.subs_variant", offerId = "6months-eft", firstPeriod = "P6M", offerTags = emptyList()),
            item("g1.2tb.3months_eft", offerId = "freetrial", firstPeriod = "P3M", offerTags = emptyList()),
        )
        val picker = MultiCartPolicy.selectPickerIndices(scan)
        val pickedItems = picker.map(scan::get)
        assertEquals(
            listOf("g1.2tb.3months_eft", "g1.2tb.subs_variant", "g1.2tb.ai.12months_eft"),
            pickedItems.map { it.productId },
        )
        val openIndices = MultiCartPolicy.openOnlyIndices(pickedItems)
        assertEquals(listOf("g1.2tb.3months_eft", "g1.2tb.subs_variant"), openIndices.map { pickedItems[it].productId })

        val probeScan = listOf(
            item("g1.2tb.ai.1month_eft.wb", offerId = "eft-1mo", firstPeriod = "P1M"),
            item("g1.2tb.ai.12months_eft.3", offerId = "eft-12months", firstPeriod = "P1Y"),
            item("g1.2tb.ai.subs_variant", offerId = "12months-eft", firstPeriod = "P1Y"),
            item("g1.2tb.ai.subs_variant", offerId = "6months-eft-ss-2026", firstPeriod = "P6M"),
            item("g1.2tb.ai.subs_variant", offerId = "6months-eft", firstPeriod = "P6M"),
            item("g1.2tb.ai.subs_variant", offerId = "6months-eft-2", firstPeriod = "P6M"),
            item("g1.2tb.ai.6months_eft", offerId = "eft-6months", firstPeriod = "P6M"),
            item("g1.play.2tb.ai", offerId = "eft-3mo", firstPeriod = "P3M"),
            item("g1.2tb.ai.1month_eft", offerId = "eft-1month", firstPeriod = "P1M"),
        )
        val probeOrder = MultiCartPolicy.orderForEligibilityProbe(probeScan)
        assertEquals(
            listOf(
                "g1.2tb.ai.6months_eft:eft-6months",
                "g1.2tb.ai.subs_variant:6months-eft",
                "g1.2tb.ai.subs_variant:6months-eft-2",
                "g1.2tb.ai.subs_variant:6months-eft-ss-2026",
                "g1.2tb.ai.subs_variant:12months-eft",
                "g1.play.2tb.ai:eft-3mo",
                "g1.2tb.ai.1month_eft:eft-1month",
                "g1.2tb.ai.12months_eft.3:eft-12months",
            ),
            probeOrder.map { "${probeScan[it].productId}:${probeScan[it].offerId}" },
        )
        val sixMonthPicker = MultiCartPolicy.selectPickerIndices(probeScan, onlySixMonthOffers = true)
        assertEquals(
            listOf("g1.2tb.ai.6months_eft:eft-6months", "g1.2tb.ai.subs_variant:6months-eft"),
            sixMonthPicker.map { "${probeScan[it].productId}:${probeScan[it].offerId}" },
        )
    }
}
