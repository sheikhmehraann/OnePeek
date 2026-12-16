package io.github.sheikhmehraann.onepeek

import java.security.MessageDigest
import kotlin.math.abs

internal enum class OfferScanState {
    OBSERVED,
    PARTIAL,
    EMPTY,
    UNAVAILABLE,
}

internal enum class TrialTierFamily {
    AI_PRO,
    AI_PLUS_HELIUM,
    ADDON,
    STORAGE_2TB,
    STORAGE_200GB,
    STORAGE_100GB,
    STORAGE_30GB,
    ULTRA,
    OTHER,
}

internal data class TrialStackCandidate(
    val productId: String,
    val offerId: String?,
    val basePlanId: String,
    val offerToken: String,
    val period: String,
    val firstPhaseAmountMicros: Long,
    val months: Double,
    val recurringPeriod: String = "P1M",
    val isAutoRenewing: Boolean = true,
    val hasInstallmentPlan: Boolean = false,
    val offerTags: List<String> = emptyList(),
    val phaseCount: Int = 2,
    val firstPhaseFormattedPrice: String = "",
    val currencyCode: String = "",
)

internal data class UltraBundleSelection(
    val trials: List<TrialStackCandidate>,
    val ultra: TrialStackCandidate,
) {
    val orderedItems: List<TrialStackCandidate>
        get() = trials + ultra
}

internal data class TrialStackSelection(
    val targetRecurringPeriod: String,
    val included: List<TrialStackCandidate>,
    val defaultSelectedProductIds: Set<String>,
    val excludedRiskyLong: List<TrialStackCandidate>,
    val excludedIncompatible: List<String>,
)

internal data class TrialStackGroup(
    val family: TrialTierFamily,
    val selection: TrialStackSelection,
)

internal data class FreshTrialStackMatch(
    val matched: List<TrialStackCandidate>,
    val missingProductIds: List<String>,
)

/**
 * Pure selection, same-tier partitioning, Play multi-line compatibility filtering,
 * and conflict-isolation preset helpers for single-checkout multi-trial carts.
 */
internal object TrialStackPolicy {
    const val EXCLUDED_MONTHS = 15.0
    const val P15M_PRODUCT_ID = "g1.2tb.ai.15months_eft"
    const val P18M_PRODUCT_ID = "g1.2tb.ai.18months_eft"
    const val SUBS_VARIANT_PRODUCT_ID = "g1.2tb.ai.subs_variant"
    const val HELIUM_PRODUCT_ID = "g1.play.helium"
    const val STORAGE_2TB_VARIANT_PRODUCT_ID = "g1.2tb.subs_variant"
    const val ULTRA_30TB_PRODUCT_ID = "g1.ai.pro"
    const val ULTRA_20TB_PRODUCT_ID = "g1.20tb.v2"
    val multiLineUnsupportedCountries: Set<String> = setOf("IN", "KR")
    val multiLineUnsupportedCurrencies: Set<String> = setOf("INR", "KRW")
    val ultraBundleProducts: List<Pair<String, String>> = listOf(
        "30 TB (g1.ai.pro)" to ULTRA_30TB_PRODUCT_ID,
        "20 TB (g1.20tb.v2)" to ULTRA_20TB_PRODUCT_ID,
    )
    enum class SequentialMode {
        INDIA_SAME_SKU_CHAINS,
        SUBS_VARIANT_ONLY,
        STORAGE_2TB_ALL,
        HELIUM_ALL,
        INDIA_UNRESTRICTED,
        INDIA_ADDONS,
        INDIA_AI_PRO_ALL,
        INDIA_ALL_TIERS,
    }

    val sequentialTargetProducts: List<Pair<String, String>> = listOf(
        "AI Pro 2 TB (g1.2tb.ai.subs_variant)" to SUBS_VARIANT_PRODUCT_ID,
        "AI Plus 400 GB / Helium (g1.play.helium)" to HELIUM_PRODUCT_ID,
        "Storage 2 TB (g1.2tb.subs_variant)" to STORAGE_2TB_VARIANT_PRODUCT_ID,
    )
    val sequentialTargetModes: List<Pair<String, SequentialMode>> = listOf(
        "IN / India Same-SKU Stackable Chains (Verified)" to SequentialMode.INDIA_SAME_SKU_CHAINS,
        "AI Pro 2 TB (g1.2tb.ai.subs_variant 4-step chain)" to SequentialMode.SUBS_VARIANT_ONLY,
        "Storage / AI Plus 2 TB (g1.2tb.subs_variant 2-step + 2tb)" to SequentialMode.STORAGE_2TB_ALL,
        "AI Plus 400 GB / Helium (g1.play.helium 4-step chain)" to SequentialMode.HELIUM_ALL,
        "IN / India Open 1-Shot Trials + Add-ons (Clean Account)" to SequentialMode.INDIA_UNRESTRICTED,
        "IN / India Free Trials: Add-ons (YouTube, Workspace, Home, Pass)" to SequentialMode.INDIA_ADDONS,
        "IN / India Free Trials: All AI Pro (1-by-1)" to SequentialMode.INDIA_AI_PRO_ALL,
        "IN / India Free Trials: All Tiers + Add-ons" to SequentialMode.INDIA_ALL_TIERS,
    )
    val sequentialOfferOrder: List<String> = listOf(
        "12months-eft",
        "6months-eft",
        "6months-eft-2",
        "6months-eft-ss-2026",
    )
    private val heliumSequentialOfferOrder: List<String> = listOf(
        "eft-12mo",
        "eft-6mo",
        "eft-3mo",
        "eft-1mo",
    )
    private val storage2tbSequentialOfferOrder: List<String> = listOf(
        "6months-eft",
        "3months-eft",
    )
    private val excludedRiskMonths = listOf(15.0, 18.0)
    private val excludedRiskProductIds = setOf(P15M_PRODUCT_ID, P18M_PRODUCT_ID)
    private val isoPeriodRegex = Regex("^P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)W)?(?:(\\d+)D)?$")
    private val oemOrRestrictedOfferHints = listOf(
        "pixel",
        "samsung",
        "ss-2026",
        "galaxy",
        "xiaomi",
        "oneplus",
        "oppo",
        "motorola",
        "moto",
        "honor",
        "vivo",
        "realme",
        "nothing",
        "acer",
        "asus",
        "lenovo",
        "chromebook",
        "student",
        "edu",
        "winback",
        "jio",
        "airtel",
        "verizon",
        "tmobile",
        "vodafone",
        "softbank",
        "docomo",
        "kddi",
        "telstra",
        "carrier",
        "partner",
        "fi",
        "googlefi",
        "telco",
        "redemption",
        "referral",
        "b2b",
        "workspace",
        "o2",
        "tmo",
        "att",
        "vzw",
        "rakuten",
        "vi",
        "bsnl",
        "flipkart",
        "paytm",
        "phonepe",
        "trial_ineligible",
        "promo_code",
    )

