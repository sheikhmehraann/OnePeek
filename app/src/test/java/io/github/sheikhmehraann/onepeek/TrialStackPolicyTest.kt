package io.github.sheikhmehraann.onepeek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialStackPolicyTest {
    private fun candidate(
        productId: String,
        period: String,
        offerId: String? = "eft",
        offerToken: String = "tok_$productId",
        micros: Long = 0L,
        recurringPeriod: String = "P1M",
        isAutoRenewing: Boolean = true,
        hasInstallmentPlan: Boolean = false,
        offerTags: List<String> = emptyList(),
    ): TrialStackCandidate = TrialStackCandidate(
        productId = productId,
        offerId = offerId,
        basePlanId = "monthly",
        offerToken = offerToken,
        period = period,
        firstPhaseAmountMicros = micros,
        months = TrialStackPolicy.periodToMonths(period),
        recurringPeriod = recurringPeriod,
        isAutoRenewing = isAutoRenewing,
        hasInstallmentPlan = hasInstallmentPlan,
        offerTags = offerTags,
    )

    @Test
    fun enforcesSameRecurringPeriodExcludesP15mPrepaidInstallmentAndDefaultsToCore7() {
        val input = listOf(
            candidate("g1.2tb.ai.12months_eft", "P1Y", offerId = "12months-eft-pixel-2026", offerToken = "tok_pixel"),
            candidate("g1.2tb.ai.12months_eft", "P1Y", offerId = "eft-12months", offerToken = "tok_generic"),
            candidate("g1.2tb.ai.15months_eft", "P15M"),
            candidate("g1.2tb.ai.1y3m", "P1Y3M"),
            candidate("g1.2tb.ai.2months_eft", "P2M"),
            candidate("g1.play.2tb.ai", "P3M"),
            candidate("g1.play.2tb.ai.student", "P1Y"),
            candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft", offerToken = "tok_6m_p1m", recurringPeriod = "P1M"),
            candidate("g1.2tb.ai.subs_variant", "P1Y", offerId = "12months-annual", offerToken = "tok_12m_p1y", recurringPeriod = "P1Y"),
            candidate("g1.annual.only", "P6M", recurringPeriod = "P1Y"),
            candidate("g1.prepaid.sku", "P1M", isAutoRenewing = false),
            candidate("g1.installment.sku", "P1M", hasInstallmentPlan = true),
            candidate("g1.paid.sku", "P1M", micros = 1_990_000L),
            candidate("g1.empty.token", "P1M", offerToken = ""),
        )

        val selection = TrialStackPolicy.select(input)

        assertEquals("P1M", selection.targetRecurringPeriod)
        assertEquals(
            listOf(
                "g1.2tb.ai.2months_eft",
                "g1.play.2tb.ai",
                "g1.2tb.ai.subs_variant",
                "g1.2tb.ai.12months_eft",
                "g1.play.2tb.ai.student",
            ),
            selection.included.map { it.productId },
        )
        assertEquals(
            "tok_generic",
            selection.included.first { it.productId == "g1.2tb.ai.12months_eft" }.offerToken,
        )
        assertEquals(
            "tok_6m_p1m",
            selection.included.first { it.productId == "g1.2tb.ai.subs_variant" }.offerToken,
        )
        assertEquals(
            setOf("g1.2tb.ai.2months_eft", "g1.play.2tb.ai", "g1.2tb.ai.12months_eft"),
            selection.defaultSelectedProductIds,
        )
        assertFalse("g1.play.2tb.ai.student" in selection.defaultSelectedProductIds)
        assertFalse("g1.2tb.ai.subs_variant" in selection.defaultSelectedProductIds)
        assertEquals(
            listOf("g1.2tb.ai.15months_eft", "g1.2tb.ai.1y3m"),
            selection.excludedRiskyLong.map { it.productId },
        )
        assertTrue(selection.excludedIncompatible.any { it.contains("g1.annual.only") && it.contains("P1Y != P1M") })
        assertTrue(selection.excludedIncompatible.any { it.contains("g1.prepaid.sku") })
        assertTrue(selection.excludedIncompatible.any { it.contains("g1.installment.sku") })
    }

    @Test
    fun partitionsMixedScanTrialsIntoSameTierGroupsAndComputesBisectPresets() {
        val input = listOf(
            candidate("g1.2tb.ai.2months_eft", "P2M"),
            candidate("g1.play.2tb.ai", "P3M"),
            candidate("g1.2tb.ai.6months_eft", "P6M"),
            candidate("g1.2tb.ai.12months_eft", "P1Y"),
            candidate("g1.2tb.ai.18months_eft", "P18M"),
            candidate("g1.play.helium", "P1Y"),
            candidate("g1.helium.3months_eft", "P3M"),
            candidate("g1.2tb.1year_eft", "P1Y"),
            candidate("g1.2tb.3months_eft", "P3M"),
            candidate("g1.100gb.1month_eft", "P1M"),
        )

        val groups = TrialStackPolicy.partitionByFamily(input)
        assertEquals(
            listOf(
                TrialTierFamily.AI_PRO,
                TrialTierFamily.AI_PLUS_HELIUM,
                TrialTierFamily.STORAGE_2TB,
                TrialTierFamily.STORAGE_100GB,
            ),
            groups.map { it.family },
        )

        val aiProItems = groups.first().selection.included
        assertEquals(listOf("g1.2tb.ai.18months_eft"), groups.first().selection.excludedRiskyLong.map { it.productId })
        assertEquals(setOf("g1.2tb.ai.12months_eft"), TrialStackPolicy.longestOnly(aiProItems))
        assertEquals(setOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.12months_eft"), TrialStackPolicy.minimalPair(aiProItems))
        assertEquals(setOf("g1.2tb.ai.2months_eft", "g1.play.2tb.ai"), TrialStackPolicy.firstHalf(aiProItems))
        assertEquals(setOf("g1.2tb.ai.6months_eft", "g1.2tb.ai.12months_eft"), TrialStackPolicy.secondHalf(aiProItems))
        assertEquals(
            setOf("g1.2tb.ai.2months_eft", "g1.play.2tb.ai", "g1.2tb.ai.6months_eft"),
            TrialStackPolicy.withoutLongest(aiProItems),
        )
    }

    @Test
    fun parsesCompoundAndStandardIsoPeriodsAndAllTierListSize() {
        assertEquals(12.0, TrialStackPolicy.periodToMonths("P1Y"), 0.001)
        assertEquals(15.0, TrialStackPolicy.periodToMonths("P15M"), 0.001)
        assertTrue(TrialStackPolicy.periodToMonths("P13W1D") in 3.0..3.1)
        assertEquals(0.0, TrialStackPolicy.periodToMonths("invalid"), 0.001)
        assertEquals(19, TrialStackPolicy.candidateSkus.distinct().size)
        assertTrue("g1.2tb.ai.15months_eft" in TrialStackPolicy.candidateSkus)
        assertEquals(37, TrialStackPolicy.allTierCandidateSkus.size)
    }

    @Test
    fun excludesBoth15mAnd18mByDefaultAndSupportsOptInWithoutAutoSelectingOverCore() {
        val mixed = listOf(
            candidate("g1.2tb.ai.2months_eft", "P2M"),
            candidate("g1.2tb.ai.12months_eft", "P1Y"),
            candidate("g1.2tb.ai.15months_eft", "P15M"),
            candidate("g1.2tb.ai.18months_eft", "P18M"),
            candidate("g1.2tb.ai.1y6m", "P1Y6M"),
        )
        val defaultSel = TrialStackPolicy.select(mixed)
        assertEquals(
            listOf("g1.2tb.ai.15months_eft", "g1.2tb.ai.18months_eft", "g1.2tb.ai.1y6m"),
            defaultSel.excludedRiskyLong.map { it.productId },
        )
        assertFalse(defaultSel.included.any { it.productId == "g1.2tb.ai.15months_eft" || it.productId == "g1.2tb.ai.18months_eft" })
        assertEquals(setOf("g1.2tb.ai.12months_eft"), TrialStackPolicy.longestOnly(defaultSel.included))

        val optInSel = TrialStackPolicy.select(mixed, includeRiskyLong = true)
        assertTrue(optInSel.excludedRiskyLong.isEmpty())
        assertEquals(
            listOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.12months_eft", "g1.2tb.ai.15months_eft", "g1.2tb.ai.18months_eft", "g1.2tb.ai.1y6m"),
            optInSel.included.map { it.productId },
        )
        assertEquals(setOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.12months_eft"), optInSel.defaultSelectedProductIds)

        val p15mOnly = listOf(candidate("g1.2tb.ai.15months_eft", "P15M"))
        assertTrue(TrialStackPolicy.partitionByFamily(p15mOnly).isEmpty())
        assertTrue(TrialStackPolicy.hasExcludedRiskyLong(p15mOnly))

        val p15mOnlyOptIn = TrialStackPolicy.partitionByFamily(p15mOnly, includeRiskyLong = true)
        assertEquals(1, p15mOnlyOptIn.size)
        assertEquals(setOf("g1.2tb.ai.15months_eft"), p15mOnlyOptIn.first().selection.defaultSelectedProductIds)
    }

    @Test
    fun prefersGenericOverPartnerOffersAndRefreshesTokens() {
        val scanInput = listOf(
            candidate("g1.2tb.ai.2months_eft", "P2M", offerId = "eft-2months", offerToken = "old_2m"),
            candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft-ss-2026", offerToken = "tok_ss2026"),
            candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft", offerToken = "tok_generic_6m"),
            candidate("g1.2tb.ai.12months_eft", "P1Y", offerId = "eft-12months", offerToken = "old_12m"),
            candidate("g1.2tb.ai.18months_eft", "P18M", offerId = "eft-18months", offerToken = "old_18m"),
        )
        val sel = TrialStackPolicy.select(scanInput)
        assertEquals(setOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.12months_eft"), sel.defaultSelectedProductIds)
        assertFalse("g1.2tb.ai.18months_eft" in sel.included.map { it.productId })
        assertEquals(
            "tok_generic_6m",
            sel.included.first { it.productId == "g1.2tb.ai.subs_variant" }.offerToken,
        )

        val picked = listOf(
            sel.included.first { it.productId == "g1.2tb.ai.subs_variant" },
            sel.included.first { it.productId == "g1.2tb.ai.12months_eft" },
        )
        val freshRequery = listOf(
            candidate("g1.2tb.ai.12months_eft", "P1Y", offerId = "eft-12months", offerToken = "fresh_12m"),
            candidate("g1.2tb.ai.subs_variant", "P1M", offerId = null, offerToken = "paid_only_subs", micros = 19_990_000L),
        )
        val match = TrialStackPolicy.matchFreshCandidates(picked, freshRequery, includeRiskyLong = false)
        assertEquals(listOf("g1.2tb.ai.12months_eft"), match.matched.map { it.productId })
        assertEquals("fresh_12m", match.matched.first().offerToken)
        assertEquals(listOf("g1.2tb.ai.subs_variant"), match.missingProductIds)

        val next = TrialStackPolicy.nextShorterCandidate(sel.included, "g1.2tb.ai.12months_eft")
        assertEquals("g1.2tb.ai.subs_variant", next?.productId)

        assertEquals(17, TrialStackPolicy.safeProCandidateSkus.size)
        assertTrue(TrialStackPolicy.safeProCandidateSkus.size <= SkuCatalog.BATCH_SIZE)
        assertFalse(TrialStackPolicy.P15M_PRODUCT_ID in TrialStackPolicy.safeProCandidateSkus)
        assertFalse(TrialStackPolicy.P18M_PRODUCT_ID in TrialStackPolicy.safeProCandidateSkus)

        val seq = TrialStackPolicy.selectSequentialVariantOffers(
            listOf(
                candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft-2", offerToken = "t3"),
                candidate("g1.2tb.ai.subs_variant", "P1Y", offerId = "12months-eft", offerToken = "t1"),
                candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft-ss-2026", offerToken = "t4"),
                candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft", offerToken = "t2"),
                candidate("g1.2tb.ai.subs_variant", "P1M", offerId = null, offerToken = "t_paid", micros = 19_990_000L),
                candidate("g1.2tb.ai.12months_eft", "P1Y", offerId = "eft-12months", offerToken = "other_sku"),
            ),
        )
        assertEquals(
            listOf("12months-eft", "6months-eft", "6months-eft-2", "6months-eft-ss-2026"),
            seq.map { it.offerId },
        )
    }

    @Test
    fun preservesFirstUnrestrictedOfferAndBuildsUltraOneShotBundle() {
        val multiOfferSameSku = listOf(
            candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft", offerToken = "tok_first_6m"),
            candidate("g1.2tb.ai.subs_variant", "P1Y", offerId = "12months-eft", offerToken = "tok_later_12m"),
            candidate("g1.2tb.ai.2months_eft", "P2M", offerId = "eft-2m", offerToken = "tok_2m"),
        )
        val sel = TrialStackPolicy.select(multiOfferSameSku)
        assertEquals(
            "tok_first_6m",
            sel.included.first { it.productId == "g1.2tb.ai.subs_variant" }.offerToken,
        )
        assertEquals(setOf("g1.2tb.ai.2months_eft"), TrialStackPolicy.shortestOnly(sel.included))

        val bundleInput = listOf(
            candidate("g1.2tb.ai.6months_eft", "P6M", offerToken = "tok_6m"),
            candidate("g1.2tb.ai.2months_eft", "P2M", offerToken = "tok_2m"),
            candidate("g1.2tb.ai.15months_eft", "P15M", offerToken = "tok_15m"),
            candidate("g1.2tb.ai.18months_eft", "P18M", offerToken = "tok_18m"),
            TrialStackCandidate(
                productId = TrialStackPolicy.ULTRA_30TB_PRODUCT_ID,
                offerId = null,
                basePlanId = "monthly",
                offerToken = "tok_ultra_paid",
                period = "P1M",
                firstPhaseAmountMicros = 249_990_000L,
                months = 1.0,
                recurringPeriod = "P1M",
                isAutoRenewing = true,
                phaseCount = 1,
                firstPhaseFormattedPrice = "$249.99",
                currencyCode = "USD",
            ),
        )
        val bundle = TrialStackPolicy.selectUltraBundle(bundleInput, TrialStackPolicy.ULTRA_30TB_PRODUCT_ID)
        assertTrue(bundle != null)
        assertEquals(
            listOf("g1.2tb.ai.2months_eft", "g1.2tb.ai.6months_eft", TrialStackPolicy.ULTRA_30TB_PRODUCT_ID),
            bundle!!.orderedItems.map { it.productId },
        )
        assertEquals("tok_ultra_paid", bundle.ultra.offerToken)
    }

    @Test
    fun detectsRegionsWherePlayBlocksMultiLineSubscriptions() {
        assertEquals("IN", TrialStackPolicy.multiLineUnsupportedRegion("in", listOf("USD")))
        assertEquals("KR", TrialStackPolicy.multiLineUnsupportedRegion("KR", emptyList()))
        assertEquals("IN (INR)", TrialStackPolicy.multiLineUnsupportedRegion(null, listOf("inr")))
        assertEquals("KR (KRW)", TrialStackPolicy.multiLineUnsupportedRegion("", listOf("KRW")))
        assertNull(TrialStackPolicy.multiLineUnsupportedRegion("US", listOf("USD")))
        assertNull(TrialStackPolicy.multiLineUnsupportedRegion("JP", listOf("JPY")))
        assertNull(TrialStackPolicy.multiLineUnsupportedRegion(null, emptyList()))
    }

    @Test
    fun classifiesOfferScanStatesForPartialEmptyAndUnavailableScans() {
        assertEquals(OfferScanState.OBSERVED, TrialStackPolicy.classifyScanState(3, 0, false))
        assertEquals(OfferScanState.PARTIAL, TrialStackPolicy.classifyScanState(3, 2, false))
        assertEquals(OfferScanState.PARTIAL, TrialStackPolicy.classifyScanState(1, 0, true))
        assertEquals(OfferScanState.EMPTY, TrialStackPolicy.classifyScanState(0, 0, false))
        assertEquals(OfferScanState.UNAVAILABLE, TrialStackPolicy.classifyScanState(0, 4, false))
        assertEquals(OfferScanState.UNAVAILABLE, TrialStackPolicy.classifyScanState(0, 0, true))
    }

    @Test
    fun ultraBundleUsesFirstOfferPerProductPreservesTieOrderAndVerifiesDigest() {
        val ultraPaid = TrialStackCandidate(
            productId = TrialStackPolicy.ULTRA_30TB_PRODUCT_ID,
            offerId = null,
            basePlanId = "monthly",
            offerToken = "tok_ultra_1",
            period = "P1M",
            firstPhaseAmountMicros = 249_990_000L,
            months = 1.0,
            recurringPeriod = "P1M",
            isAutoRenewing = true,
            phaseCount = 1,
            firstPhaseFormattedPrice = "$249.99",
            currencyCode = "USD",
        )
        // Paid first offer on g1.2tb.ai.6months_eft must NOT be skipped for a later $0 offer on the same SKU.
        // Equal-duration 3-month trials must keep Google Play's returned order (g1.play.2tb.ai before g1.2tb.ai.3months_eft).
        val reviewedInput = listOf(
            candidate("g1.play.2tb.ai", "P3M", offerId = "eft-3mo", offerToken = "tok_play_3m"),
            candidate("g1.2tb.ai.6months_eft", "P1M", offerId = null, offerToken = "tok_6m_paid", micros = 19_990_000L),
            candidate("g1.2tb.ai.6months_eft", "P6M", offerId = "eft-6months", offerToken = "tok_6m_later_free", micros = 0L),
            candidate("g1.2tb.ai.3months_eft", "P3M", offerId = "eft-3months", offerToken = "tok_3m"),
            candidate("g1.2tb.ai.2months_eft", "P2M", offerId = "eft-2months", offerToken = "tok_2m"),
            ultraPaid,
        )
        val reviewed = TrialStackPolicy.selectUltraBundle(reviewedInput, TrialStackPolicy.ULTRA_30TB_PRODUCT_ID)
        assertTrue(reviewed != null)
        assertEquals(
            listOf(
                "g1.2tb.ai.2months_eft",
                "g1.play.2tb.ai",
                "g1.2tb.ai.3months_eft",
                TrialStackPolicy.ULTRA_30TB_PRODUCT_ID,
            ),
            reviewed!!.orderedItems.map { it.productId },
        )

        // Rotated offerTokens with identical offers must match the reviewed digest.
        val rotatedInput = reviewedInput.map { it.copy(offerToken = "${it.offerToken}_rotated") }
        val rotated = TrialStackPolicy.selectUltraBundle(rotatedInput, TrialStackPolicy.ULTRA_30TB_PRODUCT_ID)
        assertTrue(TrialStackPolicy.matchesReviewedUltraBundle(reviewed, rotated))
        assertEquals(TrialStackPolicy.ultraBundleDigest(reviewed), TrialStackPolicy.ultraBundleDigest(rotated!!))

        // Changing any trial offer, currency, or Ultra price must fail digest verification.
        val changedTrial = TrialStackPolicy.selectUltraBundle(
            reviewedInput.filterNot { it.productId == "g1.2tb.ai.2months_eft" },
            TrialStackPolicy.ULTRA_30TB_PRODUCT_ID,
        )
        assertFalse(TrialStackPolicy.matchesReviewedUltraBundle(reviewed, changedTrial))

        val changedCurrency = TrialStackPolicy.selectUltraBundle(
            reviewedInput.map { if (it.productId == TrialStackPolicy.ULTRA_30TB_PRODUCT_ID) it.copy(currencyCode = "EUR") else it },
            TrialStackPolicy.ULTRA_30TB_PRODUCT_ID,
        )
        assertFalse(TrialStackPolicy.matchesReviewedUltraBundle(reviewed, changedCurrency))
        assertFalse(TrialStackPolicy.matchesReviewedUltraBundle(reviewed, null))
    }

    @Test
    fun ordersSequentialOffersForHeliumAndStorage2tbVariantInIndiaOrder() {
        val heliumSteps = TrialStackPolicy.selectSequentialOffers(
            listOf(
                candidate(TrialStackPolicy.HELIUM_PRODUCT_ID, "P1M", offerId = "eft-1mo", offerToken = "t4"),
                candidate(TrialStackPolicy.HELIUM_PRODUCT_ID, "P6M", offerId = "eft-6mo", offerToken = "t2"),
                candidate(TrialStackPolicy.HELIUM_PRODUCT_ID, "P1Y", offerId = "eft-12mo", offerToken = "t1"),
                candidate(TrialStackPolicy.HELIUM_PRODUCT_ID, "P3M", offerId = "eft-3mo", offerToken = "t3"),
                candidate(TrialStackPolicy.HELIUM_PRODUCT_ID, "P1M", offerId = null, offerToken = "t_paid", micros = 399_000_000L),
            ),
            TrialStackPolicy.HELIUM_PRODUCT_ID,
        )
        assertEquals(listOf("eft-12mo", "eft-6mo", "eft-3mo", "eft-1mo"), heliumSteps.map { it.offerId })

        val storage2tbSteps = TrialStackPolicy.selectSequentialOffers(
            listOf(
                candidate(TrialStackPolicy.STORAGE_2TB_VARIANT_PRODUCT_ID, "P13W1D", offerId = "3months-eft", offerToken = "s2"),
                candidate(TrialStackPolicy.STORAGE_2TB_VARIANT_PRODUCT_ID, "P6M", offerId = "6months-eft", offerToken = "s1"),
            ),
            TrialStackPolicy.STORAGE_2TB_VARIANT_PRODUCT_ID,
        )
        assertEquals(listOf("6months-eft", "3months-eft"), storage2tbSteps.map { it.offerId })
    }

    @Test
    fun extendedTrialPoolsIncludeLiveNumberedEftsAndRefreshRejectsSilentOfferSwaps() {
        assertTrue(TrialStackPolicy.extendedProCandidateSkus.contains("g1.2tb.ai.12months_eft.2"))
        assertTrue(TrialStackPolicy.extendedProCandidateSkus.contains("g1.2tb.ai.12months_eft.4"))
        assertTrue(TrialStackPolicy.extendedProCandidateSkus.contains("g1.2tb.ai.1month_eft.wb"))
        assertFalse(TrialStackPolicy.P15M_PRODUCT_ID in TrialStackPolicy.extendedProCandidateSkus)
        assertFalse(TrialStackPolicy.P18M_PRODUCT_ID in TrialStackPolicy.extendedProCandidateSkus)
        assertTrue(TrialStackPolicy.extendedAllTierCandidateSkus.contains("g1.2tb.subs_variant"))
        assertTrue(TrialStackPolicy.extendedAllTierCandidateSkus.contains("g1.30gb.1month_eft"))

        val reviewed = listOf(
            candidate("g1.2tb.ai.subs_variant", "P1Y", offerId = "12months-eft", offerToken = "old_12m"),
            candidate("g1.2tb.ai.2months_eft", "P2M", offerId = "eft-2months", offerToken = "old_2m"),
        )
        val swappedRefresh = listOf(
            candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft-ss-2026", offerToken = "swapped_6m"),
            candidate("g1.2tb.ai.2months_eft", "P2M", offerId = "eft-2months", offerToken = "fresh_2m"),
        )
        val match = TrialStackPolicy.matchFreshCandidates(reviewed, swappedRefresh, includeRiskyLong = false)
        assertEquals(listOf("g1.2tb.ai.2months_eft"), match.matched.map { it.productId })
        assertEquals("fresh_2m", match.matched.first().offerToken)
        assertEquals(listOf("g1.2tb.ai.subs_variant"), match.missingProductIds)
    }

    @Test
    fun buildsOrderedIndiaSequentialQueueKeepingAllSubsVariantOffersAndDistinctSkus() {
        assertTrue(TrialStackPolicy.extendedProCandidateSkus.contains("g1.2tb.ai.12months_eft.1"))
        assertTrue(TrialStackPolicy.extendedProCandidateSkus.contains("g1.2tb.ai.3months_eft.22"))
        val scan = listOf(
            candidate("g1.play.2tb.ai", "P3M", offerId = "eft-3mo", offerToken = "t_play3m"),
            candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft-2", offerToken = "t_sv6b"),
            candidate("g1.2tb.ai.subs_variant", "P1Y", offerId = "12months-eft", offerToken = "t_sv12"),
            candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft", offerToken = "t_sv6a"),
            candidate("g1.2tb.ai.12months_eft.1", "P1Y", offerId = "eft-12months", offerToken = "t_oem12"),
            candidate("g1.2tb.ai.15months_eft", "P15M", offerId = "eft-15months", offerToken = "t_15m"),
            candidate("g1.play.helium", "P1Y", offerId = "eft-12mo", offerToken = "t_h12"),
            candidate("g1.2tb.ai.12months_ip_75p", "P1M", offerId = "introprice", offerToken = "t_paid", micros = 4_990_000L),
        )
        val queue = TrialStackPolicy.selectSequentialQueue(scan)
        assertEquals(
            listOf(
                "g1.2tb.ai.subs_variant:12months-eft",
                "g1.2tb.ai.subs_variant:6months-eft",
                "g1.2tb.ai.subs_variant:6months-eft-2",
                "g1.2tb.ai.12months_eft.1:eft-12months",
                "g1.play.2tb.ai:eft-3mo",
                "g1.play.helium:eft-12mo",
            ),
            queue.map { "${it.productId}:${it.offerId}" },
        )
        val aiProOnly = TrialStackPolicy.selectSequentialQueue(scan, preferredFamily = TrialTierFamily.AI_PRO)
        assertFalse(aiProOnly.any { it.productId == "g1.play.helium" })
        assertTrue(TrialStackPolicy.isRestrictedOfferMetadata(candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft-flipkart")))
        assertTrue(TrialStackPolicy.isRestrictedOfferMetadata(candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft", offerTags = listOf("paytm-promo"))))
        assertFalse(TrialStackPolicy.isRestrictedOfferMetadata(candidate("g1.2tb.ai.subs_variant", "P1Y", offerId = "12months-eft")))

        assertEquals(TrialTierFamily.ADDON, TrialStackPolicy.tierFamilyOf("g1.youtube_premium_individual_add_on"))
        assertEquals(TrialTierFamily.ADDON, TrialStackPolicy.tierFamilyOf("g1.workspace_addon"))
        assertEquals(TrialTierFamily.ADDON, TrialStackPolicy.tierFamilyOf("g1.play_pass"))
        val addonScan = listOf(
            candidate("g1.youtube_premium_individual_add_on", "P1M", offerId = "eft-1mo", offerToken = "t_yt_free", micros = 0L),
            candidate("g1.workspace_addon", "P1M", offerId = null, offerToken = "t_ws_paid", micros = 2_000_000L),
        )
        val addonQueue = TrialStackPolicy.selectSequentialQueue(addonScan, preferredFamily = TrialTierFamily.ADDON)
        assertEquals(listOf("g1.youtube_premium_individual_add_on"), addonQueue.map { it.productId })

        val indiaMixed = listOf(
            candidate("g1.2tb.ai.subs_variant", "P1Y", offerId = "12months-eft", offerToken = "t_eft12", offerTags = listOf("eft", "genai", "play", "promotional")),
            candidate("g1.2tb.ai.subs_variant", "P6M", offerId = "6months-eft-ss-2026", offerToken = "t_ss2026", offerTags = listOf("eft", "promotional")),
            candidate("g1.2tb.subs_variant", "P6M", offerId = "6months-eft", offerToken = "t_open6", offerTags = emptyList()),
            candidate("g1.2tb.subs_variant", "P13W1D", offerId = "3months-eft", offerToken = "t_sv3", offerTags = listOf("eft", "play", "promotional")),
            candidate("g1.2tb.3months_eft", "P13W1D", offerId = "freetrial", offerToken = "t_open3", offerTags = emptyList()),
            candidate("g1.youtube_premium_individual_add_on", "P1M", offerId = "eft-1mo", offerToken = "t_yt", offerTags = listOf("eft")),
        )
        // Contiguous same-product grouping keeps g1.2tb.subs_variant's 2 offers together and preserves 6months-eft-ss-2026.
        val chainsOnly = TrialStackPolicy.selectSequentialQueue(
            indiaMixed,
            preferUnrestrictedFirst = true,
            stackableChainsOnly = true,
        )
        assertEquals(
            listOf(
                "g1.2tb.subs_variant:6months-eft",
                "g1.2tb.subs_variant:3months-eft",
                "g1.2tb.ai.subs_variant:12months-eft",
                "g1.2tb.ai.subs_variant:6months-eft-ss-2026",
                "g1.youtube_premium_individual_add_on:eft-1mo",
            ),
            chainsOnly.map { "${it.productId}:${it.offerId}" },
        )
        // Active subscription pins its exact product chain to the top and only auto-advances to same-SKU or ADDON.
        val activePinned = TrialStackPolicy.selectSequentialQueue(
            indiaMixed,
            preferUnrestrictedFirst = true,
            activeProductIds = setOf("g1.2tb.ai.subs_variant"),
            stackableChainsOnly = true,
        )
        assertEquals(
            listOf("g1.2tb.ai.subs_variant:12months-eft", "g1.2tb.ai.subs_variant:6months-eft-ss-2026"),
            activePinned.take(2).map { "${it.productId}:${it.offerId}" },
        )
        val doneFirst = setOf(TrialStackPolicy.sequentialStepKey(activePinned[0]))
        val nextSame = TrialStackPolicy.nextSequentialStepIndex(
            queue = activePinned,
            activeProductIds = setOf("g1.2tb.ai.subs_variant"),
            completedKeys = doneFirst,
            failedKeys = emptySet(),
            afterIndex = 0,
        )
        assertEquals(1, nextSame)
        val doneBoth = doneFirst + TrialStackPolicy.sequentialStepKey(activePinned[1])
        val nextAddon = TrialStackPolicy.nextSequentialStepIndex(
            queue = activePinned,
            activeProductIds = setOf("g1.2tb.ai.subs_variant"),
            completedKeys = doneBoth,
            failedKeys = emptySet(),
            afterIndex = 1,
        )
        assertEquals("g1.youtube_premium_individual_add_on", activePinned[nextAddon].productId)
        assertEquals(2, TrialStackPolicy.nextDifferentProductIndex(chainsOnly, 0))
    }

    @Test
    fun liveAiProPoolsAreSingleBatchCleanAndMap10tbAnnualToAiPro() {
        assertEquals(18, TrialStackPolicy.liveAiPro18Skus.size)
        assertEquals(18, TrialStackPolicy.liveAiPro18Skus.distinct().size)
        assertTrue("g1.2tb.ai.12months_eft.3" in TrialStackPolicy.liveAiPro18Skus)
        assertTrue("g1.2tb.ai.1month_eft.wb" in TrialStackPolicy.liveAiPro18Skus)
        assertFalse(TrialStackPolicy.P15M_PRODUCT_ID in TrialStackPolicy.liveAiPro18Skus)
        assertFalse(TrialStackPolicy.P18M_PRODUCT_ID in TrialStackPolicy.liveAiPro18Skus)
        assertEquals(4, TrialStackPolicy.liveAiProAnnualSkus.size)
        assertEquals(5, TrialStackPolicy.liveAiPro6MonthSkus.size)
        assertEquals(18, TrialStackPolicy.liveAiProAllProbeSkus.size)
        assertEquals(18, TrialStackPolicy.liveAiProAllProbeSkus.distinct().size)
        assertEquals("g1.2tb.ai.6months_eft", TrialStackPolicy.liveAiProAllProbeSkus.first())
        assertFalse(TrialStackPolicy.liveAiProAllProbeSkus.any { it.endsWith(".wb") })
        assertEquals(TrialTierFamily.AI_PRO, TrialStackPolicy.tierFamilyOf("g1.10tb.annual.1month_eft"))
        assertEquals(TrialTierFamily.AI_PRO, TrialStackPolicy.tierFamilyOf("g1.2tb.ai.annual.1month_eft"))

        val aiProItems = listOf(
            candidate("g1.2tb.ai.1month_eft", "P1M"),
            candidate("g1.2tb.ai.1month_eft.wb", "P1M"),
            candidate("g1.2tb.ai.12months_eft.3", "P1Y"),
            candidate("g1.2tb.ai.subs_variant", "P1Y"),
        )
        assertEquals(
            setOf("g1.2tb.ai.1month_eft"),
            TrialStackPolicy.liveAiProDefaultSelected(aiProItems),
        )
    }
}
