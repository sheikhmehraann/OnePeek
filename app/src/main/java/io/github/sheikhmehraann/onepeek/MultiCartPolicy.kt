package io.github.sheikhmehraann.onepeek

import java.security.MessageDigest

internal data class MultiCartItem(
    val productId: String,
    val basePlanId: String,
    val offerId: String?,
    val offerToken: String,
    val phases: List<OfferPhase>,
    val hasInstallmentPlan: Boolean = false,
    val offerTags: List<String> = emptyList(),
) {
    val recurringPhase: OfferPhase?
        get() = phases.lastOrNull {
            (it.recurrenceMode == OfferPhase.RECURRENCE_INFINITE || it.billingCycles == 0) &&
                it.billingPeriod.isNotBlank()
        }

    val recurringPeriod: String
        get() = recurringPhase?.billingPeriod?.trim()?.uppercase().orEmpty()

    val currencyCode: String
        get() = phases.firstNotNullOfOrNull { it.currencyCode.trim().uppercase().takeIf(String::isNotEmpty) }.orEmpty()

    val isFreeFirstPhase: Boolean
        get() = phases.firstOrNull()?.amountMicros == 0L

    val firstPhaseMonths: Double
        get() = TrialStackPolicy.periodToMonths(phases.firstOrNull()?.billingPeriod)

    /** True when a $0 offer has no promotional/EFT/OEM/winback/student gate tags (highest Multi-SKU success rate). */
    val isOpenUnrestricted: Boolean
        get() {
            if (!isFreeFirstPhase) return false
            if ("student" in productId.lowercase()) return false
            if (MultiCartPolicy.isWinbackSku(productId)) return false
            if (MultiCartPolicy.isOemNumberedSku(productId)) return false
            val candidate = TrialStackCandidate(
                productId = productId,
                offerId = offerId,
                basePlanId = basePlanId,
                offerToken = offerToken,
                period = phases.firstOrNull()?.billingPeriod.orEmpty(),
                firstPhaseAmountMicros = phases.firstOrNull()?.amountMicros ?: -1L,
                months = firstPhaseMonths,
                recurringPeriod = recurringPeriod,
                offerTags = offerTags,
            )
            return TrialStackPolicy.isUnrestrictedFreeTrial(candidate)
        }
}

/**
 * Pure preflight validator, exact-terms refresh matcher, SHA-256 digest builder,
 * and cross-tier Mega-Cart planner (ported from MaiHoku 6e7cfa2 & Play Billing 9.1.0 rules).
 */
internal object MultiCartPolicy {
    data class Rules(
        val minItems: Int = 2,
        val maxItems: Int = 18,
        val requireSameRecurringPeriod: Boolean = true,
    )

    enum class ValidationError {
        TOO_FEW,
        TOO_MANY,
        DUPLICATE_PRODUCT,
        MISSING_OFFER_TOKEN,
        NO_PRICING_PHASES,
        INSTALLMENT_UNSUPPORTED,
        NO_RECURRING_PHASE,
        DIFFERENT_RECURRENCE,
        MIXED_CURRENCIES,
    }

    data class MegaCartEntry(
        val productId: String,
        val preferredOfferId: String,
    )

    data class MegaCartPlan(
        val selectedIndices: List<Int>,
        val missingProducts: List<String>,
        val fallbackProducts: List<String>,
    )

    val megaCartCatalog: List<MegaCartEntry> = listOf(
        MegaCartEntry("g1.play.helium", "eft-12mo"),
        MegaCartEntry("g1.play.helium.student", "eft-12mo"),
        MegaCartEntry("g1.play.2tb.ai", "eft-3mo"),
        MegaCartEntry("g1.2tb.ai.subs_variant", "12months-eft"),
        MegaCartEntry("g1.2tb.ai.12months_eft", "eft-12months"),
        MegaCartEntry("g1.2tb.ai.4months_eft", "eft-4months"),
        MegaCartEntry("g1.2tb.ai.3months_eft", "eft-3months"),
        MegaCartEntry("g1.2tb.ai.2months_eft", "eft-2months"),
        MegaCartEntry("g1.2tb.1year_eft", "freetrial"),
        MegaCartEntry("g1.2tb.3months_eft", "freetrial"),
        MegaCartEntry("g1.2tb.1month_eft", "freetrial"),
        MegaCartEntry("g1.30gb.1month_eft", "eft-1month"),
    )