    val coreAiProSkus: Set<String> = setOf(
        "g1.2tb.ai.2months_eft",
        "g1.play.2tb.ai",
        "g1.2tb.ai.3months_eft",
        "g1.2tb.ai.4months_eft",
        "g1.2tb.ai.6months_eft",
        "g1.2tb.ai.12months_eft",
    )

    val candidateSkus: List<String> = listOf(
        "g1.2tb.ai.18months_eft",
        "g1.2tb.ai.15months_eft",
        "g1.2tb.ai.12months_eft",
        "g1.2tb.ai.9months_eft",
        "g1.2tb.ai.6months_eft",
        "g1.2tb.ai.4months_eft",
        "g1.2tb.ai.3months_eft",
        "g1.2tb.ai.2months_eft",
        "g1.2tb.ai.1month_eft",
        "g1.2tb.ai.subs_variant",
        "g1.5tb.ai.12months_eft",
        "g1.5tb.ai.6months_eft",
        "g1.30tb.ai.12months_eft",
        "g1.play.2tb.ai",
        "g1.play.2tb.ai.student",
        "g1.play.ai",
        "g1.ai.2tb.12months_eft",
        "g1.ai.5tb.12months_eft",
        "g1.gemini.2tb.12months_eft",
    )

    /**
     * Exact 18-SKU verified LIVE monthly (P1M) Google AI Pro (5 TB) free-trial pool
     * (cross-checked against bear-sku live dump & mofyer 2026-12-09 verification).
     * Fits in exactly 1 Play Billing batch (BATCH_SIZE=18) with zero dead placeholders
     * and excludes 15m/18m risky long offers.
     */
    val liveAiPro18Skus: List<String> = listOf(
        "g1.2tb.ai.1month_eft",
        "g1.2tb.ai.1month_eft.wb",
        "g1.2tb.ai.2months_eft",
        "g1.2tb.ai.2months_eft.2",
        "g1.play.2tb.ai",
        "g1.2tb.ai.3months_eft",
        "g1.2tb.ai.3months_eft.2",
        "g1.2tb.ai.3months_eft.3",
        "g1.2tb.ai.4months_eft",
        "g1.2tb.ai.4months_eft.2",
        "g1.2tb.ai.6months_eft",
        "g1.2tb.ai.6months_eft.2",
        "g1.2tb.ai.6months_eft.3",
        "g1.2tb.ai.12months_eft",
        "g1.2tb.ai.12months_eft.2",
        "g1.2tb.ai.12months_eft.3",
        "g1.2tb.ai.12months_eft.4",
        "g1.2tb.ai.subs_variant",
    )

    /**
     * Dedicated Google AI Pro 6-month free-trial pool (standalone 6m SKUs + subs_variant 6m offers):
     * excludes 12m/15m/18m and winback (.wb) SKUs so 6-month offers are never shadowed by 12months-eft.
     */
    val liveAiPro6MonthSkus: List<String> = listOf(
        "g1.2tb.ai.6months_eft",
        "g1.2tb.ai.6months_eft.2",
        "g1.2tb.ai.6months_eft.3",
        "g1.2tb.ai.6months_eft.1",
        "g1.2tb.ai.subs_variant",
    )

    /**
     * Complete 18-SKU verified LIVE monthly (P1M) Google AI Pro free-trial probe list,
     * ordered 6-month Google AI Pro trials first, then core 3m/4m/2m/12m/1m, then verified OEM (.2/.3/.4),
     * excluding P1Y annual ($199/$499) SKUs and winback (.wb) from default clean-account probing.
     */
    val liveAiProAllProbeSkus: List<String> = listOf(
        "g1.2tb.ai.6months_eft",
        "g1.2tb.ai.subs_variant",
        "g1.2tb.ai.6months_eft.2",
        "g1.2tb.ai.6months_eft.3",
        "g1.2tb.ai.6months_eft.1",
        "g1.play.2tb.ai",
        "g1.2tb.ai.4months_eft",
        "g1.2tb.ai.3months_eft",
        "g1.2tb.ai.2months_eft",
        "g1.2tb.ai.12months_eft",
        "g1.2tb.ai.1month_eft",
        "g1.2tb.ai.12months_eft.3",
        "g1.2tb.ai.12months_eft.4",
        "g1.2tb.ai.12months_eft.2",
        "g1.2tb.ai.4months_eft.2",
        "g1.2tb.ai.3months_eft.2",
        "g1.2tb.ai.3months_eft.3",
        "g1.2tb.ai.2months_eft.2",
    )

