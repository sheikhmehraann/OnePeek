package io.github.sheikhmehraann.onepeek

import java.security.MessageDigest

internal data class MultiCartItem(
    val productId: String,
    val basePlanId: String,
    val offerId: String?,
    val offerToken: String,
    val phases: List<OfferPhase>,
    val hasInstallmentPlan: Boolean = false,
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
     * Identifies SKUs that frequently poison Play multi-line carts (student SheerID gates,
     * subs_variant EFT chains, 15m/18m long trials, and OEM numbered .1..N pools).
     */
    fun isHighConflictSku(productId: String): Boolean {
        val low = productId.trim().lowercase()
        return TrialStackPolicy.isHighConflictSku(low) ||
            low == TrialStackPolicy.P15M_PRODUCT_ID ||
            low == TrialStackPolicy.P18M_PRODUCT_ID ||
            oemNumberedSuffixRegex.containsMatchIn(low)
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

    /**
     * Picks the 2 cleanest distinct SKUs (preferring shortest + longest non-conflict P1M free trials)
     * to isolate whether Google Play is rejecting a single poison SKU or blocking multi-line by region.
     */
    fun minimalSafePairIndices(items: List<MultiCartItem>): List<Int> {
        if (items.size <= 2) return items.indices.toList()
        val clean = stripConflictIndices(items).ifEmpty { items.indices.toList() }
        val sorted = clean.sortedWith(
            compareBy<Int> { if (items[it].isFreeFirstPhase) 0 else 1 }
                .thenBy { items[it].firstPhaseMonths }
                .thenBy { items[it].productId.lowercase() },
        )
        if (sorted.size <= 2) return sorted
        return listOf(sorted.first(), sorted.last())
    }

    /**
     * Builds a deduplicated (1 offer per productId), consistent-recurrence free-trial list
     * for Custom Multi-SKU Cart picking so duplicate offers and mixed P1M/P1Y lines cannot
     * break validation or poison checkout.
     */
    fun selectPickerIndices(
        items: List<MultiCartItem>,
        includeRiskyLong: Boolean = false,
    ): List<Int> {
        val eligible = items.indices.filter { idx ->
            val item = items[idx]
            val months = item.firstPhaseMonths
            val risky = kotlin.math.abs(months - 15.0) < 0.01 ||
                kotlin.math.abs(months - 18.0) < 0.01 ||
                item.productId.equals(TrialStackPolicy.P15M_PRODUCT_ID, ignoreCase = true) ||
                item.productId.equals(TrialStackPolicy.P18M_PRODUCT_ID, ignoreCase = true)
            item.productId.isNotBlank() &&
                item.offerToken.isNotBlank() &&
                item.phases.isNotEmpty() &&
                item.isFreeFirstPhase &&
                !item.hasInstallmentPlan &&
                item.recurringPeriod.isNotEmpty() &&
                months > 0.0 &&
                (includeRiskyLong || !risky)
        }
        if (eligible.isEmpty()) return emptyList()
        val targetRecurring = if (eligible.any { items[it].recurringPeriod == "P1M" }) {
            "P1M"
        } else {
            eligible.groupBy { items[it].recurringPeriod }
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
            if (key !in bestByProduct) {
                bestByProduct[key] = idx
            }
        }
        return bestByProduct.values.sortedWith(
            compareBy<Int> { if (isHighConflictSku(items[it].productId)) 1 else 0 }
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
