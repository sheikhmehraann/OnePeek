package io.github.sheikhmehraann.onepeek

import java.util.concurrent.ConcurrentHashMap

internal data class SubscriptionRecord(
    val orderId: String,
    val packageName: String,
    val products: List<String>,
    val purchaseToken: String,
    val purchaseState: Int,
    val isAutoRenewing: Boolean,
    val isAcknowledged: Boolean,
    val purchaseTime: Long,
) {
    val isPurchased: Boolean
        get() = purchaseState == STATE_PURCHASED

    val isPending: Boolean
        get() = purchaseState == STATE_PENDING

    companion object {
        const val STATE_UNSPECIFIED = 0
        const val STATE_PURCHASED = 1
        const val STATE_PENDING = 2
    }
}

internal data class HistoryRecord(
    val products: List<String>,
    val purchaseTime: Long,
)

internal object SubscriptionPolicy {
    const val GOOGLE_ONE_PACKAGE = OverlayController.GOOGLE_ONE_PACKAGE

    private val harvestedByToken = ConcurrentHashMap<String, SubscriptionRecord>()
    private val strFieldRegexCache = ConcurrentHashMap<String, Regex>()
    private val productIdsArrayRegex = Regex("\"productIds\"\\s*:\\s*\\[([^\\]]*)\\]")
    private val quotedItemRegex = Regex("\"([^\"]+)\"")
    private val longFieldRegexCache = ConcurrentHashMap<String, Regex>()
    private val boolFieldRegexCache = ConcurrentHashMap<String, Regex>()

    fun isReplaceable(record: SubscriptionRecord): Boolean = record.isPurchased &&
        record.isAcknowledged &&
        record.packageName == GOOGLE_ONE_PACKAGE &&
        record.purchaseToken.isNotBlank() &&
        record.products.any { it.isNotBlank() }

    fun findReplaceable(records: List<SubscriptionRecord>): List<SubscriptionRecord> = records.filter(::isReplaceable)

    /** Pro -> Ultra upgrade sources: replaceable, auto-renewing, and not already on a target Ultra SKU. */
    fun findUpgradeSources(records: List<SubscriptionRecord>, ultraProducts: Set<String>): List<SubscriptionRecord> = records.filter {
        isReplaceable(it) && it.isAutoRenewing && it.products.none { product -> product in ultraProducts }
    }

    /** One paid recurring P1M phase, the only offer shape google-ai 1.5.0 accepts for the upgrade. */
    fun isRegularMonthlyPaid(phases: List<OfferPhase>): Boolean = phases.size == 1 &&
        phases[0].amountMicros > 0L &&
        phases[0].billingPeriod.trim() == "P1M"

    fun hasConflictForNewPurchase(records: List<SubscriptionRecord>, targetProductId: String): Boolean = records.any {
        it.packageName == GOOGLE_ONE_PACKAGE &&
            (it.isPurchased || it.isPending) &&
            (it.isAutoRenewing || targetProductId !in it.products)
    }

    fun isSameSubscription(previous: SubscriptionRecord, current: SubscriptionRecord): Boolean = isReplaceable(previous) &&
        isReplaceable(current) &&
        previous.purchaseToken == current.purchaseToken &&
        previous.products.toSet() == current.products.toSet() &&
        previous.isAutoRenewing == current.isAutoRenewing

    fun hasPriorHistoryForSku(history: List<HistoryRecord>, productId: String): Boolean = productId.isNotBlank() &&
        history.any { productId in it.products }