    /** Verified LIVE annual (P1Y) Google AI Pro (5 TB & 10 TB) free-trial SKUs. */
    val liveAiProAnnualSkus: List<String> = listOf(
        "g1.2tb.ai.annual.1month_eft",
        "g1.2tb.ai.annual.1month_eft.wb",
        "g1.10tb.annual.1month_eft",
        "g1.10tb.annual.1month_eft.wb",
    )

    /** Verified live numbered AI Pro EFT SKUs that are safe for Multi-SKU carts. */
    val verifiedLiveNumberedAiProSkus: Set<String> = setOf(
        "g1.2tb.ai.2months_eft.2",
        "g1.2tb.ai.3months_eft.2",
        "g1.2tb.ai.3months_eft.3",
        "g1.2tb.ai.4months_eft.2",
        "g1.2tb.ai.6months_eft.2",
        "g1.2tb.ai.6months_eft.3",
        "g1.2tb.ai.12months_eft.2",
        "g1.2tb.ai.12months_eft.3",
        "g1.2tb.ai.12months_eft.4",
    )

    /**
     * Exact 17-SKU safe Google AI Pro trial query set matching hoangsvit/google-ai PR #147:
     * excludes 15m and 18m up front so they are never queried or bundled in a single-batch scan.
     */
    val safeProCandidateSkus: List<String> = candidateSkus.filterNot { it in excludedRiskProductIds }

    /**
     * Extended 31-SKU safe Google AI Pro trial pool (2 batches) adding verified LIVE numbered
     * AI Pro EFT SKUs (.1/.2/.3/.4/.22) and winback (.wb) trials that are separate Google Play products.
     */
    val extendedProCandidateSkus: List<String> = safeProCandidateSkus.plus(
        listOf(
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
            "g1.2tb.ai.1month_eft.wb",
        ),
    ).distinct()

    /**
     * Two-batch (36-SKU) free-trial scan list covering AI Pro plus AI Plus (Helium)
     * and core storage trial pools so non-AI-Pro tiers can also be stacked within their own tier.
     */
    val allTierCandidateSkus: List<String> = candidateSkus.plus(
        listOf(
            "g1.play.helium",
            "g1.helium.12months_eft",
            "g1.helium.6months_eft",
            "g1.helium.3months_eft",
            "g1.helium.1month_eft",
            "g1.2tb.1year_eft",
            "g1.2tb.12months_eft",
            "g1.2tb.6months_eft",
            "g1.2tb.3months_eft",
            "g1.2tb.1month_eft",
            "g1.200gb.1year_eft",
            "g1.200gb.12months_eft",
            "g1.200gb.3months_eft",
            "g1.200gb.1month_eft",
            "g1.100gb.1year_eft",
            "g1.100gb.12months_eft",
            "g1.100gb.3months_eft",
            "g1.100gb.1month_eft",
        ),
    ).distinct()

    val safeAllTierCandidateSkus: List<String> = allTierCandidateSkus.filterNot { it in excludedRiskProductIds }

    val extendedAllTierCandidateSkus: List<String> = extendedProCandidateSkus.plus(safeAllTierCandidateSkus).plus(
        listOf(
            "g1.play.helium.student",
            "g1.helium.m.3months_eft",
            "g1.helium.1month_eft.wb",
            "g1.2tb.subs_variant",
            "g1.2tb.60days_eft",
            "g1.2tb.1month_eft.wb",
            "g1.200gb.180days_eft",
            "g1.200gb.90days_eft",
            "g1.100gb.180days_eft",
            "g1.100gb.90days_eft",
            "g1.30gb.1month_eft",
        ),
    ).plus(SkuCatalog.addonSkus).distinct()

    fun periodToMonths(period: String?): Double {
        if (period.isNullOrBlank()) return 0.0
        val match = isoPeriodRegex.matchEntire(period.trim()) ?: return 0.0
        val years = match.groupValues[1].toIntOrNull() ?: 0
        val months = match.groupValues[2].toIntOrNull() ?: 0
        val weeks = match.groupValues[3].toIntOrNull() ?: 0
        val days = match.groupValues[4].toIntOrNull() ?: 0
        return years * 12.0 + months + weeks * 7.0 / 30.0 + days / 30.0
    }

    fun tierFamilyOf(productId: String): TrialTierFamily {
        val low = productId.lowercase()
        return when {
            "20tb" in low || "30tb" in low || "ultra" in low || low == "g1.ai.pro" || low.startsWith("g1.play.ai.pro") ->
                TrialTierFamily.ULTRA

            "helium" in low || "400gb" in low || "ai.plus" in low ->
                TrialTierFamily.AI_PLUS_HELIUM

            "add_on" in low ||
                "addon" in low ||
                "youtube" in low ||
                "ytp" in low ||
                "workspace" in low ||
                "home_premium" in low ||
                "health_premium" in low ||
                "nest_aware" in low ||
                "fitbit" in low ||
                "play_pass" in low ||
                "play.pass" in low ||
                "play.home" in low ||
                "play.health" in low ->
                TrialTierFamily.ADDON

            ".ai" in low || "gemini" in low || low.startsWith("g1.10tb.") ->
                TrialTierFamily.AI_PRO

            "2tb" in low ->
                TrialTierFamily.STORAGE_2TB

            "200gb" in low ->
                TrialTierFamily.STORAGE_200GB

            "100gb" in low ->
                TrialTierFamily.STORAGE_100GB

            "30gb" in low ->
                TrialTierFamily.STORAGE_30GB

            else -> TrialTierFamily.OTHER
        }
    }