    private val safeMegaCartProducts: List<String> = listOf(
        "g1.play.helium",
        "g1.play.2tb.ai",
        "g1.2tb.ai.subs_variant",
        "g1.2tb.1year_eft",
        "g1.30gb.1month_eft",
    )

    fun megaCartProductIds(safe: Boolean): List<String> = if (safe) safeMegaCartProducts else megaCartCatalog.map { it.productId }

    fun validate(items: List<MultiCartItem>, rules: Rules = Rules()): ValidationError? {
        if (items.size < rules.minItems) return ValidationError.TOO_FEW
        if (items.size > rules.maxItems) return ValidationError.TOO_MANY
        if (items.map { it.productId.lowercase() }.distinct().size != items.size) {
            return ValidationError.DUPLICATE_PRODUCT
        }
        if (items.any { it.productId.isBlank() || it.offerToken.isBlank() }) {
            return ValidationError.MISSING_OFFER_TOKEN
        }
        if (items.any { it.phases.isEmpty() }) return ValidationError.NO_PRICING_PHASES
        if (items.size > 1 && items.any { it.hasInstallmentPlan }) {
            return ValidationError.INSTALLMENT_UNSUPPORTED
        }
        if (items.size > 1 && rules.requireSameRecurringPeriod) {
            if (items.any { it.recurringPeriod.isEmpty() }) return ValidationError.NO_RECURRING_PHASE
            if (items.map { it.recurringPeriod }.distinct().size != 1) {
                return ValidationError.DIFFERENT_RECURRENCE
            }
        }
        val currencies = items.mapNotNull { it.currencyCode.takeIf(String::isNotEmpty) }.distinct()
        if (items.size > 1 && currencies.size > 1) return ValidationError.MIXED_CURRENCIES
        return null
    }

    /** Exact-terms comparison (excluding rotatable offerToken) so refresh never silently swaps offers or prices. */
    fun termsMatch(reviewed: MultiCartItem, fresh: MultiCartItem): Boolean {
        if (!reviewed.productId.equals(fresh.productId, ignoreCase = true)) return false
        if (reviewed.basePlanId != fresh.basePlanId) return false
        if (reviewed.offerId.orEmpty() != fresh.offerId.orEmpty()) return false
        if (reviewed.phases.size != fresh.phases.size) return false
        return reviewed.phases.zip(fresh.phases).all { (oldPhase, newPhase) ->
            oldPhase.amountMicros == newPhase.amountMicros &&
                oldPhase.billingPeriod.trim().equals(newPhase.billingPeriod.trim(), ignoreCase = true) &&
                oldPhase.billingCycles == newPhase.billingCycles &&
                oldPhase.currencyCode.trim().equals(newPhase.currencyCode.trim(), ignoreCase = true)
        }
    }