    fun parsePurchaseJson(rawJson: String?): SubscriptionRecord? {
        if (rawJson.isNullOrBlank()) return null
        val token = extractJsonString(rawJson, "purchaseToken") ?: return null
        if (token.length < 16) return null
        val pkg = extractJsonString(rawJson, "packageName") ?: GOOGLE_ONE_PACKAGE
        if (pkg != GOOGLE_ONE_PACKAGE) return null
        val products = extractProductIds(rawJson)
        if (products.isEmpty()) return null
        val rawState = extractJsonLong(rawJson, "purchaseState")?.toInt() ?: 0
        // Play JSON uses 0 = PURCHASED, 1 = CANCELED, 2 = PENDING; Billing Purchase uses 1 = PURCHASED, 2 = PENDING.
        val normalizedState = when (rawState) {
            0 -> SubscriptionRecord.STATE_PURCHASED
            2 -> SubscriptionRecord.STATE_PENDING
            else -> SubscriptionRecord.STATE_UNSPECIFIED
        }
        return SubscriptionRecord(
            orderId = extractJsonString(rawJson, "orderId").orEmpty(),
            packageName = pkg,
            products = products,
            purchaseToken = token,
            purchaseState = normalizedState,
            isAutoRenewing = extractJsonBool(rawJson, "autoRenewing") ?: true,
            isAcknowledged = extractJsonBool(rawJson, "acknowledged") ?: true,
            purchaseTime = extractJsonLong(rawJson, "purchaseTime") ?: 0L,
        )
    }

    fun recordHarvestedJson(rawJson: String?): Boolean {
        val parsed = parsePurchaseJson(rawJson) ?: return false
        return recordObservedPurchase(parsed)
    }

    fun recordObservedPurchase(record: SubscriptionRecord): Boolean {
        if (record.packageName != GOOGLE_ONE_PACKAGE || record.purchaseToken.length < 16) return false
        if (!record.isPurchased && !record.isPending) return false
        val previous = harvestedByToken.put(record.purchaseToken, record)
        return previous == null || previous != record
    }

    fun harvestedRecords(): List<SubscriptionRecord> = harvestedByToken.values
        .sortedByDescending { it.purchaseTime }

    fun mergeWithHarvested(queried: List<SubscriptionRecord>): List<SubscriptionRecord> {
        val byToken = LinkedHashMap<String, SubscriptionRecord>()
        for (record in queried) {
            if (record.purchaseToken.isNotBlank()) {
                byToken[record.purchaseToken] = record
            }
        }
        if (byToken.isEmpty()) {
            for (record in harvestedRecords()) {
                byToken.putIfAbsent(record.purchaseToken, record)
            }
        }
        return byToken.values.toList()
    }

    fun clearHarvested() {
        harvestedByToken.clear()
    }

    private fun extractJsonString(json: String, field: String): String? {
        val regex = strFieldRegexCache.computeIfAbsent(field) {
            Regex("\"$it\"\\s*:\\s*\"([^\"]+)\"")
        }
        return regex.find(json)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractJsonLong(json: String, field: String): Long? {
        val regex = longFieldRegexCache.computeIfAbsent(field) {
            Regex("\"$it\"\\s*:\\s*(-?\\d+)")
        }
        return regex.find(json)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    private fun extractJsonBool(json: String, field: String): Boolean? {
        val regex = boolFieldRegexCache.computeIfAbsent(field) {
            Regex("\"$it\"\\s*:\\s*(true|false)")
        }
        return regex.find(json)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull()
    }

    private fun extractProductIds(json: String): List<String> {
        val arrayMatch = productIdsArrayRegex.find(json)
        if (arrayMatch != null) {
            val items = quotedItemRegex.findAll(arrayMatch.groupValues[1])
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()
            if (items.isNotEmpty()) return items
        }
        val single = extractJsonString(json, "productId")
        return if (single != null) listOf(single) else emptyList()
    }

    fun findCheckoutRecords(
        records: List<SubscriptionRecord>,
        expectedProducts: Set<String>,
        baselineTokens: Set<String> = emptySet(),
    ): List<SubscriptionRecord> {
        val googleOne = records.filter { it.packageName == GOOGLE_ONE_PACKAGE }
        if (googleOne.isEmpty()) return emptyList()
        if (expectedProducts.isNotEmpty()) {
            val productMatched = googleOne.filter { rec -> rec.products.any { it in expectedProducts } }
            if (productMatched.isNotEmpty()) {
                val fresh = productMatched.filter { it.purchaseToken !in baselineTokens }
                return fresh.ifEmpty { productMatched }
            }
            val added = googleOne.filter { it.purchaseToken !in baselineTokens }
            return added
        }
        val added = googleOne.filter { it.purchaseToken !in baselineTokens }
        return added.ifEmpty { googleOne }
    }
}