    fun isHighConflictSku(productId: String): Boolean {
        val low = productId.lowercase()
        return "student" in low ||
            "subs_variant" in low ||
            "5tb" in low ||
            "20tb" in low ||
            "30tb" in low ||
            "ultra" in low
    }

    fun isRestrictedOfferMetadata(candidate: TrialStackCandidate): Boolean {
        val combined = buildString {
            append(candidate.offerId.orEmpty().lowercase())
            append(' ')
            append(candidate.offerTags.joinToString(" ").lowercase())
        }
        return oemOrRestrictedOfferHints.any { it in combined }
    }

    fun isP15m(candidate: TrialStackCandidate): Boolean {
        val months = if (candidate.months > 0.0) candidate.months else periodToMonths(candidate.period)
        return abs(months - 15.0) < 0.01 ||
            candidate.productId.equals(P15M_PRODUCT_ID, ignoreCase = true)
    }

    fun isP18m(candidate: TrialStackCandidate): Boolean {
        val months = if (candidate.months > 0.0) candidate.months else periodToMonths(candidate.period)
        return abs(months - 18.0) < 0.01 ||
            candidate.productId.equals(P18M_PRODUCT_ID, ignoreCase = true)
    }

    fun isRiskyLongOffer(candidate: TrialStackCandidate): Boolean {
        val months = if (candidate.months > 0.0) candidate.months else periodToMonths(candidate.period)
        return candidate.productId.lowercase() in excludedRiskProductIds ||
            excludedRiskMonths.any { abs(months - it) < 0.01 }
    }

    fun hasExcludedRiskyLong(candidates: List<TrialStackCandidate>): Boolean = candidates.any {
        it.productId.isNotBlank() &&
            it.offerToken.isNotBlank() &&
            it.firstPhaseAmountMicros == 0L &&
            isRiskyLongOffer(it)
    }

    fun partitionByFamily(
        candidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean = false,
    ): List<TrialStackGroup> {
        val grouped = candidates.groupBy { tierFamilyOf(it.productId) }
        val order = listOf(
            TrialTierFamily.AI_PRO,
            TrialTierFamily.AI_PLUS_HELIUM,
            TrialTierFamily.ADDON,
            TrialTierFamily.STORAGE_2TB,
            TrialTierFamily.STORAGE_200GB,
            TrialTierFamily.STORAGE_100GB,
            TrialTierFamily.STORAGE_30GB,
            TrialTierFamily.ULTRA,
            TrialTierFamily.OTHER,
        )
        return order.mapNotNull { family ->
            val items = grouped[family].orEmpty()
            if (items.isEmpty()) return@mapNotNull null
            val selection = select(items, includeRiskyLong = includeRiskyLong)
            if (selection.included.isEmpty()) null else TrialStackGroup(family, selection)
        }
    }

    fun longestOnly(items: List<TrialStackCandidate>): Set<String> = items.lastOrNull()?.let { setOf(it.productId) }.orEmpty()

    fun shortestOnly(items: List<TrialStackCandidate>): Set<String> = items.firstOrNull()?.let { setOf(it.productId) }.orEmpty()

    fun minimalPair(items: List<TrialStackCandidate>): Set<String> {
        if (items.size <= 2) return items.map { it.productId }.toSet()
        return setOf(items.first().productId, items.last().productId)
    }

    fun firstHalf(items: List<TrialStackCandidate>): Set<String> {
        if (items.isEmpty()) return emptySet()
        val count = ((items.size + 1) / 2).coerceAtLeast(1)
        return items.take(count).map { it.productId }.toSet()
    }

    fun secondHalf(items: List<TrialStackCandidate>): Set<String> {
        if (items.isEmpty()) return emptySet()
        val start = (items.size / 2).coerceAtMost(items.lastIndex)
        return items.drop(start).map { it.productId }.toSet()
    }

    fun withoutLongest(items: List<TrialStackCandidate>): Set<String> {
        if (items.size <= 1) return items.map { it.productId }.toSet()
        return items.dropLast(1).map { it.productId }.toSet()
    }

    fun liveAiProDefaultSelected(items: List<TrialStackCandidate>): Set<String> {
        val clean = items.filterNot {
            MultiCartPolicy.isHighConflictSku(it.productId) || isRiskyLongOffer(it)
        }
        return (clean.ifEmpty { items }).map { it.productId }.toSet()
    }

    fun nextShorterCandidate(
        items: List<TrialStackCandidate>,
        failedProductId: String,
    ): TrialStackCandidate? {
        val index = items.indexOfFirst { it.productId == failedProductId }
        if (index > 0) return items[index - 1]
        return items.lastOrNull { it.productId != failedProductId }
    }