    fun cartDigest(items: List<MultiCartItem>): String {
        val canonical = items.joinToString("\n") { item ->
            val phaseSig = item.phases.joinToString(";") { p ->
                "${p.amountMicros}/${p.currencyCode.trim().uppercase()}/${p.billingPeriod.trim().uppercase()}/${p.billingCycles}"
            }
            "${item.productId.trim()}|${item.basePlanId.trim()}|${item.offerId.orEmpty().trim()}|$phaseSig"
        }
        val bytes = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Picks the single highest-value offer (free trial before paid, then longest first-phase duration)
     * for single-SKU fallback on regions where Play blocks multi-line subscription carts (IN/KR).
     */
    fun longestOfferIndex(items: List<MultiCartItem>): Int {
        if (items.isEmpty()) return -1
        return items.indices.maxWithOrNull(
            compareBy<Int> { if (items[it].isFreeFirstPhase) 1 else 0 }
                .thenBy { items[it].firstPhaseMonths }
                .thenByDescending { it },
        ) ?: 0
    }

    /**
     * Orders multi-line checkout items shortest-to-longest by first phase (matching Play's
     * multi-trial convention, putting free trials before paid lines).
     */
    fun sortIndicesForMultiLine(items: List<MultiCartItem>): List<Int> = items.indices.sortedWith(
        compareBy<Int> { if (items[it].isFreeFirstPhase) 0 else 1 }
            .thenBy { items[it].firstPhaseMonths }
            .thenBy { items[it].productId.lowercase() },
    )

    private val oemNumberedSuffixRegex = Regex("\\.\\d{1,2}$")

    /**
     * Verified LIVE Google AI Pro (5 TB) P1M free-trial SKUs from bear-sku + live 5-country dumps
     * (excluding 15m/18m multi-line conflict SKUs): core EFTs + numbered OEM pools + winback.
     */
    val liveProP1mTrialSkus: List<String> = listOf(
        "g1.2tb.ai.12months_eft",
        "g1.2tb.ai.6months_eft",
        "g1.2tb.ai.4months_eft",
        "g1.2tb.ai.3months_eft",
        "g1.play.2tb.ai",
        "g1.2tb.ai.2months_eft",
        "g1.2tb.ai.1month_eft",
        "g1.2tb.ai.1month_eft.wb",
        "g1.2tb.ai.subs_variant",
        "g1.2tb.ai.12months_eft.1",
        "g1.2tb.ai.12months_eft.2",
        "g1.2tb.ai.12months_eft.3",
        "g1.2tb.ai.12months_eft.4",
        "g1.2tb.ai.6months_eft.1",
        "g1.2tb.ai.6months_eft.2",
        "g1.2tb.ai.6months_eft.3",
        "g1.2tb.ai.4months_eft.2",
        "g1.2tb.ai.3months_eft.1",
        "g1.2tb.ai.3months_eft.2",
        "g1.2tb.ai.3months_eft.3",
        "g1.2tb.ai.3months_eft.22",
        "g1.2tb.ai.2months_eft.2",
    )

    /**
     * Complete verified LIVE P1M free-trial pool across all Google One tiers (AI Pro, AI Plus 2 TB,
     * Helium 400 GB, 200 GB, 100 GB, 30 GB, YouTube Add-on) — 3 Play batches, zero dead guesses.
     */
    val liveAllP1mTrialSkus: List<String> = (
        liveProP1mTrialSkus + listOf(
            "g1.2tb.subs_variant",
            "g1.2tb.1year_eft",
            "g1.2tb.6months_eft",
            "g1.2tb.3months_eft",
            "g1.2tb.60days_eft",
            "g1.2tb.1month_eft",
            "g1.2tb.1month_eft.wb",
            "g1.play.helium",
            "g1.helium.m.3months_eft",
            "g1.helium.1month_eft.wb",
            "g1.play.helium.student",
            "g1.200gb.1year_eft",
            "g1.200gb.180days_eft",
            "g1.200gb.3months_eft",
            "g1.200gb.90days_eft",
            "g1.200gb.1month_eft",
            "g1.200gb.1month_eft.wb",
            "g1.100gb.1year_eft",
            "g1.100gb.9months_eft",
            "g1.100gb.180days_eft",
            "g1.100gb.3months_eft",
            "g1.100gb.90days_eft",
            "g1.100gb.2months_eft",
            "g1.100gb.1month_eft",
            "g1.100gb.1month_eft.wb",
            "g1.30gb.1month_eft",
            "g1.youtube_premium_individual_add_on",
        )
        ).distinct()

    /**
     * Complete verified LIVE P1Y Annual free-trial pool (17 SKUs = 1 single Play Billing batch):
     * all share P1Y recurrence so they can be stacked together in a dedicated P1Y Multi-SKU cart.
     */
    val liveAllP1yTrialSkus: List<String> = listOf(
        "g1.10tb.annual.1month_eft",
        "g1.10tb.annual.1month_eft.wb",
        "g1.2tb.ai.annual.1month_eft",
        "g1.2tb.ai.annual.1month_eft.wb",
        "g1.2tb.annual.3months_eft",
        "g1.2tb.annual.1month_eft",
        "g1.2tb.annual.1month_eft.wb",
        "g1.helium.annual.1month_eft",
        "g1.helium.annual.1month_eft.wb",
        "g1.200gb.annual.3months_eft",
        "g1.200gb.annual.1month_eft",
        "g1.200gb.annual.1month_eft.wb",
        "g1.100gb.annual.1year_eft",
        "g1.100gb.annual.3months_eft",
        "g1.100gb.annual.1month_eft",
        "g1.100gb.annual.1month_eft.wb",
        "g1.30gb.annual.1month_eft",
    )

    fun isOemNumberedSku(productId: String): Boolean = oemNumberedSuffixRegex.containsMatchIn(productId.trim().lowercase())

    fun isWinbackSku(productId: String): Boolean {
        val low = productId.trim().lowercase()
        return low.endsWith(".wb") || ".wb." in low || "winback" in low
    }

    /**
     * Identifies SKUs that frequently reject with USER_INELIGIBLE or poison Play multi-line carts
     * (winback .wb for churned subscribers only, student SheerID gates, subs_variant EFT chains,
     * 15m/18m long trials, and OEM numbered .1..N pools).
     */
    fun isHighConflictSku(productId: String): Boolean {
        val low = productId.trim().lowercase()
        return TrialStackPolicy.isHighConflictSku(low) ||
            low == TrialStackPolicy.P15M_PRODUCT_ID ||
            low == TrialStackPolicy.P18M_PRODUCT_ID ||
            isWinbackSku(low) ||
            isOemNumberedSku(low)
    }

    /**
     * Builds a deduplicated 1-by-1 eligibility probe order across P1M free-trial offers,
     * preserving distinct offerIds on the same product (so all three 6-month offers on
     * g1.2tb.ai.subs_variant — 6months-eft, 6months-eft-2, 6months-eft-ss-2026 — are probed),
     * placing 6-month Google AI Pro offers first and excluding winback (.wb) unless no others exist.
     */
    fun orderForEligibilityProbe(items: List<MultiCartItem>): List<Int> {
        val priorityIndex = TrialStackPolicy.liveAiProAllProbeSkus.withIndex().associate { (idx, sku) ->
            sku.lowercase() to idx
        }
        val sixMonthOfferRank = mapOf(
            "6months-eft" to 0,
            "6months-eft-2" to 1,
            "6months-eft-ss-2026" to 2,
            "eft-6months" to 0,
            "12months-eft" to 3,
        )
        val seenOfferKeys = LinkedHashMap<String, Int>()
        for (idx in items.indices) {
            val item = items[idx]
            if (item.productId.isBlank() || item.offerToken.isBlank()) continue
            if (item.phases.isEmpty() || !item.isFreeFirstPhase || item.hasInstallmentPlan) continue
            if (item.firstPhaseMonths <= 0.0) continue
            if (isWinbackSku(item.productId)) continue
            val key = "${item.productId.lowercase()}|${item.basePlanId.lowercase()}|${item.offerId.orEmpty().lowercase()}"
            seenOfferKeys.putIfAbsent(key, idx)
        }
        return seenOfferKeys.values.sortedWith(
            compareBy<Int> { priorityIndex[items[it].productId.lowercase()] ?: Int.MAX_VALUE }
                .thenBy { sixMonthOfferRank[items[it].offerId.orEmpty().lowercase()] ?: 10 }
                .thenBy { if (items[it].isOpenUnrestricted) 0 else 1 }
                .thenBy { if (isHighConflictSku(items[it].productId)) 1 else 0 }
                .thenBy { items[it].firstPhaseMonths }
                .thenBy { items[it].productId.lowercase() },
        )
    }

    /**
     * Returns indices in [items] after dropping high-conflict/gated SKUs and 15m/18m offers,
     * preserving shortest-to-longest multi-line ordering.
     */
    fun stripConflictIndices(items: List<MultiCartItem>): List<Int> = items.indices.filter { idx ->
        val item = items[idx]
        !isHighConflictSku(item.productId) &&
            !item.hasInstallmentPlan &&
            kotlin.math.abs(item.firstPhaseMonths - 15.0) >= 0.01 &&
            kotlin.math.abs(item.firstPhaseMonths - 18.0) >= 0.01
    }

    /** Returns only open unrestricted ($0 with no promotional/EFT/OEM/student gate tags) indices. */
    fun openOnlyIndices(items: List<MultiCartItem>): List<Int> = items.indices.filter { idx ->
        items[idx].isOpenUnrestricted && !items[idx].hasInstallmentPlan
    }

    /** Returns the second half of [items] for binary-search poison-SKU isolation. */
    fun secondHalfIndices(items: List<MultiCartItem>): List<Int> {
        if (items.size <= 1) return items.indices.toList()
        val start = (items.size / 2).coerceAtMost(items.lastIndex)
        return (start until items.size).toList()
    }

    /**
     * Picks the 2 cleanest distinct SKUs (preferring open unrestricted shortest + longest free trials)
     * to isolate whether Google Play is rejecting a single poison SKU or blocking multi-line by region.
     */
    fun minimalSafePairIndices(items: List<MultiCartItem>): List<Int> {
        if (items.size <= 2) return items.indices.toList()
        val open = openOnlyIndices(items)
        val clean = if (open.size >= 2) open else stripConflictIndices(items).ifEmpty { items.indices.toList() }
        val sorted = clean.sortedWith(
            compareBy<Int> { if (items[it].isFreeFirstPhase) 0 else 1 }
                .thenBy { items[it].firstPhaseMonths }
                .thenBy { items[it].productId.lowercase() },
        )
        if (sorted.size <= 2) return sorted
        return listOf(sorted.first(), sorted.last())
    }

    /**
     * Builds a deduplicated (1 best offer per productId), consistent-recurrence free-trial list
     * for Multi-SKU Cart picking: prefers open unrestricted offers over gated EFT offers on the
     * same SKU (e.g. g1.2tb.subs_variant 6months-eft over 3months-eft), supports both P1M and P1Y
     * annual carts, and sorts OPEN -> SAFE -> GATED shortest-to-longest.
     */
    fun selectPickerIndices(
        items: List<MultiCartItem>,
        includeRiskyLong: Boolean = false,
        targetRecurringPeriod: String? = null,
        onlySixMonthOffers: Boolean = false,
    ): List<Int> {
        val eligible = items.indices.filter { idx ->
            val item = items[idx]
            val months = item.firstPhaseMonths
            val risky = kotlin.math.abs(months - 15.0) < 0.01 ||
                kotlin.math.abs(months - 18.0) < 0.01 ||
                item.productId.equals(TrialStackPolicy.P15M_PRODUCT_ID, ignoreCase = true) ||
                item.productId.equals(TrialStackPolicy.P18M_PRODUCT_ID, ignoreCase = true)
            val matchesSixMonth = !onlySixMonthOffers || (months >= 5.5 && months <= 6.5)
            item.productId.isNotBlank() &&
                item.offerToken.isNotBlank() &&
                item.phases.isNotEmpty() &&
                item.isFreeFirstPhase &&
                !item.hasInstallmentPlan &&
                item.recurringPeriod.isNotEmpty() &&
                months > 0.0 &&
                matchesSixMonth &&
                (includeRiskyLong || !risky)
        }
        if (eligible.isEmpty()) return emptyList()
        val normalizedTarget = targetRecurringPeriod?.trim()?.uppercase().orEmpty()
        val targetRecurring = when {
            normalizedTarget.isNotEmpty() -> normalizedTarget

            eligible.any { items[it].recurringPeriod == "P1M" } -> "P1M"

            else -> eligible.groupBy { items[it].recurringPeriod }
                .maxWithOrNull(
                    compareBy<Map.Entry<String, List<Int>>> { entry ->
                        entry.value.map { items[it].productId.lowercase() }.distinct().size
                    }.thenBy { it.key },
                )
                ?.key
                .orEmpty()
        }
        val bestByProduct = LinkedHashMap<String, Int>()
        for (idx in eligible) {
            val item = items[idx]
            if (targetRecurring.isNotEmpty() && item.recurringPeriod != targetRecurring) continue
            val key = item.productId.lowercase()
            val prevIdx = bestByProduct[key]
            if (prevIdx == null) {
                bestByProduct[key] = idx
            } else {
                val prev = items[prevIdx]
                if (item.isOpenUnrestricted && !prev.isOpenUnrestricted) {
                    bestByProduct[key] = idx
                } else if (item.isOpenUnrestricted == prev.isOpenUnrestricted &&
                    item.firstPhaseMonths > prev.firstPhaseMonths
                ) {
                    bestByProduct[key] = idx
                } else if (item.isOpenUnrestricted == prev.isOpenUnrestricted &&
                    item.firstPhaseMonths == prev.firstPhaseMonths &&
                    item.offerId.equals("6months-eft", ignoreCase = true) &&
                    !prev.offerId.equals("6months-eft", ignoreCase = true)
                ) {
                    bestByProduct[key] = idx
                }
            }
        }
        return bestByProduct.values.sortedWith(
            compareBy<Int> { if (items[it].isOpenUnrestricted) 0 else 1 }
                .thenBy { if (isHighConflictSku(items[it].productId)) 1 else 0 }
                .thenBy { items[it].firstPhaseMonths }
                .thenBy { items[it].productId.lowercase() },
        )
    }

    fun selectMegaCart(candidates: List<MultiCartItem>, safe: Boolean): MegaCartPlan {
        val wanted = megaCartProductIds(safe)
        val byProduct = megaCartCatalog.associateBy { it.productId }
        val eligible = candidates.withIndex().filter { (_, item) ->
            item.offerToken.isNotBlank() &&
                item.phases.isNotEmpty() &&
                item.phases.first().amountMicros == 0L &&
                !item.hasInstallmentPlan &&
                item.recurringPeriod.isNotEmpty()
        }
        val targetRecurring = if (eligible.any { it.value.recurringPeriod == "P1M" }) {
            "P1M"
        } else {
            eligible.groupBy { it.value.recurringPeriod }
                .maxWithOrNull(
                    compareBy<Map.Entry<String, List<IndexedValue<MultiCartItem>>>> {
                        it.value.map { v -> v.value.productId.lowercase() }.distinct().size
                    }.thenBy { it.key },
                )
                ?.key
                .orEmpty()
        }
        val chosen = mutableListOf<Int>()
        val missing = mutableListOf<String>()
        val fallback = mutableListOf<String>()
        for (productId in wanted) {
            val expected = byProduct.getValue(productId)
            val matches = eligible.filter { (_, item) ->
                item.productId.equals(productId, ignoreCase = true) &&
                    (targetRecurring.isEmpty() || item.recurringPeriod == targetRecurring)
            }
            val preferred = matches.firstOrNull { (_, item) ->
                item.offerId.equals(expected.preferredOfferId, ignoreCase = true)
            }
            val selected = preferred ?: matches.firstOrNull()
            if (selected == null) {
                missing.add(productId)
            } else {
                chosen.add(selected.index)
                if (preferred == null) fallback.add(productId)
            }
        }
        val orderedChosen = chosen.sortedWith(
            compareBy<Int> { candidates[it].firstPhaseMonths }
                .thenBy { candidates[it].productId.lowercase() },
        )
        return MegaCartPlan(orderedChosen, missing, fallback)
    }
}