    fun matchFreshCandidates(
        picked: List<TrialStackCandidate>,
        freshCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
    ): FreshTrialStackMatch {
        val freshZero = freshCandidates.filter {
            it.productId.isNotBlank() &&
                it.offerToken.isNotBlank() &&
                it.firstPhaseAmountMicros == 0L &&
                it.isAutoRenewing &&
                !it.hasInstallmentPlan &&
                (includeRiskyLong || !isRiskyLongOffer(it))
        }
        val freshZeroByExactKey = LinkedHashMap<String, TrialStackCandidate>()
        for (candidate in freshZero) {
            val key = "${candidate.productId}|${candidate.basePlanId}|${candidate.offerId.orEmpty()}"
            freshZeroByExactKey.putIfAbsent(key, candidate)
        }

        val matched = mutableListOf<TrialStackCandidate>()
        val missing = mutableListOf<String>()
        for (item in picked) {
            val exact = freshZeroByExactKey["${item.productId}|${item.basePlanId}|${item.offerId.orEmpty()}"]
            val termsUnchanged = exact != null &&
                exact.period.trim().equals(item.period.trim(), ignoreCase = true) &&
                exact.recurringPeriod.trim().equals(item.recurringPeriod.trim(), ignoreCase = true) &&
                (item.currencyCode.isBlank() || exact.currencyCode.isBlank() || exact.currencyCode.equals(item.currencyCode, ignoreCase = true))
            if (termsUnchanged && exact != null) {
                matched.add(exact)
            } else {
                missing.add(item.productId)
            }
        }
        return FreshTrialStackMatch(
            matched = matched.sortedBy { it.months },
            missingProductIds = missing,
        )
    }

    fun select(
        candidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean = false,
    ): TrialStackSelection {
        val excludedRiskyLong = mutableListOf<TrialStackCandidate>()
        val excludedReasons = LinkedHashMap<String, String>()
        val compatible = mutableListOf<TrialStackCandidate>()

        for (candidate in candidates) {
            if (candidate.productId.isBlank() || candidate.offerToken.isBlank()) continue
            if (candidate.firstPhaseAmountMicros != 0L) continue
            val months = if (candidate.months > 0.0) candidate.months else periodToMonths(candidate.period)
            if (months <= 0.0) continue

            val normalized = candidate.copy(
                months = months,
                recurringPeriod = candidate.recurringPeriod.trim().uppercase(),
            )
            if (!includeRiskyLong && isRiskyLongOffer(normalized)) {
                if (excludedRiskyLong.none { it.productId == normalized.productId }) {
                    excludedRiskyLong.add(normalized)
                }
                continue
            }
            if (!normalized.isAutoRenewing) {
                excludedReasons.putIfAbsent(normalized.productId, "${normalized.productId} (non-recurring)")
                continue
            }
            if (normalized.hasInstallmentPlan) {
                excludedReasons.putIfAbsent(normalized.productId, "${normalized.productId} (installment)")
                continue
            }
            if (normalized.recurringPeriod.isEmpty()) {
                excludedReasons.putIfAbsent(normalized.productId, "${normalized.productId} (unknown renewal)")
                continue
            }
            compatible.add(normalized)
        }

        if (compatible.isEmpty()) {
            return TrialStackSelection(
                targetRecurringPeriod = "",
                included = emptyList(),
                defaultSelectedProductIds = emptySet(),
                excludedRiskyLong = excludedRiskyLong.sortedBy { it.productId },
                excludedIncompatible = excludedReasons.values.sorted(),
            )
        }

        val byPeriod = compatible.groupBy { it.recurringPeriod }
        val targetPeriod = if (byPeriod.containsKey("P1M")) {
            "P1M"
        } else {
            byPeriod.entries
                .maxWithOrNull(
                    compareBy<Map.Entry<String, List<TrialStackCandidate>>> {
                        it.value.map { c -> c.productId }.distinct().size
                    }.thenBy { it.key },
                )
                ?.key
                .orEmpty()
        }

        val bestByProduct = LinkedHashMap<String, TrialStackCandidate>()
        for (candidate in byPeriod[targetPeriod].orEmpty()) {
            excludedReasons.remove(candidate.productId)
            val existing = bestByProduct[candidate.productId]
            if (existing == null || isPreferredOffer(candidate, existing)) {
                bestByProduct[candidate.productId] = candidate
            }
        }

        for (candidate in compatible) {
            if (candidate.productId !in bestByProduct) {
                excludedReasons.putIfAbsent(
                    candidate.productId,
                    "${candidate.productId} (${candidate.recurringPeriod} != $targetPeriod)",
                )
            }
        }

        val sorted = bestByProduct.values.sortedWith(
            compareBy<TrialStackCandidate>({ it.months }, { it.productId }),
        )

        val coreMatches = sorted.filter { it.productId in coreAiProSkus }
        val defaultSelected = if (coreMatches.isNotEmpty()) {
            coreMatches.map { it.productId }.toSet()
        } else {
            val safe = sorted.filterNot { isHighConflictSku(it.productId) || isRiskyLongOffer(it) }
            (safe.ifEmpty { sorted }).map { it.productId }.toSet()
        }

        return TrialStackSelection(
            targetRecurringPeriod = targetPeriod,
            included = sorted,
            defaultSelectedProductIds = defaultSelected,
            excludedRiskyLong = excludedRiskyLong.sortedBy { it.productId },
            excludedIncompatible = excludedReasons.values.sorted(),
        )
    }

    fun sequentialSkusForMode(mode: SequentialMode): List<String> = when (mode) {
        SequentialMode.INDIA_SAME_SKU_CHAINS -> SkuCatalog.indiaVerifiedTrialSkus

        SequentialMode.INDIA_UNRESTRICTED -> SkuCatalog.indiaVerifiedTrialSkus

        SequentialMode.INDIA_AI_PRO_ALL -> extendedProCandidateSkus

        SequentialMode.INDIA_ALL_TIERS -> extendedAllTierCandidateSkus

        SequentialMode.INDIA_ADDONS -> SkuCatalog.addonSkus

        SequentialMode.SUBS_VARIANT_ONLY -> listOf(SUBS_VARIANT_PRODUCT_ID)

        SequentialMode.HELIUM_ALL -> listOf(
            HELIUM_PRODUCT_ID,
            "g1.play.helium.student",
            "g1.helium.12months_eft",
            "g1.helium.6months_eft",
            "g1.helium.3months_eft",
            "g1.helium.m.3months_eft",
            "g1.helium.1month_eft",
            "g1.helium.1month_eft.wb",
        )

        SequentialMode.STORAGE_2TB_ALL -> listOf(
            STORAGE_2TB_VARIANT_PRODUCT_ID,
            "g1.2tb.1year_eft",
            "g1.2tb.12months_eft",
            "g1.2tb.6months_eft",
            "g1.2tb.3months_eft",
            "g1.2tb.60days_eft",
            "g1.2tb.1month_eft",
            "g1.2tb.1month_eft.wb",
        )
    }

    /**
     * Returns true when a $0 offer carries no promotional/EFT/OEM/student gate tags
     * (e.g. live India `freetrial` offers and `g1.2tb.subs_variant` `6months-eft` with empty tags).
     */
    fun isUnrestrictedFreeTrial(candidate: TrialStackCandidate): Boolean {
        if (isRestrictedOfferMetadata(candidate)) return false
        if ("student" in candidate.productId.lowercase()) return false
        val lowTags = candidate.offerTags.map { it.trim().lowercase() }
        val gatedTag = lowTags.any { tag ->
            tag == "eft" || tag == "promotional" || tag == "partner" || tag == "oem" || tag == "carrier" || tag == "student"
        }
        return !gatedTag
    }

    /**
     * Verified same-SKU sequential chain offers (including `6months-eft-ss-2026` on
     * `g1.2tb.ai.subs_variant`) that stack via mode=5 on the same productId.
     */
    fun isKnownSequentialChainOffer(candidate: TrialStackCandidate): Boolean {
        val offer = candidate.offerId.orEmpty().lowercase()
        if (offer.isEmpty()) return false
        return when (candidate.productId.lowercase()) {
            SUBS_VARIANT_PRODUCT_ID -> offer in sequentialOfferOrder
            HELIUM_PRODUCT_ID -> offer in heliumSequentialOfferOrder
            STORAGE_2TB_VARIANT_PRODUCT_ID -> offer in storage2tbSequentialOfferOrder
            else -> false
        }
    }

    fun sequentialStepKey(candidate: TrialStackCandidate): String {
        val product = candidate.productId.lowercase()
        val offer = candidate.offerId.orEmpty().lowercase()
        return "$product|${candidate.basePlanId}|$offer"
    }

    /**
     * Picks the next valid sequential step after [afterIndex]:
     * when [activeProductIds] is non-empty, only advances to another uncompleted offer of the
     * SAME active productId (real mode=5 stacking) or a standalone ADDON, never blindly jumping
     * to a different base SKU that Play rejects with "item not available".
     */
    fun nextSequentialStepIndex(
        queue: List<TrialStackCandidate>,
        activeProductIds: Set<String>,
        completedKeys: Set<String>,
        failedKeys: Set<String>,
        afterIndex: Int = -1,
    ): Int {
        if (queue.isEmpty()) return -1
        val activeLower = activeProductIds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val orderedIndices = ((afterIndex + 1) until queue.size) + (0..afterIndex.coerceAtMost(queue.lastIndex))
        if (activeLower.isNotEmpty()) {
            for (idx in orderedIndices) {
                val item = queue[idx]
                val key = sequentialStepKey(item)
                if (key in completedKeys || key in failedKeys) continue
                if (item.productId.lowercase() in activeLower) return idx
            }
            for (idx in orderedIndices) {
                val item = queue[idx]
                val key = sequentialStepKey(item)
                if (key in completedKeys || key in failedKeys) continue
                if (tierFamilyOf(item.productId) == TrialTierFamily.ADDON) return idx
            }
            return -1
        }
        for (idx in (afterIndex + 1) until queue.size) {
            val key = sequentialStepKey(queue[idx])
            if (key !in completedKeys && key !in failedKeys) return idx
        }
        return -1
    }

    /**
     * Jumps past remaining offers of the same rejected productId to the next distinct SKU
     * in a sequential queue, falling back to the immediate next index if all remaining share the SKU.
     */
    fun nextDifferentProductIndex(queue: List<TrialStackCandidate>, failedIndex: Int): Int {
        if (failedIndex < 0 || failedIndex + 1 >= queue.size) return -1
        val failedProduct = queue[failedIndex].productId
        for (i in (failedIndex + 1) until queue.size) {
            if (!queue[i].productId.equals(failedProduct, ignoreCase = true)) return i
        }
        return failedIndex + 1
    }

    /**
     * Builds an ordered 1-by-1 Sequential Stack Queue for regions where Google Play blocks
     * multi-line subscription carts (IN/INR, KR/KRW): keeps offers of the same productId
     * contiguous (required for Play mode=5 same-SKU stacking), preserves verified chain offers
     * (including 6months-eft-ss-2026 on g1.2tb.ai.subs_variant), pins active subscription SKUs
     * to the top when present, and optionally restricts base SKUs to multi-offer stackable chains.
     */
    fun selectSequentialQueue(
        candidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean = false,
        preferredFamily: TrialTierFamily? = null,
        excludeRestricted: Boolean = true,
        preferUnrestrictedFirst: Boolean = false,
        activeProductIds: Set<String> = emptySet(),
        stackableChainsOnly: Boolean = false,
    ): List<TrialStackCandidate> {
        val eligible = candidates.mapNotNull { candidate ->
            if (candidate.productId.isBlank() || candidate.offerToken.isBlank()) return@mapNotNull null
            if (candidate.firstPhaseAmountMicros != 0L) return@mapNotNull null
            if (!candidate.isAutoRenewing || candidate.hasInstallmentPlan) return@mapNotNull null
            val months = if (candidate.months > 0.0) candidate.months else periodToMonths(candidate.period)
            if (months <= 0.0) return@mapNotNull null
            val normalized = candidate.copy(
                months = months,
                recurringPeriod = candidate.recurringPeriod.trim().uppercase(),
            )
            if (!includeRiskyLong && isRiskyLongOffer(normalized)) return@mapNotNull null
            if (preferredFamily != null && tierFamilyOf(normalized.productId) != preferredFamily) return@mapNotNull null
            normalized
        }
        if (eligible.isEmpty()) return emptyList()
        val filtered = if (excludeRestricted) {
            eligible.filterNot {
                !isKnownSequentialChainOffer(it) &&
                    (isRestrictedOfferMetadata(it) || "student" in it.productId.lowercase())
            }.ifEmpty { eligible }
        } else {
            eligible
        }
        val deduped = LinkedHashMap<String, TrialStackCandidate>()
        for (item in filtered) {
            deduped.putIfAbsent(sequentialStepKey(item), item)
        }
        val activeLower = activeProductIds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val groupedByProduct = deduped.values.groupBy { it.productId.lowercase() }
        val selectedGroups = if (stackableChainsOnly) {
            groupedByProduct.filter { (productLower, items) ->
                items.size >= 2 ||
                    productLower in activeLower ||
                    tierFamilyOf(items.first().productId) == TrialTierFamily.ADDON
            }.ifEmpty { groupedByProduct }
        } else {
            groupedByProduct
        }
        val sortedGroups = selectedGroups.entries.sortedWith(
            compareBy<Map.Entry<String, List<TrialStackCandidate>>> { (productLower, _) ->
                if (productLower in activeLower) 0 else 1
            }.thenBy { (_, items) ->
                if (!stackableChainsOnly) {
                    0
                } else {
                    when {
                        items.size >= 2 -> 0
                        tierFamilyOf(items.first().productId) == TrialTierFamily.ADDON -> 1
                        else -> 2
                    }
                }
            }.thenBy { (_, items) ->
                if (preferUnrestrictedFirst && items.any(::isUnrestrictedFreeTrial)) {
                    0
                } else if (preferUnrestrictedFirst) {
                    1
                } else {
                    0
                }
            }.thenBy { (_, items) ->
                sequentialTierRank(tierFamilyOf(items.first().productId))
            }.thenBy { (_, items) ->
                items.minOf(::sequentialAnchorRank)
            }.thenByDescending { (_, items) ->
                items.maxOf { it.months }
            }.thenBy { (productLower, _) ->
                productLower
            },
        )
        return sortedGroups.flatMap { (_, items) ->
            items.sortedWith(
                compareBy<TrialStackCandidate> { sequentialAnchorRank(it) }
                    .thenBy {
                        if (preferUnrestrictedFirst && isUnrestrictedFreeTrial(it)) {
                            0
                        } else if (preferUnrestrictedFirst) {
                            1
                        } else {
                            0
                        }
                    }
                    .thenByDescending { it.months }
                    .thenBy { if (isRestrictedOfferMetadata(it)) 1 else 0 }
                    .thenBy { it.offerId.orEmpty().lowercase() },
            )
        }
    }

    private fun sequentialTierRank(family: TrialTierFamily): Int = when (family) {
        TrialTierFamily.AI_PRO -> 0
        TrialTierFamily.AI_PLUS_HELIUM -> 1
        TrialTierFamily.ADDON -> 2
        TrialTierFamily.STORAGE_2TB -> 3
        TrialTierFamily.STORAGE_200GB -> 4
        TrialTierFamily.STORAGE_100GB -> 5
        TrialTierFamily.STORAGE_30GB -> 6
        TrialTierFamily.ULTRA -> 7
        TrialTierFamily.OTHER -> 8
    }

    private fun sequentialAnchorRank(candidate: TrialStackCandidate): Int {
        val product = candidate.productId.lowercase()
        val offer = candidate.offerId.orEmpty().lowercase()
        val idx = when (product) {
            SUBS_VARIANT_PRODUCT_ID -> sequentialOfferOrder.indexOf(offer)
            HELIUM_PRODUCT_ID -> heliumSequentialOfferOrder.indexOf(offer)
            STORAGE_2TB_VARIANT_PRODUCT_ID -> storage2tbSequentialOfferOrder.indexOf(offer)
            else -> -1
        }
        return if (idx >= 0) idx else 100
    }

    fun selectSequentialVariantOffers(candidates: List<TrialStackCandidate>): List<TrialStackCandidate> = selectSequentialOffers(
        candidates = candidates,
        productId = SUBS_VARIANT_PRODUCT_ID,
    )

    fun selectSequentialOffers(
        candidates: List<TrialStackCandidate>,
        productId: String,
    ): List<TrialStackCandidate> {
        val preferredOrder = when (productId.lowercase()) {
            HELIUM_PRODUCT_ID -> heliumSequentialOfferOrder
            STORAGE_2TB_VARIANT_PRODUCT_ID -> storage2tbSequentialOfferOrder
            else -> sequentialOfferOrder
        }
        val freeVariant = candidates.filter {
            it.productId.equals(productId, ignoreCase = true) &&
                it.offerToken.isNotBlank() &&
                !it.offerId.isNullOrBlank() &&
                it.firstPhaseAmountMicros == 0L
        }
        if (freeVariant.isEmpty()) return emptyList()
        val deduped = LinkedHashMap<String, TrialStackCandidate>()
        for (item in freeVariant) {
            val key = item.offerId.orEmpty().lowercase()
            deduped.putIfAbsent(key, item)
        }
        return deduped.values.sortedWith(
            compareBy<TrialStackCandidate> { candidate ->
                val idx = preferredOrder.indexOf(candidate.offerId.orEmpty().lowercase())
                if (idx >= 0) idx else preferredOrder.size
            }.thenByDescending { candidate ->
                if (candidate.months > 0.0) candidate.months else periodToMonths(candidate.period)
            }.thenBy { it.offerId.orEmpty() },
        )
    }

    /**
     * Builds the hoangsvit/google-ai v1.4.1 one-shot Ultra bundle:
     * considers only the first valid offer Google Play returns per safe Pro trial product
     * (never skipping a paid first offer to grab a later gated $0 offer), keeps equal-duration
     * trials in Play's returned order via stable sort, and places the single 1-phase paid
     * monthly Ultra offer LAST.
     */
    fun selectUltraBundle(
        candidates: List<TrialStackCandidate>,
        ultraProductId: String = ULTRA_30TB_PRODUCT_ID,
    ): UltraBundleSelection? {
        var ultraOffer: TrialStackCandidate? = null
        val trials = mutableListOf<TrialStackCandidate>()
        val seenTrials = HashSet<String>()
        val safeSet = safeProCandidateSkus.toSet()

        for (candidate in candidates) {
            if (candidate.productId.isBlank() || candidate.offerToken.isBlank()) continue
            if (candidate.productId == ultraProductId) {
                if (ultraOffer == null &&
                    candidate.phaseCount == 1 &&
                    candidate.period.equals("P1M", ignoreCase = true) &&
                    candidate.firstPhaseAmountMicros > 0L &&
                    candidate.isAutoRenewing &&
                    !candidate.hasInstallmentPlan
                ) {
                    ultraOffer = candidate.copy(months = 1.0, recurringPeriod = "P1M")
                }
                continue
            }
            if (candidate.productId !in safeSet || !seenTrials.add(candidate.productId)) continue
            if (candidate.firstPhaseAmountMicros != 0L) continue
            if (!candidate.isAutoRenewing || candidate.hasInstallmentPlan) continue
            val recurring = candidate.recurringPeriod.trim().uppercase()
            if (recurring.isNotEmpty() && recurring != "P1M") continue
            val months = if (candidate.months > 0.0) candidate.months else periodToMonths(candidate.period)
            if (months <= 0.0) continue
            val normalized = candidate.copy(
                months = months,
                recurringPeriod = recurring.ifEmpty { "P1M" },
            )
            if (isRiskyLongOffer(normalized)) continue
            trials.add(normalized)
        }
        val resolvedUltra = ultraOffer ?: return null
        return UltraBundleSelection(
            trials = trials.sortedBy { it.months },
            ultra = resolvedUltra,
        )
    }

    fun classifyScanState(
        fetchedProductCount: Int,
        unfetchedCount: Int,
        hadBatchError: Boolean,
    ): OfferScanState {
        val incomplete = unfetchedCount > 0 || hadBatchError
        return when {
            fetchedProductCount > 0 && incomplete -> OfferScanState.PARTIAL
            fetchedProductCount > 0 -> OfferScanState.OBSERVED
            incomplete -> OfferScanState.UNAVAILABLE
            else -> OfferScanState.EMPTY
        }
    }

    /**
     * Deterministic SHA-256 digest of a reviewed Ultra bundle (excluding rotatable offerToken),
     * matching hoangsvit/google-ai ultra_checkout.py approval_digest so paid checkout aborts if
     * any trial line, price, currency, period, or ordering changed on fresh re-query.
     */
    fun ultraBundleDigest(bundle: UltraBundleSelection): String {
        val canonical = bundle.orderedItems.joinToString("\n") { item ->
            listOf(
                item.productId.trim(),
                item.offerId.orEmpty().trim(),
                item.basePlanId.trim(),
                item.period.trim().uppercase(),
                item.firstPhaseAmountMicros.toString(),
                item.currencyCode.trim().uppercase(),
                item.phaseCount.toString(),
                item.recurringPeriod.trim().uppercase(),
            ).joinToString("|")
        }
        val bytes = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun matchesReviewedUltraBundle(
        reviewed: UltraBundleSelection,
        fresh: UltraBundleSelection?,
    ): Boolean = fresh != null && ultraBundleDigest(reviewed) == ultraBundleDigest(fresh)

    fun multiLineUnsupportedRegion(
        countryCode: String?,
        currencyCodes: Collection<String> = emptyList(),
    ): String? {
        val country = countryCode?.trim()?.uppercase().orEmpty()
        if (country in multiLineUnsupportedCountries) return country
        val currencies = currencyCodes.mapNotNull { it.trim().uppercase().takeIf(String::isNotEmpty) }.toSet()
        return when {
            "INR" in currencies -> "IN (INR)"
            "KRW" in currencies -> "KR (KRW)"
            else -> null
        }
    }

    private fun isPreferredOffer(candidate: TrialStackCandidate, existing: TrialStackCandidate): Boolean {
        val candidateRestricted = isRestrictedOfferMetadata(candidate)
        val existingRestricted = isRestrictedOfferMetadata(existing)
        // Only replace Play's first returned offer if the first was partner/OEM-restricted
        // and a later offer is unrestricted. Never swap an unrestricted first offer for a
        // longer later offer (matching hoangsvit/google-ai, Dgkncn, Warpshlczy, SQKhanh).
        return existingRestricted && !candidateRestricted
    }
}
