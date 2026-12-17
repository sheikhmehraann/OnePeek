package io.github.sheikhmehraann.onepeek

import android.accounts.Account
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.EditText
import android.widget.Toast
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.GetBillingConfigParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryProductDetailsResult
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.UnfetchedProduct
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal class BillingSession(activity: Activity) {
    private val activityRef = WeakReference(activity)
    private val uiHandler = Handler(Looper.getMainLooper())
    private var client: BillingClient? = null
    private var progressDialog: AlertDialog? = null
    private var checkoutStatusDialog: AlertDialog? = null
    private var lastScanStats: ScanStats? = null
    private var localBillingReceiver: BroadcastReceiver? = null
    private var receiverContext: Context? = null
    private var lastLaunchedSku: String? = null
    private var lastLaunchedProducts: Set<String> = emptySet()
    private var lastBaselineTokens: Set<String> = emptySet()
    private var suspendedTokens: Set<String> = emptySet()
    private var cachedCountryCode: String? = null
    private var lastNoOfferSkus: List<String> = emptyList()
    private val planAStore = PlanAStateStore(activity.applicationContext)
    private var pendingPlanASpec: PlanACheckoutSpec? = null
    private var pendingTrialStack: PendingTrialStack? = null
    private var pendingMultiCart: PendingMultiCart? = null
    private var pendingSequentialStack: PendingSequentialStack? = null
    private var pendingEligibilityProbe: PendingEligibilityProbe? = null
    private var lastTrialStackPartialNote: String? = null

    @Volatile
    private var requestId = 0

    @Volatile
    private var closed = false

    @Volatile
    private var awaitingCheckoutCallback = false

    private data class ReplacementRequest(
        val oldSubscription: SubscriptionRecord,
        val prorationMode: Int,
    )

    private data class PendingTrialStack(
        val productMap: Map<String, ProductDetails>,
        val rawCandidates: List<TrialStackCandidate>,
        val includeRiskyLong: Boolean,
        val group: TrialStackGroup,
        val picked: List<TrialStackCandidate>,
        val onRescanAccount: () -> Unit,
    )

    private data class PendingMultiCart(
        val offers: List<OfferEntry>,
        val stage: String,
        val requireSameRecurring: Boolean,
        val allOffers: List<OfferEntry> = offers,
        val targetRecurringPeriod: String? = null,
        val verifiedOkProducts: Set<String> = emptySet(),
        val failedProducts: Set<String> = emptySet(),
    )

    private data class PendingEligibilityProbe(
        val queue: List<OfferEntry>,
        val allOffers: List<OfferEntry>,
        val stepIndex: Int,
        val stage: String,
        val verifiedOkProducts: Set<String> = emptySet(),
        val failedProducts: Set<String> = emptySet(),
    )

    private data class SequentialStepItem(
        val candidate: TrialStackCandidate,
        val offerEntry: OfferEntry,
    ) {
        val key: String
            get() = "${candidate.productId.lowercase()}|${candidate.basePlanId}|${candidate.offerId.orEmpty().lowercase()}"
    }

    private data class PendingSequentialStack(
        val title: String,
        val queue: List<SequentialStepItem>,
        val stepIndex: Int,
        val prorationMode: Int,
        val activeSub: SubscriptionRecord?,
        val completedKeys: Set<String> = emptySet(),
        val failedKeys: Set<String> = emptySet(),
    )

    private data class BatchQueryOutcome(
        val products: List<ProductDetails>,
        val unfetchedProducts: List<UnfetchedProduct> = emptyList(),
        val failedBatchCount: Int = 0,
        val lastErrorCode: Int? = null,
        val lastErrorMessage: String = "",
    ) {
        val scanState: OfferScanState
            get() = TrialStackPolicy.classifyScanState(
                fetchedProductCount = products.size,
                unfetchedCount = unfetchedProducts.size,
                hadBatchError = failedBatchCount > 0,
            )

        val isIncomplete: Boolean
            get() = unfetchedProducts.isNotEmpty() || failedBatchCount > 0

        fun unfetchedByProductId(): Map<String, Int> = unfetchedProducts.associate { it.productId to it.statusCode }

        fun formatIncompleteBreakdown(): String {
            var noOffer = 0
            var notFound = 0
            var invalid = 0
            var other = 0
            for (item in unfetchedProducts) {
                when (item.statusCode) {
                    UnfetchedProduct.StatusCode.NO_ELIGIBLE_OFFER -> noOffer += 1
                    UnfetchedProduct.StatusCode.PRODUCT_NOT_FOUND -> notFound += 1
                    UnfetchedProduct.StatusCode.INVALID_PRODUCT_ID_FORMAT -> invalid += 1
                    else -> other += 1
                }
            }
            return buildList {
                if (noOffer > 0) add("no-offer=$noOffer")
                if (notFound > 0) add("not-found=$notFound")
                if (invalid > 0) add("invalid=$invalid")
                if (other > 0) add("other=$other")
                if (failedBatchCount > 0) {
                    val err = lastErrorCode?.let { " code=$it" }.orEmpty()
                    add("failed-batches=$failedBatchCount$err")
                }
            }.joinToString(", ")
        }
    }

    private enum class FilterMode {
        ULTRA_FREE_TRIALS,
        ULTRA_ALL,
        FREE_TRIALS,
        ADDON_FREE_TRIALS,
        TRIALS_AND_PROMOS,
        ALL,
    }

    private data class OfferEntry(
        val product: ProductDetails,
        val details: ProductDetails.SubscriptionOfferDetails,
        val phases: List<OfferPhase>,
    ) {
        val ultraTier: UltraTier = SkuCatalog.ultraTierOf(product.productId, product.title)
        val category: SkuCategory = SkuCatalog.categoryOf(product.productId, product.title)
        val kind: OfferKind = OfferPricing.classify(phases)
        val isFreeIntro: Boolean = kind == OfferKind.FREE_TRIAL
        val isPromoOrTrial: Boolean = kind != OfferKind.BASE_PLAN
        val isUltra: Boolean = category == SkuCategory.ULTRA
        val isEft: Boolean = OfferPricing.isEft(details.offerId, details.basePlanId, details.offerTags)
        val gate: OfferGate = OfferPricing.classifyGate(
            productId = product.productId,
            title = product.title,
            offerId = details.offerId,
            basePlanId = details.basePlanId,
            offerTags = details.offerTags,
            kind = kind,
        )
        val freeDays: Int = OfferPricing.freeIntroDays(phases)
        val renewalMicros: Long = OfferRanking.renewalMicros(phases)
        val firstChargeLabel: String? =
            if (isFreeIntro) OfferRanking.firstChargeLabel(LocalDate.now(), phases) else null
        val discountPct: Int = OfferPricing.introDiscountPercent(phases)
        val currencyCode: String = OfferPricing.detectCurrency(phases)
        val rawMeta: RawOfferMeta = OfferPricing.parseRawOfferMeta(product.toString(), details.offerToken)

        val kindRank: Int = when (kind) {
            OfferKind.FREE_TRIAL -> 2
            OfferKind.INTRO_PROMO -> 1
            OfferKind.BASE_PLAN -> 0
        }

        val ultraRank: Int = when (ultraTier) {
            UltraTier.ULTRA_20X_30TB -> 3
            UltraTier.ULTRA_5X_20TB -> 2
            UltraTier.ULTRA_GENERIC -> 1
            UltraTier.NONE -> 0
        }

        val dedupKey: String
            get() = "${product.productId}|${details.basePlanId}|${details.offerId.orEmpty()}|${details.offerToken}"

        fun rowLabel(activity: Activity): String {
            val id = details.offerId ?: details.basePlanId
            val priceSummary = OfferPricing.formatCompactPrice(phases, isEft)
            val prefix = when (ultraTier) {
                UltraTier.ULTRA_20X_30TB -> "[ULTRA 20x] "
                UltraTier.ULTRA_5X_20TB -> "[ULTRA 5x] "
                UltraTier.ULTRA_GENERIC -> "[ULTRA] "
                UltraTier.NONE -> ""
            }
            val row = prefix + ModuleResources.text(
                activity,
                R.string.offer_row,
                product.productId,
                id,
                priceSummary,
            )
            val freeUntil = firstChargeLabel ?: return row
            return row + " | " + ModuleResources.text(activity, R.string.offer_free_until, freeUntil)
        }
    }

    private fun syncObservedAccount(activity: Activity) {
        if (AccountHint.detectFromActivity(activity) && AccountHint.selectedAccount == null && !AccountHint.isPlayDefaultMode) {
            cachedCountryCode = null
            HookDiagnostics.clearBillingCountry()
        }
    }

    fun showMenu() {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)

        val quickSkus = SkuCatalog.quickSkus()
        val indiaSkus = SkuCatalog.indiaScanSkus()
        val ultraSkus = SkuCatalog.ultraScanSkus()
        val allSkus = SkuCatalog.allSkus()
        val entries = arrayOf(
            text(activity, R.string.menu_india_scan, indiaSkus.size),
            text(activity, R.string.menu_quick_scan, quickSkus.size),
            text(activity, R.string.menu_ultra_scan, ultraSkus.size),
            text(activity, R.string.menu_full_scan, allSkus.size),
            text(activity, R.string.menu_multi_sku_hub),
            text(activity, R.string.menu_stack_trials),
            text(activity, R.string.menu_sequential_stack),
            text(activity, R.string.menu_custom_sku),
            text(activity, R.string.menu_discovery_scan),
            text(activity, R.string.menu_account, accountSummary(activity)),
            text(activity, R.string.menu_subscriptions),
            text(activity, R.string.menu_offer_hub),
            text(activity, R.string.menu_payments_guide),
            text(activity, R.string.menu_diagnostics),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.menu_title, BuildConfig.VERSION_NAME))
            .setItems(entries) { _, index ->
                when (index) {
                    0 -> scanSkus(indiaSkus, text(activity, R.string.scan_label_india), FilterMode.FREE_TRIALS)
                    1 -> scanSkus(quickSkus, text(activity, R.string.scan_label_quick), FilterMode.FREE_TRIALS)
                    2 -> scanSkus(ultraSkus, text(activity, R.string.scan_label_ultra), FilterMode.FREE_TRIALS)
                    3 -> scanSkus(allSkus, text(activity, R.string.scan_label_full), FilterMode.FREE_TRIALS)
                    4 -> showMultiSkuHub(activity)
                    5 -> startTrialStackFlow()
                    6 -> showSequentialStackPicker(activity)
                    7 -> showCustomSkuDialog(activity)
                    8 -> showDiscoveryScanPicker(activity)
                    9 -> showAccountPicker(activity, requestId, emptyList(), FilterMode.FREE_TRIALS, rescanOnSelect = false)
                    10 -> queryActiveSubscriptions()
                    11 -> showOfferHubMenu(activity)
                    12 -> showPaymentsGuide(activity)
                    13 -> showDiagnostics()
                }
            }
            .setNegativeButton(text(activity, R.string.action_close), null)
            .show()
    }

    private fun showMultiSkuHub(activity: Activity) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        val entries = arrayOf(
            text(activity, R.string.multi_sku_hub_ai_pro_6m),
            text(activity, R.string.multi_sku_hub_probe_ai_pro),
            text(activity, R.string.multi_sku_hub_core_pro),
            text(activity, R.string.multi_sku_hub_live_pro),
            text(activity, R.string.multi_sku_hub_live_p1y),
            text(activity, R.string.multi_sku_hub_live_p1m),
            text(activity, R.string.multi_sku_hub_safe_mega),
            text(activity, R.string.multi_sku_hub_in_sequential),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.multi_sku_hub_title))
            .setItems(entries) { _, index ->
                when (index) {
                    0 -> startCustomMultiCartScan(
                        querySkus = TrialStackPolicy.liveAiPro6MonthSkus,
                        stage = "ai_pro_6m_stack",
                        targetRecurringPeriod = "P1M",
                        onlySixMonthOffers = true,
                    )

                    1 -> startAiProEligibilityProbe()

                    2 -> startCustomMultiCartScan(
                        querySkus = TrialStackPolicy.liveAiPro18Skus,
                        stage = "live_ai_pro_18",
                        targetRecurringPeriod = "P1M",
                    )

                    3 -> startCustomMultiCartScan(
                        querySkus = MultiCartPolicy.liveProP1mTrialSkus,
                        stage = "live_ai_pro_22",
                        targetRecurringPeriod = "P1M",
                    )

                    4 -> startCustomMultiCartScan(
                        querySkus = MultiCartPolicy.liveAllP1yTrialSkus,
                        stage = "live_p1y_annual",
                        targetRecurringPeriod = "P1Y",
                    )

                    5 -> startCustomMultiCartScan(
                        querySkus = MultiCartPolicy.liveAllP1mTrialSkus,
                        stage = "live_all_p1m",
                        targetRecurringPeriod = "P1M",
                    )

                    6 -> startMegaCartFlow(safe = true)

                    7 -> showSequentialStackPicker(activity)
                }
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun startAiProEligibilityProbe() {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        toastShort(R.string.status_querying_trial_stack)
        connectBilling(
            activity = activity,
            id = currentId,
            autoReconnect = false,
            fetchCountry = true,
            onReady = { billing ->
                querySingleBatchProducts(billing, currentId, TrialStackPolicy.liveAiProAllProbeSkus, "ai_pro_probe") { outcome ->
                    if (outcome.scanState == OfferScanState.UNAVAILABLE) {
                        onUi(currentId) { currentActivity ->
                            showErrorDialog(
                                currentId,
                                text(currentActivity, R.string.error_scan_incomplete, outcome.formatIncompleteBreakdown()),
                            )
                        }
                        return@querySingleBatchProducts
                    }
                    val entries = outcome.products.flatMap { product ->
                        product.subscriptionOfferDetails.orEmpty().map { offer ->
                            buildOfferEntry(product, offer)
                        }
                    }
                    val orderedIndices = MultiCartPolicy.orderForEligibilityProbe(entries.map(::toMultiCartItem))
                    val queue = orderedIndices.map(entries::get)
                    onUi(currentId) { currentActivity ->
                        if (queue.isEmpty()) {
                            showErrorDialog(currentId, text(currentActivity, R.string.dialog_no_free_trials, accountSummary(currentActivity)))
                        } else {
                            launchEligibilityProbeStep(
                                activity = currentActivity,
                                id = currentId,
                                probe = PendingEligibilityProbe(
                                    queue = queue,
                                    allOffers = entries,
                                    stepIndex = 0,
                                    stage = "ai_pro_probe",
                                ),
                            )
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun launchEligibilityProbeStep(
        activity: Activity,
        id: Int,
        probe: PendingEligibilityProbe,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        val target = probe.queue.getOrNull(probe.stepIndex) ?: return
        AccountHint.setAutoInjectionSuppressed(false)
        toastShort(R.string.status_refreshing_offer)
        connectBilling(
            activity = activity,
            id = id,
            autoReconnect = false,
            fetchCountry = false,
            onReady = { billing ->
                querySingleBatchProducts(billing, id, listOf(target.product.productId), "${probe.stage}_step") { outcome ->
                    if (!isCurrent(id)) return@querySingleBatchProducts
                    val targetItem = toMultiCartItem(target)
                    val freshOffer = outcome.products
                        .firstOrNull { it.productId == target.product.productId }
                        ?.let { product ->
                            product.subscriptionOfferDetails.orEmpty()
                                .map { buildOfferEntry(product, it) }
                                .firstOrNull { MultiCartPolicy.termsMatch(targetItem, toMultiCartItem(it)) }
                        }
                    onUi(id) { currentActivity ->
                        if (freshOffer == null || !toMultiCartItem(freshOffer).isFreeFirstPhase) {
                            handleEligibilityProbeResult(
                                id = id,
                                responseCode = BillingClient.BillingResponseCode.ITEM_UNAVAILABLE,
                                detail = "no \$0 trial offer on refresh",
                                probe = probe,
                            )
                            return@onUi
                        }
                        if (!billing.isReady) {
                            showErrorDialog(id, text(currentActivity, R.string.error_disconnected))
                            return@onUi
                        }
                        try {
                            val item = BillingFlowParams.ProductDetailsParams.newBuilder()
                                .setProductDetails(freshOffer.product)
                                .setOfferToken(freshOffer.details.offerToken)
                                .build()
                            val flowParams = BillingFlowParams.newBuilder()
                                .setProductDetailsParamsList(listOf(item))
                                .build()
                            val offerTag = freshOffer.details.offerId ?: freshOffer.details.basePlanId
                            recordLaunchTrace(
                                flow = "${probe.stage}(${probe.stepIndex + 1}/${probe.queue.size})",
                                itemsSummary = "${freshOffer.product.productId}[$offerTag]",
                                mode = "new",
                                currencies = listOf(freshOffer.currencyCode),
                            )
                            pendingEligibilityProbe = probe
                            executeBillingFlow(
                                activity = currentActivity,
                                billing = billing,
                                id = id,
                                skuLabel = "${probe.stage}:${freshOffer.product.productId}",
                                params = flowParams,
                                expectedProducts = setOf(freshOffer.product.productId),
                            )
                        } catch (t: Throwable) {
                            pendingEligibilityProbe = null
                            awaitingCheckoutCallback = false
                            Log.e(TAG, "Eligibility probe launch threw", t)
                            showErrorDialog(id, text(currentActivity, R.string.error_checkout_exception, t.javaClass.simpleName))
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(id, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun handleEligibilityProbeResult(
        id: Int,
        responseCode: Int,
        detail: String,
        probe: PendingEligibilityProbe,
    ) {
        val currentOffer = probe.queue.getOrNull(probe.stepIndex) ?: return
        val productId = currentOffer.product.productId
        val offerTag = currentOffer.details.offerId ?: currentOffer.details.basePlanId
        val nextIndex = probe.stepIndex + 1
        val hasNext = nextIndex < probe.queue.size

        fun advanceOrFinish(activity: Activity, nextOk: Set<String>, nextFailed: Set<String>) {
            val verifiedOffers = probe.queue.filter { it.product.productId in nextOk }
            val uniqueVerified = verifiedOffers.distinctBy { it.product.productId.lowercase() }
            if (hasNext) {
                launchEligibilityProbeStep(
                    activity = activity,
                    id = id,
                    probe = probe.copy(
                        stepIndex = nextIndex,
                        verifiedOkProducts = nextOk,
                        failedProducts = nextFailed,
                    ),
                )
            } else if (uniqueVerified.isNotEmpty()) {
                val ordered = MultiCartPolicy.sortIndicesForMultiLine(uniqueVerified.map(::toMultiCartItem))
                    .map(uniqueVerified::get)
                refreshAndLaunchMultiCart(
                    activity = activity,
                    id = id,
                    reviewedOffers = ordered,
                    stage = "${probe.stage}_ok",
                    requireSameRecurring = true,
                    allOffers = probe.allOffers,
                    targetRecurringPeriod = toMultiCartItem(ordered.first()).recurringPeriod.ifBlank { null },
                    verifiedOkProducts = nextOk,
                    failedProducts = nextFailed,
                )
            } else {
                showMultiCartPicker(
                    activity = activity,
                    id = id,
                    allOffers = probe.allOffers,
                    stage = probe.stage,
                    verifiedOkProducts = nextOk,
                    failedProducts = nextFailed,
                )
            }
        }

        if (responseCode == BillingClient.BillingResponseCode.USER_CANCELED) {
            val existingOkOffers = probe.queue
                .filter { it.product.productId in probe.verifiedOkProducts }
                .distinctBy { it.product.productId.lowercase() }
            val okLines = if (existingOkOffers.isEmpty()) {
                "(none yet)"
            } else {
                existingOkOffers.joinToString("\n") {
                    "- ${it.product.productId} (${it.details.offerId ?: it.details.basePlanId})"
                }
            }
            onUi(id) { activity ->
                val builder = AlertDialog.Builder(activity)
                    .setTitle(text(activity, R.string.probe_step_ok_title, probe.stepIndex + 1, probe.queue.size))
                    .setMessage(
                        text(
                            activity,
                            R.string.probe_step_ok_message,
                            productId,
                            offerTag,
                            existingOkOffers.size,
                            okLines,
                        ),
                    )
                    .setPositiveButton(text(activity, R.string.action_confirm_free_ok)) { _, _ ->
                        if (isCurrent(id)) {
                            advanceOrFinish(
                                activity = activity,
                                nextOk = probe.verifiedOkProducts + productId,
                                nextFailed = probe.failedProducts - productId,
                            )
                        }
                    }
                    .setNeutralButton(text(activity, R.string.action_mark_paid_bad)) { _, _ ->
                        if (isCurrent(id)) {
                            advanceOrFinish(
                                activity = activity,
                                nextOk = probe.verifiedOkProducts - productId,
                                nextFailed = probe.failedProducts + productId,
                            )
                        }
                    }
                if (existingOkOffers.isNotEmpty()) {
                    builder.setNegativeButton(text(activity, R.string.action_stack_verified_ok, existingOkOffers.size)) { _, _ ->
                        if (isCurrent(id)) {
                            val ordered = MultiCartPolicy.sortIndicesForMultiLine(existingOkOffers.map(::toMultiCartItem))
                                .map(existingOkOffers::get)
                            refreshAndLaunchMultiCart(
                                activity = activity,
                                id = id,
                                reviewedOffers = ordered,
                                stage = "${probe.stage}_ok",
                                requireSameRecurring = true,
                                allOffers = probe.allOffers,
                                targetRecurringPeriod = toMultiCartItem(ordered.first()).recurringPeriod.ifBlank { null },
                                verifiedOkProducts = probe.verifiedOkProducts,
                                failedProducts = probe.failedProducts,
                            )
                        }
                    }
                } else {
                    builder.setNegativeButton(text(activity, R.string.action_close), null)
                }
                builder.show()
            }
            return
        }

        val updatedOk = probe.verifiedOkProducts
        val updatedFailed = probe.failedProducts + productId
        val verifiedOffers = probe.queue
            .filter { it.product.productId in updatedOk }
            .distinctBy { it.product.productId.lowercase() }
        val p1mVerified = verifiedOffers.filter { toMultiCartItem(it).recurringPeriod == "P1M" }
        val stackableVerified = if (p1mVerified.isNotEmpty()) p1mVerified else verifiedOffers

        onUi(id) { activity ->
            val codeLabel = billingCodeLabel(responseCode)
            val detailLine = if (detail.isNotBlank()) "$codeLabel ($detail)" else codeLabel
            val builder = AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.probe_step_bad_title, probe.stepIndex + 1, probe.queue.size))
                .setMessage(
                    text(
                        activity,
                        R.string.probe_step_bad_message,
                        productId,
                        offerTag,
                        detailLine,
                        updatedOk.size,
                    ),
                )
            if (hasNext) {
                builder.setPositiveButton(text(activity, R.string.action_next_probe_sku, nextIndex + 1, probe.queue.size)) { _, _ ->
                    if (isCurrent(id)) {
                        launchEligibilityProbeStep(
                            activity = activity,
                            id = id,
                            probe = probe.copy(
                                stepIndex = nextIndex,
                                verifiedOkProducts = updatedOk,
                                failedProducts = updatedFailed,
                            ),
                        )
                    }
                }
            } else if (stackableVerified.isNotEmpty()) {
                builder.setPositiveButton(text(activity, R.string.action_stack_verified_ok, stackableVerified.size)) { _, _ ->
                    if (isCurrent(id)) {
                        val ordered = MultiCartPolicy.sortIndicesForMultiLine(stackableVerified.map(::toMultiCartItem))
                            .map(stackableVerified::get)
                        refreshAndLaunchMultiCart(
                            activity = activity,
                            id = id,
                            reviewedOffers = ordered,
                            stage = "${probe.stage}_ok",
                            requireSameRecurring = true,
                            allOffers = probe.allOffers,
                            targetRecurringPeriod = toMultiCartItem(ordered.first()).recurringPeriod.ifBlank { null },
                            verifiedOkProducts = updatedOk,
                            failedProducts = updatedFailed,
                        )
                    }
                }
            } else {
                builder.setPositiveButton(text(activity, R.string.action_back_to_picker)) { _, _ ->
                    if (isCurrent(id)) {
                        showMultiCartPicker(
                            activity = activity,
                            id = id,
                            allOffers = probe.allOffers,
                            stage = probe.stage,
                            verifiedOkProducts = updatedOk,
                            failedProducts = updatedFailed,
                        )
                    }
                }
            }

            if (hasNext && stackableVerified.isNotEmpty()) {
                builder.setNeutralButton(text(activity, R.string.action_stack_verified_ok, stackableVerified.size)) { _, _ ->
                    if (isCurrent(id)) {
                        val ordered = MultiCartPolicy.sortIndicesForMultiLine(stackableVerified.map(::toMultiCartItem))
                            .map(stackableVerified::get)
                        refreshAndLaunchMultiCart(
                            activity = activity,
                            id = id,
                            reviewedOffers = ordered,
                            stage = "${probe.stage}_ok",
                            requireSameRecurring = true,
                            allOffers = probe.allOffers,
                            targetRecurringPeriod = toMultiCartItem(ordered.first()).recurringPeriod.ifBlank { null },
                            verifiedOkProducts = updatedOk,
                            failedProducts = updatedFailed,
                        )
                    }
                }
            } else {
                builder.setNeutralButton(text(activity, R.string.action_edit_cart)) { _, _ ->
                    if (isCurrent(id)) {
                        showMultiCartPicker(
                            activity = activity,
                            id = id,
                            allOffers = probe.allOffers,
                            stage = probe.stage,
                            verifiedOkProducts = updatedOk,
                            failedProducts = updatedFailed,
                        )
                    }
                }
            }
            builder.setNegativeButton(text(activity, R.string.action_close), null)
            builder.show()
        }
    }

    private fun startCustomMultiCartScan(
        querySkus: List<String> = TrialStackPolicy.liveAiPro18Skus,
        stage: String = "live_ai_pro_18",
        targetRecurringPeriod: String? = "P1M",
        onlySixMonthOffers: Boolean = false,
    ) {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        toastShort(R.string.status_querying_trial_stack)
        connectBilling(
            activity = activity,
            id = currentId,
            autoReconnect = false,
            fetchCountry = true,
            onReady = { billing ->
                querySingleBatchProducts(billing, currentId, querySkus, stage) { outcome ->
                    if (outcome.scanState == OfferScanState.UNAVAILABLE) {
                        onUi(currentId) { currentActivity ->
                            showErrorDialog(
                                currentId,
                                text(currentActivity, R.string.error_scan_incomplete, outcome.formatIncompleteBreakdown()),
                            )
                        }
                        return@querySingleBatchProducts
                    }
                    val entries = outcome.products.flatMap { product ->
                        product.subscriptionOfferDetails.orEmpty().map { offer ->
                            buildOfferEntry(product, offer)
                        }
                    }
                    val baseOnlySkus = outcome.products.mapNotNull { product ->
                        val prodEntries = product.subscriptionOfferDetails.orEmpty().map { buildOfferEntry(product, it) }
                        if (prodEntries.isNotEmpty() && prodEntries.none { it.isFreeIntro }) product.productId else null
                    }
                    onUi(currentId) { currentActivity ->
                        val pickerIndices = MultiCartPolicy.selectPickerIndices(
                            items = entries.map(::toMultiCartItem),
                            includeRiskyLong = false,
                            targetRecurringPeriod = targetRecurringPeriod,
                            onlySixMonthOffers = onlySixMonthOffers,
                        )
                        if (pickerIndices.isEmpty()) {
                            val baseMsg = text(currentActivity, R.string.dialog_no_free_trials, accountSummary(currentActivity))
                            val fullMsg = if (baseOnlySkus.isNotEmpty()) {
                                baseMsg + text(currentActivity, R.string.stack_base_only_note, baseOnlySkus.take(10).joinToString(", "))
                            } else {
                                baseMsg
                            }
                            showErrorDialog(currentId, fullMsg)
                        } else {
                            showMultiCartPicker(
                                activity = currentActivity,
                                id = currentId,
                                allOffers = entries,
                                stage = stage,
                                targetRecurringPeriod = targetRecurringPeriod,
                                onlySixMonthOffers = onlySixMonthOffers,
                            )
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    fun showDiagnostics() {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        val report = buildDiagnosticsReport(activity)
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.dialog_diagnostics_title))
            .setMessage(report)
            .setPositiveButton(text(activity, R.string.action_copy)) { _, _ ->
                copyToClipboard(activity, report)
            }
            .setNeutralButton(text(activity, R.string.action_payments_settings)) { _, _ ->
                openPaymentsSettings(activity)
            }
            .setNegativeButton(text(activity, R.string.action_close), null)
            .show()
    }

    private fun showOfferHubMenu(activity: Activity) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        val country = cachedCountryCode ?: HookDiagnostics.currentBillingCountry()
        val countryLabel = country ?: "All"
        val myCountryCount = OfficialOfferHub.filterOffers(OfferHubFilter.MY_COUNTRY, country).size
        val aiProCount = OfficialOfferHub.filterOffers(OfferHubFilter.AI_PRO_FREE, country).size
        val noDeviceCount = OfficialOfferHub.filterOffers(OfferHubFilter.NO_DEVICE, country).size
        val allCount = OfficialOfferHub.offers.size
        val entries = arrayOf(
            text(activity, R.string.offer_hub_student_item),
            text(activity, R.string.offer_hub_my_country_item, countryLabel, myCountryCount),
            text(activity, R.string.offer_hub_ai_pro_item, aiProCount),
            text(activity, R.string.offer_hub_no_device_item, noDeviceCount),
            text(activity, R.string.offer_hub_all_item, allCount),
            text(activity, R.string.offer_hub_open_github),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.offer_hub_title, OfficialOfferHub.CATALOG_DATE))
            .setItems(entries) { _, index ->
                when (index) {
                    0 -> showStudentOfferDialog(activity)
                    1 -> showOfficialOfferList(activity, OfferHubFilter.MY_COUNTRY)
                    2 -> showOfficialOfferList(activity, OfferHubFilter.AI_PRO_FREE)
                    3 -> showOfficialOfferList(activity, OfferHubFilter.NO_DEVICE)
                    4 -> showOfficialOfferList(activity, OfferHubFilter.ALL)
                    5 -> openExternalUrl(activity, OfficialOfferHub.HUB_REPO_URL)
                }
            }
            .setNegativeButton(text(activity, R.string.action_close), null)
            .show()
    }

    private fun showStudentOfferDialog(activity: Activity) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.student_offer_title))
            .setMessage(text(activity, R.string.student_offer_message, accountSummary(activity), billingCountryLabel()))
            .setPositiveButton(text(activity, R.string.action_open_ai_student)) { _, _ ->
                openExternalUrl(activity, OfficialOfferHub.STUDENT_OFFER_URL)
            }
            .setNeutralButton(text(activity, R.string.action_scan_student_skus)) { _, _ ->
                scanSkus(
                    OfficialOfferHub.studentPlaySkus,
                    text(activity, R.string.scan_label_student),
                    FilterMode.FREE_TRIALS,
                )
            }
            .setNegativeButton(text(activity, R.string.action_back)) { _, _ ->
                showOfferHubMenu(activity)
            }
            .show()
    }

    private fun showOfficialOfferList(activity: Activity, filter: OfferHubFilter) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        val country = cachedCountryCode ?: HookDiagnostics.currentBillingCountry()
        val items = OfficialOfferHub.filterOffers(filter, country)
        val filterLabel = when (filter) {
            OfferHubFilter.MY_COUNTRY -> "Country: ${country ?: "All"}"
            OfferHubFilter.STUDENT -> "Student Offers"
            OfferHubFilter.AI_PRO_FREE -> "Active AI Pro Free"
            OfferHubFilter.NO_DEVICE -> "No-Device Offers"
            OfferHubFilter.ALL -> "All Official Offers"
        }
        if (items.isEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.offer_hub_list_title, filterLabel, 0))
                .setMessage(text(activity, R.string.offer_hub_empty, filterLabel))
                .setPositiveButton(text(activity, R.string.offer_hub_open_github)) { _, _ ->
                    openExternalUrl(activity, OfficialOfferHub.HUB_REPO_URL)
                }
                .setNegativeButton(text(activity, R.string.action_back)) { _, _ ->
                    showOfferHubMenu(activity)
                }
                .show()
            return
        }
        val rows = items.map { offer ->
            val statusTag = when (offer.status) {
                OfferHubStatus.ACTIVE -> "Active"
                OfferHubStatus.INVITATION_ONLY -> "Invite"
                OfferHubStatus.UNVERIFIED -> "Unverified"
            }
            "[${offer.compactBadge()}] ${offer.title} (${offer.partner} | $statusTag)"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.offer_hub_list_title, filterLabel, items.size))
            .setItems(rows) { _, index ->
                showOfficialOfferDetail(activity, items[index], filter)
            }
            .setNeutralButton(text(activity, R.string.offer_hub_open_github)) { _, _ ->
                openExternalUrl(activity, OfficialOfferHub.HUB_REPO_URL)
            }
            .setNegativeButton(text(activity, R.string.action_back)) { _, _ ->
                showOfferHubMenu(activity)
            }
            .show()
    }

    private fun showOfficialOfferDetail(activity: Activity, offer: OfficialOffer, backFilter: OfferHubFilter) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        val country = cachedCountryCode ?: HookDiagnostics.currentBillingCountry()
        val countryLabel = country ?: "Unknown"
        val countryStatus = when {
            country.isNullOrBlank() -> if (offer.countries.isEmpty()) "Global / varies" else offer.countries.take(8).joinToString(", ")
            offer.matchesCountry(country) -> "Supported ($country)"
            else -> "Not listed for $country (${offer.countries.take(6).joinToString(", ")})"
        }
        val durationText = offer.durationMonths?.let { "$it months" } ?: "Varies"
        val priceText = if (offer.freeOffer) "\$0 (Free trial)" else "Discounted / paid"
        val statusText = when (offer.status) {
            OfferHubStatus.ACTIVE -> "Active"
            OfferHubStatus.INVITATION_ONLY -> "Invitation / account-targeted"
            OfferHubStatus.UNVERIFIED -> "Unverified / check official terms"
        }
        val eligText = when (offer.eligibility) {
            OfferHubEligibility.STUDENT -> "Student"
            OfferHubEligibility.ACCOUNT -> "Account"
            OfferHubEligibility.EDUCATION -> "Education"
            OfferHubEligibility.DEVICE -> "Device purchase"
            OfferHubEligibility.CARRIER -> "Carrier plan"
            OfferHubEligibility.MEMBERSHIP -> "Paid membership"
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(offer.title)
            .setMessage(
                text(
                    activity,
                    R.string.offer_hub_detail_message,
                    offer.partner,
                    offer.plan,
                    durationText,
                    priceText,
                    statusText,
                    eligText,
                    offer.verification ?: "None / standard",
                    offer.deadline ?: "Not published",
                    countryLabel,
                    countryStatus,
                    offer.notes,
                    "${OfficialOfferHub.CATALOG_DATE} (${OfficialOfferHub.CATALOG_COMMIT})",
                ),
            )
            .setPositiveButton(
                text(
                    activity,
                    if (offer.redeemUrl != null) R.string.action_open_redeem else R.string.action_open_terms,
                ),
            ) { _, _ ->
                openExternalUrl(activity, offer.actionUrl)
            }
            .setNegativeButton(text(activity, R.string.action_back)) { _, _ ->
                showOfficialOfferList(activity, backFilter)
            }
        if (offer.relatedPlaySkus.isNotEmpty()) {
            builder.setNeutralButton(text(activity, R.string.action_scan_related_skus)) { _, _ ->
                scanSkus(
                    offer.relatedPlaySkus,
                    offer.title,
                    FilterMode.FREE_TRIALS,
                )
            }
        } else if (offer.redeemUrl != null && offer.sourceUrl != offer.redeemUrl) {
            builder.setNeutralButton(text(activity, R.string.action_open_terms)) { _, _ ->
                openExternalUrl(activity, offer.sourceUrl)
            }
        }
        builder.show()
    }

    private fun showPaymentsGuide(activity: Activity) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        val country = billingCountryLabel()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.dialog_payments_guide_title))
            .setMessage(text(activity, R.string.payments_guide_message, accountSummary(activity), country))
            .setPositiveButton(text(activity, R.string.action_payments_settings)) { _, _ ->
                openPaymentsSettings(activity)
            }
            .setNeutralButton(text(activity, R.string.action_account_security)) { _, _ ->
                openAccountSecurity(activity)
            }
            .setNegativeButton(text(activity, R.string.action_close), null)
            .show()
    }

    private fun billingCountryLabel(): String = cachedCountryCode
        ?: HookDiagnostics.currentBillingCountry()
        ?: "Unknown"

    private fun scanSkus(
        skus: List<String>,
        label: String,
        preferredFilter: FilterMode? = null,
    ) {
        if (closed) return
        val activity = activityRef.get() ?: return
        AccountHint.load(activity.applicationContext)
        AccountHint.setAutoInjectionSuppressed(false)

        val batches = SkuCatalog.chunkSkus(skus)
        if (batches.isEmpty()) {
            showOfferList(activity, requestId, emptyList(), FilterMode.ALL)
            return
        }

        val currentId = startNewRequest()
        showProgressDialog(
            activity,
            currentId,
            text(activity, R.string.progress_connecting, accountSummary(activity)),
            onStop = {
                cancelCurrentScan(currentId)
            },
        )

        connectBilling(
            activity = activity,
            id = currentId,
            onReady = { billing ->
                runPacedScan(billing, currentId, label, skus.distinct().size, batches, preferredFilter)
            },
            onConnectFailed = { code, message ->
                val stats = ScanStats(
                    label = label,
                    requestedSkus = skus.distinct().size,
                    totalBatches = batches.size,
                    lastErrorCode = code,
                    lastErrorMessage = message,
                )
                lastScanStats = stats
                HookDiagnostics.recordScanSummary(stats.formatSummary())
                dismissProgressDialog()
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun runPacedScan(
        initialBilling: BillingClient,
        id: Int,
        label: String,
        requestedSkus: Int,
        batches: List<List<String>>,
        preferredFilter: FilterMode? = null,
    ) {
        var billing = initialBilling
        val attempts = IntArray(batches.size)
        val retryQueue = ArrayDeque<Int>()
        val seenKeys = LinkedHashSet<String>()
        val seenProducts = LinkedHashSet<String>()
        val noOfferSkus = LinkedHashSet<String>()
        val collected = mutableListOf<OfferEntry>()

        var nextIndex = 0
        var active = 0
        var completedBatches = 0
        var okBatches = 0
        var failedBatches = 0
        var timedOutBatches = 0
        var retriedBatches = 0
        var queriedSkus = 0
        var unfetchedNoOffer = 0
        var unfetchedNotFound = 0
        var unfetchedInvalid = 0
        var unfetchedOther = 0
        var lastErrorCode: Int? = null
        var lastErrorMessage = ""
        var concurrency = BatchPolicy.MAX_CONCURRENCY
        var nextLaunchAt = 0L
        var pauseUntil = 0L
        var pumpScheduled = false
        var finishedScan = false
        var reconnecting = false
        var reconnectCount = 0

        lateinit var pump: () -> Unit

        fun currentStats(canceled: Boolean = false): ScanStats = ScanStats(
            label = label,
            requestedSkus = requestedSkus,
            totalBatches = batches.size,
            completedBatches = completedBatches,
            okBatches = okBatches,
            failedBatches = failedBatches,
            timedOutBatches = timedOutBatches,
            retriedBatches = retriedBatches,
            queriedSkus = queriedSkus,
            returnedProducts = seenProducts.size,
            returnedOffers = collected.size,
            unfetchedNoOffer = unfetchedNoOffer,
            unfetchedNotFound = unfetchedNotFound,
            unfetchedInvalid = unfetchedInvalid,
            unfetchedOther = unfetchedOther,
            lastErrorCode = lastErrorCode,
            lastErrorMessage = lastErrorMessage,
            canceled = canceled,
        )

        fun finishScan(canceled: Boolean) {
            if (finishedScan || !isCurrent(id)) return
            finishedScan = true
            val stats = currentStats(canceled)
            lastScanStats = stats
            lastNoOfferSkus = noOfferSkus.toList()
            HookDiagnostics.recordScanSummary(stats.formatSummary())
            val snapshot = sortOffers(collected)

            onUi(id) { activity ->
                dismissProgressDialog()
                if (snapshot.isNotEmpty()) {
                    if (stats.failedBatches > 0) {
                        toastLong(R.string.status_partial_failure, stats.failedBatches, snapshot.size)
                    } else if (canceled) {
                        toastShort(R.string.status_scan_stopped)
                    }
                    val initialMode = preferredFilter
                        ?.takeIf { filterOffers(snapshot, it).isNotEmpty() }
                        ?: defaultFilterMode(snapshot)
                    showOfferList(activity, id, snapshot, initialMode)
                } else if (stats.okBatches == 0 && stats.lastErrorCode != null && !canceled) {
                    val errorMsg = if (stats.lastErrorCode == BatchPolicy.CODE_SERVICE_TIMEOUT) {
                        text(activity, R.string.error_query_timeout)
                    } else {
                        text(activity, R.string.error_query_failed, stats.lastErrorCode, stats.lastErrorMessage)
                    }
                    showErrorDialog(id, errorMsg)
                } else {
                    showOfferList(activity, id, emptyList(), FilterMode.ALL)
                }
            }
        }

        fun updateProgress() {
            onUi(id) { activity ->
                progressDialog?.setMessage(
                    text(
                        activity,
                        R.string.progress_body,
                        label,
                        completedBatches,
                        batches.size,
                        queriedSkus,
                        requestedSkus,
                        collected.size,
                        accountSummary(activity),
                    ),
                )
            }
        }

        onUi(id) { activity ->
            showProgressDialog(
                activity,
                id,
                text(
                    activity,
                    R.string.progress_body,
                    label,
                    0,
                    batches.size,
                    0,
                    requestedSkus,
                    0,
                    accountSummary(activity),
                ),
                onStop = {
                    finishScan(canceled = true)
                },
            )
        }

        fun handleBatchDone(
            index: Int,
            code: Int,
            message: String,
            details: List<ProductDetails>,
            unfetched: List<UnfetchedProduct> = emptyList(),
        ) {
            if (finishedScan || !isCurrent(id)) return
            if (code == BillingClient.BillingResponseCode.OK) {
                okBatches += 1
                completedBatches += 1
                queriedSkus += batches[index].size
                for (product in details) {
                    seenProducts.add(product.productId)
                    for (offer in product.subscriptionOfferDetails.orEmpty()) {
                        val entry = buildOfferEntry(product, offer)
                        if (seenKeys.add(entry.dedupKey)) {
                            collected.add(entry)
                        }
                    }
                }
                for (item in unfetched) {
                    when (item.statusCode) {
                        UnfetchedProduct.StatusCode.NO_ELIGIBLE_OFFER -> {
                            unfetchedNoOffer += 1
                            noOfferSkus.add(item.productId)
                        }

                        UnfetchedProduct.StatusCode.PRODUCT_NOT_FOUND -> unfetchedNotFound += 1

                        UnfetchedProduct.StatusCode.INVALID_PRODUCT_ID_FORMAT -> unfetchedInvalid += 1

                        else -> unfetchedOther += 1
                    }
                }
                updateProgress()
                pump()
                return
            }

            lastErrorCode = code
            lastErrorMessage = message
            if (BatchPolicy.shouldRetry(code, attempts[index])) {
                attempts[index] += 1
                retriedBatches += 1
                concurrency = BatchPolicy.nextConcurrencyAfterFailure(concurrency, code)
                retryQueue.addLast(index)
                pauseUntil = maxOf(pauseUntil, SystemClock.uptimeMillis() + BatchPolicy.retryDelayMs(attempts[index]))
                Log.w(TAG, "Batch ${index + 1}/${batches.size} error=$code ($message); scheduling retry ${attempts[index]}")
                pump()
                return
            }

            failedBatches += 1
            if (code == BatchPolicy.CODE_SERVICE_TIMEOUT) {
                timedOutBatches += 1
            }
            completedBatches += 1
            queriedSkus += batches[index].size
            Log.w(TAG, "Batch ${index + 1}/${batches.size} failed permanently: code=$code ($message)")
            updateProgress()
            pump()
        }

        fun launchBatch(index: Int) {
            active += 1
            nextLaunchAt = SystemClock.uptimeMillis() + BatchPolicy.LAUNCH_INTERVAL_MS
            val done = AtomicBoolean(false)
            val watchdog = Runnable {
                if (!done.compareAndSet(false, true)) return@Runnable
                active -= 1
                handleBatchDone(index, BatchPolicy.CODE_SERVICE_TIMEOUT, "Batch timed out", emptyList())
            }
            uiHandler.postDelayed(watchdog, BatchPolicy.BATCH_TIMEOUT_MS)

            try {
                val productList = batches[index].map { sku ->
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(sku)
                        .setProductType(BillingClient.ProductType.SUBS)
                        .build()
                }
                val params = QueryProductDetailsParams.newBuilder()
                    .setProductList(productList)
                    .build()

                billing.queryProductDetailsAsync(
                    params,
                    ProductDetailsResponseListener { result, queryResult ->
                        uiHandler.post {
                            if (!done.compareAndSet(false, true)) return@post
                            uiHandler.removeCallbacks(watchdog)
                            active -= 1
                            handleBatchDone(
                                index,
                                result.responseCode,
                                result.debugMessage,
                                queryResult.productDetailsList,
                                queryResult.unfetchedProductList,
                            )
                        }
                    },
                )
            } catch (t: Throwable) {
                if (done.compareAndSet(false, true)) {
                    uiHandler.removeCallbacks(watchdog)
                    active -= 1
                    Log.e(TAG, "Batch ${index + 1} threw exception", t)
                    handleBatchDone(index, BatchPolicy.CODE_ERROR, t.javaClass.simpleName, emptyList())
                }
            }
        }

        pump = {
            if (!finishedScan && isCurrent(id)) {
                if (completedBatches == batches.size && active == 0) {
                    finishScan(canceled = false)
                } else if (!reconnecting && !pumpScheduled && active < concurrency && (retryQueue.isNotEmpty() || nextIndex < batches.size)) {
                    if (!billing.isReady && reconnectCount < 1) {
                        val activity = activityRef.get()
                        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                            reconnecting = true
                            reconnectCount += 1
                            connectBilling(
                                activity = activity,
                                id = id,
                                onReady = { freshClient ->
                                    billing = freshClient
                                    reconnecting = false
                                    pump()
                                },
                                onConnectFailed = { code, message ->
                                    reconnecting = false
                                    lastErrorCode = code
                                    lastErrorMessage = message
                                    finishScan(canceled = false)
                                },
                            )
                        } else {
                            finishScan(canceled = false)
                        }
                    } else {
                        val now = SystemClock.uptimeMillis()
                        val delay = maxOf(nextLaunchAt - now, pauseUntil - now, 0L)
                        if (delay > 0L) {
                            pumpScheduled = true
                            uiHandler.postDelayed(
                                {
                                    pumpScheduled = false
                                    pump()
                                },
                                delay,
                            )
                        } else {
                            val index = if (retryQueue.isNotEmpty()) retryQueue.removeFirst() else nextIndex++
                            launchBatch(index)
                            pump()
                        }
                    }
                }
            }
        }

        uiHandler.post { pump() }
    }

    private fun queryActiveSubscriptions() {
        if (closed) return
        val activity = activityRef.get() ?: return
        AccountHint.load(activity.applicationContext)
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        toastShort(R.string.status_querying_subs)

        connectBilling(
            activity = activity,
            id = currentId,
            onReady = { billing ->
                val done = AtomicBoolean(false)
                val watchdog = Runnable {
                    if (!done.compareAndSet(false, true)) return@Runnable
                    showErrorDialog(currentId, text(activity, R.string.error_query_timeout))
                }
                uiHandler.postDelayed(watchdog, BatchPolicy.BATCH_TIMEOUT_MS)
                try {
                    val params = QueryPurchasesParams.newBuilder()
                        .setProductType(BillingClient.ProductType.SUBS)
                        .includeSuspendedSubscriptions(true)
                        .build()
                    billing.queryPurchasesAsync(params) { result, purchases ->
                        uiHandler.post {
                            if (!done.compareAndSet(false, true)) return@post
                            uiHandler.removeCallbacks(watchdog)
                            if (!isCurrent(currentId)) return@post
                            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                                showErrorDialog(
                                    currentId,
                                    text(activity, R.string.error_subs_failed, result.responseCode, result.debugMessage),
                                )
                                return@post
                            }
                            val list = purchases.orEmpty()
                            suspendedTokens = list.filter { it.isSuspended }.map { it.purchaseToken }.toSet()
                            showSubscriptionsDialog(currentId, list, cachedCountryCode)
                        }
                    }
                } catch (t: Throwable) {
                    if (done.compareAndSet(false, true)) {
                        uiHandler.removeCallbacks(watchdog)
                        showErrorDialog(currentId, text(activity, R.string.error_query_exception, t.javaClass.simpleName))
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun recordPlayCompatibility(context: Context, billing: BillingClient) {
        val playVersion = runCatching {
            val info = context.packageManager.getPackageInfo("com.android.vending", 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName ?: "unknown"} ($code)"
        }.getOrDefault("unknown")
        val subs = runCatching { billing.isFeatureSupported(BillingClient.FeatureType.SUBSCRIPTIONS).responseCode }.getOrNull()
        val details = runCatching { billing.isFeatureSupported(BillingClient.FeatureType.PRODUCT_DETAILS).responseCode }.getOrNull()
        val update = runCatching { billing.isFeatureSupported(BillingClient.FeatureType.SUBSCRIPTIONS_UPDATE).responseCode }.getOrNull()
        HookDiagnostics.recordPlayCompatibility(
            "$playVersion | SUBS=${subs ?: "?"} DETAILS=${details ?: "?"} UPDATE=${update ?: "?"}",
        )
    }

    private fun fetchBillingCountry(billing: BillingClient) {
        if (cachedCountryCode != null) return
        runCatching {
            val params = GetBillingConfigParams.newBuilder().build()
            billing.getBillingConfigAsync(params) { result, config ->
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    val country = config?.countryCode?.trim()?.uppercase().orEmpty()
                    if (country.isNotEmpty()) {
                        cachedCountryCode = country
                        HookDiagnostics.recordBillingCountry(country)
                    }
                }
            }
        }
    }

    private fun showSubscriptionsDialog(
        id: Int,
        purchases: List<Purchase>,
        countryCode: String?,
    ) {
        onUi(id) { activity ->
            val relevant = purchases.map(::toRecord).filter { it.packageName == SubscriptionPolicy.GOOGLE_ONE_PACKAGE }
            if (relevant.isEmpty()) {
                AlertDialog.Builder(activity)
                    .setTitle(text(activity, R.string.dialog_subs_title))
                    .setMessage(text(activity, R.string.dialog_subs_empty, accountSummary(activity)))
                    .setPositiveButton(text(activity, R.string.action_account)) { _, _ ->
                        if (isCurrent(id)) showAccountPicker(activity, id, emptyList(), FilterMode.ALL, rescanOnSelect = false)
                    }
                    .setNeutralButton(text(activity, R.string.action_payments_activity)) { _, _ ->
                        openPaymentsActivity(activity)
                    }
                    .setNegativeButton(text(activity, R.string.action_ok), null)
                    .show()
                return@onUi
            }
            val summary = buildString {
                append("Account: ${accountSummary(activity)}\n")
                if (!countryCode.isNullOrBlank()) {
                    append("Play billing country: $countryCode\n")
                }
                append('\n')
                append("Active & suspended Google One subscriptions:\n")
                for (record in relevant) {
                    append(formatRecordBlock(record))
                    append('\n')
                }
            }
            AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.dialog_subs_title))
                .setMessage(summary.trimEnd())
                .setPositiveButton(text(activity, R.string.action_copy)) { _, _ ->
                    copyToClipboard(activity, summary)
                }
                .setNeutralButton(text(activity, R.string.action_payments_activity)) { _, _ ->
                    openPaymentsActivity(activity)
                }
                .setNegativeButton(text(activity, R.string.action_close), null)
                .show()
        }
    }

    private fun connectBilling(
        activity: Activity,
        id: Int,
        autoReconnect: Boolean = true,
        fetchCountry: Boolean = true,
        onReady: (BillingClient) -> Unit,
        onConnectFailed: (Int, String) -> Unit,
    ) {
        client?.endConnection()
        client = null
        val setupHandled = AtomicBoolean(false)
        val watchdog = Runnable {
            if (!setupHandled.compareAndSet(false, true)) return@Runnable
            if (isCurrent(id)) {
                onConnectFailed(BatchPolicy.CODE_SERVICE_TIMEOUT, "Billing connection timed out")
            }
        }
        uiHandler.postDelayed(watchdog, BatchPolicy.BATCH_TIMEOUT_MS)

        try {
            val pendingParams = PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .build()
            val billingBuilder = BillingClient.newBuilder(activity.applicationContext)
                .setListener(
                    PurchasesUpdatedListener { result, purchases ->
                        handleCheckoutCallback(
                            id = requestId,
                            responseCode = result.responseCode,
                            subResponseCode = result.onPurchasesUpdatedSubResponseCode,
                            callbackPurchases = purchases.orEmpty(),
                            debugMessage = result.debugMessage,
                        )
                    },
                )
                .enablePendingPurchases(pendingParams)
            if (autoReconnect) {
                billingBuilder.enableAutoServiceReconnection()
            }
            val billing = billingBuilder.build()
            client = billing
            billing.startConnection(
                object : BillingClientStateListener {
                    override fun onBillingSetupFinished(result: BillingResult) {
                        uiHandler.post {
                            if (!setupHandled.compareAndSet(false, true)) return@post
                            uiHandler.removeCallbacks(watchdog)
                            if (!isCurrent(id)) return@post
                            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                                recordPlayCompatibility(activity.applicationContext, billing)
                                if (fetchCountry) fetchBillingCountry(billing)
                                onReady(billing)
                            } else {
                                onConnectFailed(result.responseCode, result.debugMessage)
                            }
                        }
                    }

                    override fun onBillingServiceDisconnected() {
                        Log.w(TAG, "Play Billing service disconnected")
                    }
                },
            )
        } catch (t: Throwable) {
            if (setupHandled.compareAndSet(false, true)) {
                uiHandler.removeCallbacks(watchdog)
                Log.e(TAG, "BillingClient init failed", t)
                onConnectFailed(BatchPolicy.CODE_ERROR, t.javaClass.simpleName)
            }
        }
    }

    private fun buildOfferEntry(
        product: ProductDetails,
        offer: ProductDetails.SubscriptionOfferDetails,
    ): OfferEntry {
        val phases = offer.pricingPhases.pricingPhaseList.map { phase ->
            OfferPhase(
                amountMicros = phase.priceAmountMicros,
                formattedPrice = phase.formattedPrice,
                billingPeriod = phase.billingPeriod,
                billingCycles = phase.billingCycleCount,
                recurrenceMode = phase.recurrenceMode,
                currencyCode = phase.priceCurrencyCode.orEmpty(),
            )
        }
        return OfferEntry(product, offer, phases)
    }

    private fun sortOffers(entries: List<OfferEntry>): List<OfferEntry> = entries.sortedWith(
        compareByDescending<OfferEntry> { it.kindRank }
            .thenByDescending { it.ultraRank }
            .thenByDescending { it.freeDays }
            .thenBy { it.renewalMicros }
            .thenByDescending { it.discountPct }
            .thenBy { it.product.productId }
            .thenBy { it.details.offerId ?: it.details.basePlanId },
    )

    private fun defaultFilterMode(offers: List<OfferEntry>): FilterMode = when {
        offers.any { it.isUltra && it.isFreeIntro } -> FilterMode.ULTRA_FREE_TRIALS
        else -> FilterMode.FREE_TRIALS
    }

    private fun filterOffers(allOffers: List<OfferEntry>, mode: FilterMode): List<OfferEntry> = when (mode) {
        FilterMode.ULTRA_FREE_TRIALS -> allOffers.filter { it.isUltra && it.isFreeIntro }
        FilterMode.ULTRA_ALL -> allOffers.filter { it.isUltra && it.isFreeIntro }
        FilterMode.FREE_TRIALS -> allOffers.filter { it.isFreeIntro }
        FilterMode.ADDON_FREE_TRIALS -> allOffers.filter { it.isFreeIntro && it.category == SkuCategory.ADDON }
        FilterMode.TRIALS_AND_PROMOS -> allOffers.filter { it.isFreeIntro }
        FilterMode.ALL -> allOffers.filter { it.isFreeIntro }
    }

    private fun showOfferList(activity: Activity, id: Int, allOffers: List<OfferEntry>, mode: FilterMode) {
        val freeTrialsOnly = allOffers.filter { it.isFreeIntro }
        if (freeTrialsOnly.isEmpty()) {
            val emptyRes = if (allOffers.isEmpty()) R.string.dialog_offers_empty else R.string.dialog_no_free_trials
            AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.dialog_offers_title))
                .setMessage(text(activity, emptyRes, accountSummary(activity)))
                .setPositiveButton(text(activity, R.string.action_india_scan)) { _, _ ->
                    if (isCurrent(id)) scanSkus(SkuCatalog.indiaScanSkus(), text(activity, R.string.scan_label_india), FilterMode.FREE_TRIALS)
                }
                .setNeutralButton(text(activity, R.string.action_account)) { _, _ ->
                    if (isCurrent(id)) showAccountPicker(activity, id, freeTrialsOnly, FilterMode.FREE_TRIALS, rescanOnSelect = true)
                }
                .setNegativeButton(text(activity, R.string.action_close), null)
                .show()
            return
        }

        val filtered = filterOffers(freeTrialsOnly, mode)
        val effectiveMode = if (filtered.isNotEmpty()) mode else FilterMode.FREE_TRIALS
        val visible = if (filtered.isNotEmpty()) filtered else freeTrialsOnly
        val observed = SkuCatalog.observedCount()
        val liveSuffix = if (observed > 0) text(activity, R.string.title_live_suffix, observed) else ""
        val currency = freeTrialsOnly.firstNotNullOfOrNull { it.currencyCode.takeIf(String::isNotEmpty) }.orEmpty()
        val currencySuffix = if (currency.isNotEmpty()) " | $currency" else ""
        val suffix = currencySuffix + liveSuffix

        val title = when (effectiveMode) {
            FilterMode.ULTRA_FREE_TRIALS -> text(activity, R.string.dialog_ultra_trials_count, visible.size, freeTrialsOnly.size) + suffix
            FilterMode.ADDON_FREE_TRIALS -> text(activity, R.string.dialog_addon_trials_count, visible.size, freeTrialsOnly.size) + suffix
            else -> text(activity, R.string.dialog_trials_count, visible.size, freeTrialsOnly.size) + suffix
        }

        val rawStackCandidates = toTrialStackCandidates(freeTrialsOnly)
        val stackGroups = TrialStackPolicy.partitionByFamily(rawStackCandidates)
        val dialogBuilder = AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(visible.map { it.rowLabel(activity) }.toTypedArray()) { _, index ->
                if (isCurrent(id)) {
                    showOfferDetail(activity, id, visible[index], freeTrialsOnly, effectiveMode)
                }
            }
            .setPositiveButton(text(activity, R.string.action_filter)) { _, _ ->
                if (isCurrent(id)) showFilterPicker(activity, id, freeTrialsOnly, effectiveMode)
            }
            .setNegativeButton(text(activity, R.string.action_close), null)
        if (stackGroups.any { it.selection.included.size >= 2 }) {
            dialogBuilder.setNeutralButton(text(activity, R.string.action_stack_trials)) { _, _ ->
                if (isCurrent(id)) {
                    val productMap = freeTrialsOnly.associate { it.product.productId to it.product }
                    showTrialStackGroups(
                        activity = activity,
                        id = id,
                        productMap = productMap,
                        rawCandidates = rawStackCandidates,
                        includeRiskyLong = false,
                    ) {
                        scanSkus(SkuCatalog.indiaScanSkus(), text(activity, R.string.scan_label_india), FilterMode.FREE_TRIALS)
                    }
                }
            }
        } else {
            dialogBuilder.setNeutralButton(text(activity, R.string.action_add_sku)) { _, _ ->
                if (isCurrent(id)) showCustomSkuDialog(activity)
            }
        }
        dialogBuilder.show()
    }

    private fun showFilterPicker(activity: Activity, id: Int, allOffers: List<OfferEntry>, current: FilterMode) {
        val freeTrialsOnly = allOffers.filter { it.isFreeIntro }
        val ultraFreeCount = freeTrialsOnly.count { it.isUltra }
        val addonFreeCount = freeTrialsOnly.count { it.category == SkuCategory.ADDON }
        val trialCount = freeTrialsOnly.size
        val modes = listOf(
            FilterMode.FREE_TRIALS,
            FilterMode.ADDON_FREE_TRIALS,
            FilterMode.ULTRA_FREE_TRIALS,
        )
        val labels = arrayOf(
            text(activity, R.string.filter_free_trials, trialCount),
            text(activity, R.string.filter_addon_free_trials, addonFreeCount),
            text(activity, R.string.filter_ultra_free_trials, ultraFreeCount),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.dialog_filter_title))
            .setSingleChoiceItems(labels, modes.indexOf(current).coerceAtLeast(0)) { dialog, which ->
                dialog.dismiss()
                if (isCurrent(id)) {
                    val chosen = modes[which]
                    val target = filterOffers(freeTrialsOnly, chosen)
                    if (target.isEmpty()) {
                        toastShort(R.string.status_filter_empty)
                        showOfferList(activity, id, freeTrialsOnly, current)
                    } else {
                        showOfferList(activity, id, freeTrialsOnly, chosen)
                    }
                }
            }
            .setPositiveButton(text(activity, R.string.action_account)) { _, _ ->
                if (isCurrent(id)) showAccountPicker(activity, id, freeTrialsOnly, current, rescanOnSelect = true)
            }
            .setNeutralButton(text(activity, R.string.action_multi_cart)) { _, _ ->
                if (isCurrent(id)) showMultiCartPicker(activity, id, freeTrialsOnly)
            }
            .setNegativeButton(text(activity, R.string.action_copy_report)) { _, _ ->
                if (isCurrent(id)) {
                    copyToClipboard(activity, formatScanReport(activity, freeTrialsOnly))
                }
            }
            .show()
    }

    private fun toMultiCartItem(offer: OfferEntry): MultiCartItem = MultiCartItem(
        productId = offer.product.productId,
        basePlanId = offer.details.basePlanId,
        offerId = offer.details.offerId,
        offerToken = offer.details.offerToken,
        phases = offer.phases,
        hasInstallmentPlan = offer.rawMeta.hasInstallmentPlan,
        offerTags = offer.details.offerTags,
    )

    private fun showMultiCartPicker(
        activity: Activity,
        id: Int,
        allOffers: List<OfferEntry>,
        stage: String = "custom_multi_cart",
        targetRecurringPeriod: String? = null,
        verifiedOkProducts: Set<String> = emptySet(),
        failedProducts: Set<String> = emptySet(),
        onlySixMonthOffers: Boolean = false,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        val pickerIndices = MultiCartPolicy.selectPickerIndices(
            items = allOffers.map(::toMultiCartItem),
            includeRiskyLong = false,
            targetRecurringPeriod = targetRecurringPeriod,
            onlySixMonthOffers = onlySixMonthOffers,
        )
        val candidates = pickerIndices.map(allOffers::get).take(60)
        if (candidates.isEmpty()) {
            showErrorDialog(id, text(activity, R.string.multi_cart_invalid, MultiCartPolicy.ValidationError.TOO_FEW.name))
            return
        }
        val hasVerifiedOk = verifiedOkProducts.any { ok -> candidates.any { it.product.productId == ok } }
        val hasOpenUnrestricted = candidates.any { offer ->
            val pid = offer.product.productId
            pid !in failedProducts && toMultiCartItem(offer).isOpenUnrestricted
        }
        var defaultCount = 0
        val checked = BooleanArray(candidates.size) { index ->
            val offer = candidates[index]
            val productId = offer.product.productId
            if (productId in failedProducts) {
                false
            } else if (hasVerifiedOk) {
                productId in verifiedOkProducts
            } else if (onlySixMonthOffers) {
                true
            } else if (hasOpenUnrestricted) {
                val open = toMultiCartItem(offer).isOpenUnrestricted
                if (open && defaultCount < 7) {
                    defaultCount += 1
                    true
                } else {
                    false
                }
            } else {
                val clean = !MultiCartPolicy.isHighConflictSku(productId)
                if (clean && defaultCount < 7) {
                    defaultCount += 1
                    true
                } else {
                    false
                }
            }
        }
        val labels = candidates.map { offer ->
            val item = toMultiCartItem(offer)
            val offerTag = offer.details.offerId ?: offer.details.basePlanId
            val price = OfferPricing.formatCompactPrice(offer.phases, offer.isEft)
            val statusPrefix = when {
                offer.product.productId in verifiedOkProducts -> "[OK] "
                offer.product.productId in failedProducts -> "[BAD] "
                else -> ""
            }
            val riskTag = when {
                item.isOpenUnrestricted -> "/OPEN"
                MultiCartPolicy.isWinbackSku(offer.product.productId) -> "/WINBACK"
                MultiCartPolicy.isOemNumberedSku(offer.product.productId) -> "/OEM"
                MultiCartPolicy.isHighConflictSku(offer.product.productId) -> "/GATED"
                else -> "/SAFE"
            }
            val recTag = item.recurringPeriod.ifBlank { "?" }
            "$statusPrefix${offer.product.productId} ($offerTag) | $price [$recTag$riskTag]"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.multi_cart_pick_title, candidates.size))
            .setMultiChoiceItems(labels, checked) { _, index, isChecked ->
                checked[index] = isChecked
            }
            .setPositiveButton(text(activity, R.string.action_checkout)) { _, _ ->
                if (!isCurrent(id)) return@setPositiveButton
                val picked = candidates.filterIndexed { index, _ -> checked[index] }
                if (picked.isEmpty()) {
                    showErrorDialog(id, text(activity, R.string.multi_cart_invalid, MultiCartPolicy.ValidationError.TOO_FEW.name))
                    return@setPositiveButton
                }
                val items = picked.map(::toMultiCartItem)
                val orderedPicked = MultiCartPolicy.sortIndicesForMultiLine(items).map(picked::get)
                val issue = MultiCartPolicy.validate(
                    orderedPicked.map(::toMultiCartItem),
                    MultiCartPolicy.Rules(minItems = 1, maxItems = 18, requireSameRecurringPeriod = true),
                )
                if (issue != null) {
                    showErrorDialog(id, text(activity, R.string.multi_cart_invalid, issue.name))
                } else {
                    refreshAndLaunchMultiCart(
                        activity = activity,
                        id = id,
                        reviewedOffers = orderedPicked,
                        stage = stage,
                        requireSameRecurring = true,
                        allOffers = allOffers,
                        targetRecurringPeriod = targetRecurringPeriod,
                        verifiedOkProducts = verifiedOkProducts,
                        failedProducts = failedProducts,
                    )
                }
            }
            .setNeutralButton(text(activity, R.string.action_seq_queue)) { _, _ ->
                if (!isCurrent(id)) return@setNeutralButton
                val picked = candidates.filterIndexed { index, _ -> checked[index] }.ifEmpty { candidates }
                launchSequentialQueueFromOffers(
                    activity = activity,
                    id = id,
                    title = text(activity, R.string.action_seq_queue),
                    offers = picked,
                )
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun startMegaCartFlow(safe: Boolean) {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        toastShort(R.string.status_querying_trial_stack)
        val querySkus = MultiCartPolicy.megaCartProductIds(safe)
        val stage = if (safe) "mega_cart_safe" else "mega_cart_all"
        connectBilling(
            activity = activity,
            id = currentId,
            autoReconnect = false,
            fetchCountry = true,
            onReady = { billing ->
                querySingleBatchProducts(billing, currentId, querySkus, stage) { outcome ->
                    if (outcome.scanState == OfferScanState.UNAVAILABLE) {
                        onUi(currentId) { currentActivity ->
                            showErrorDialog(
                                currentId,
                                text(currentActivity, R.string.error_scan_incomplete, outcome.formatIncompleteBreakdown()),
                            )
                        }
                        return@querySingleBatchProducts
                    }
                    val entries = outcome.products.flatMap { product ->
                        product.subscriptionOfferDetails.orEmpty().map { offer ->
                            buildOfferEntry(product, offer)
                        }
                    }
                    val plan = MultiCartPolicy.selectMegaCart(entries.map(::toMultiCartItem), safe)
                    val selected = plan.selectedIndices.map(entries::get)
                    onUi(currentId) { currentActivity ->
                        if (selected.isEmpty()) {
                            showErrorDialog(currentId, text(currentActivity, R.string.mega_cart_empty, accountSummary(currentActivity)))
                        } else {
                            checkActiveAndConfirmMultiCart(
                                activity = currentActivity,
                                id = currentId,
                                picked = selected,
                                stage = stage,
                                requireSameRecurring = true,
                                allOffers = entries,
                            )
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun checkActiveAndConfirmMultiCart(
        activity: Activity,
        id: Int,
        picked: List<OfferEntry>,
        stage: String,
        requireSameRecurring: Boolean = true,
        allOffers: List<OfferEntry> = picked,
        targetRecurringPeriod: String? = null,
        verifiedOkProducts: Set<String> = emptySet(),
        failedProducts: Set<String> = emptySet(),
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        withReadyBilling(activity, id) { billing ->
            queryGoogleOneRecords(billing, id) { ok, records ->
                onUi(id) { currentActivity ->
                    if (ok && records.isNotEmpty()) {
                        val summary = records.joinToString("\n") { "- ${formatRecordLabel(it)}" }
                        AlertDialog.Builder(currentActivity)
                            .setTitle(text(currentActivity, R.string.conflict_title))
                            .setMessage(text(currentActivity, R.string.multi_cart_conflict, accountSummary(currentActivity), summary))
                            .setPositiveButton(text(currentActivity, R.string.action_account)) { _, _ ->
                                if (isCurrent(id)) showAccountPicker(currentActivity, id, emptyList(), FilterMode.ALL, rescanOnSelect = false)
                            }
                            .setNeutralButton(text(currentActivity, R.string.action_manage_play)) { _, _ ->
                                openPlaySubscriptions(currentActivity)
                            }
                            .setNegativeButton(text(currentActivity, R.string.action_new_anyway)) { _, _ ->
                                if (isCurrent(id)) {
                                    showMultiCartConfirmDialog(
                                        activity = currentActivity,
                                        id = id,
                                        picked = picked,
                                        stage = stage,
                                        requireSameRecurring = requireSameRecurring,
                                        allOffers = allOffers,
                                        targetRecurringPeriod = targetRecurringPeriod,
                                        verifiedOkProducts = verifiedOkProducts,
                                        failedProducts = failedProducts,
                                    )
                                }
                            }
                            .show()
                    } else {
                        showMultiCartConfirmDialog(
                            activity = currentActivity,
                            id = id,
                            picked = picked,
                            stage = stage,
                            requireSameRecurring = requireSameRecurring,
                            allOffers = allOffers,
                            targetRecurringPeriod = targetRecurringPeriod,
                            verifiedOkProducts = verifiedOkProducts,
                            failedProducts = failedProducts,
                        )
                    }
                }
            }
        }
    }

    private fun showMultiCartConfirmDialog(
        activity: Activity,
        id: Int,
        picked: List<OfferEntry>,
        stage: String,
        requireSameRecurring: Boolean,
        allOffers: List<OfferEntry> = picked,
        targetRecurringPeriod: String? = null,
        verifiedOkProducts: Set<String> = emptySet(),
        failedProducts: Set<String> = emptySet(),
    ) {
        val items = picked.map(::toMultiCartItem)
        val recurringLabel = items.mapNotNull { it.recurringPeriod.takeIf(String::isNotEmpty) }.distinct().joinToString("/").ifEmpty { "?" }
        val lines = picked.mapIndexed { idx, offer ->
            val offerTag = offer.details.offerId ?: offer.details.basePlanId
            val price = OfferPricing.formatCompactPrice(offer.phases, offer.isEft)
            "${idx + 1}. ${offer.product.productId} ($offerTag) | $price"
        }.joinToString("\n")
        val message = text(activity, R.string.multi_cart_confirm, accountSummary(activity), picked.size, recurringLabel, lines, "")
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.multi_cart_title, picked.size))
            .setMessage(message)
            .setPositiveButton(text(activity, R.string.action_checkout)) { _, _ ->
                if (isCurrent(id)) {
                    refreshAndLaunchMultiCart(
                        activity = activity,
                        id = id,
                        reviewedOffers = picked,
                        stage = stage,
                        requireSameRecurring = requireSameRecurring,
                        allOffers = allOffers,
                        targetRecurringPeriod = targetRecurringPeriod,
                        verifiedOkProducts = verifiedOkProducts,
                        failedProducts = failedProducts,
                    )
                }
            }
            .setNeutralButton(text(activity, R.string.action_edit_cart)) { _, _ ->
                if (isCurrent(id)) {
                    showMultiCartPicker(
                        activity = activity,
                        id = id,
                        allOffers = allOffers,
                        stage = stage,
                        targetRecurringPeriod = targetRecurringPeriod,
                        verifiedOkProducts = verifiedOkProducts,
                        failedProducts = failedProducts,
                    )
                }
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun refreshAndLaunchMultiCart(
        activity: Activity,
        id: Int,
        reviewedOffers: List<OfferEntry>,
        stage: String,
        requireSameRecurring: Boolean,
        allOffers: List<OfferEntry> = reviewedOffers,
        targetRecurringPeriod: String? = null,
        verifiedOkProducts: Set<String> = emptySet(),
        failedProducts: Set<String> = emptySet(),
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        val reviewedItems = reviewedOffers.map(::toMultiCartItem)
        val rules = MultiCartPolicy.Rules(minItems = 1, maxItems = 18, requireSameRecurringPeriod = requireSameRecurring)
        val preIssue = MultiCartPolicy.validate(reviewedItems, rules)
        if (preIssue != null) {
            showErrorDialog(id, text(activity, R.string.multi_cart_invalid, preIssue.name))
            return
        }
        AccountHint.setAutoInjectionSuppressed(false)
        toastShort(R.string.status_refreshing_offer)
        connectBilling(
            activity = activity,
            id = id,
            autoReconnect = false,
            fetchCountry = false,
            onReady = { billing ->
                querySingleBatchProducts(billing, id, reviewedItems.map { it.productId }, "${stage}_refresh") { outcome ->
                    if (!isCurrent(id)) return@querySingleBatchProducts
                    if (outcome.failedBatchCount > 0 || outcome.scanState == OfferScanState.UNAVAILABLE) {
                        onUi(id) { currentActivity ->
                            showErrorDialog(id, text(currentActivity, R.string.error_scan_incomplete, outcome.formatIncompleteBreakdown()))
                        }
                        return@querySingleBatchProducts
                    }
                    val freshByProduct = outcome.products.associateBy { it.productId }
                    val matchedOffers = mutableListOf<OfferEntry>()
                    val changedProducts = mutableListOf<String>()
                    for (reviewed in reviewedItems) {
                        val freshOffer = freshByProduct[reviewed.productId]?.let { product ->
                            product.subscriptionOfferDetails.orEmpty()
                                .map { buildOfferEntry(product, it) }
                                .firstOrNull { MultiCartPolicy.termsMatch(reviewed, toMultiCartItem(it)) }
                        }
                        if (freshOffer != null) {
                            matchedOffers.add(freshOffer)
                        } else {
                            changedProducts.add(reviewed.productId)
                        }
                    }
                    onUi(id) { currentActivity ->
                        if (changedProducts.isNotEmpty() || matchedOffers.size != reviewedItems.size) {
                            val reasons = outcome.unfetchedByProductId()
                            val summary = changedProducts.joinToString(", ") { sku ->
                                val reason = reasons[sku]?.let(::unfetchedStatusLabel)
                                if (reason != null) "$sku [$reason]" else sku
                            }
                            if (matchedOffers.isEmpty()) {
                                showErrorDialog(id, text(currentActivity, R.string.multi_cart_changed, summary))
                            } else {
                                AlertDialog.Builder(currentActivity)
                                    .setTitle(text(currentActivity, R.string.stack_refresh_partial_title))
                                    .setMessage(text(currentActivity, R.string.multi_cart_partial_refresh_message, summary, matchedOffers.size))
                                    .setPositiveButton(text(currentActivity, R.string.action_continue_remaining, matchedOffers.size)) { _, _ ->
                                        if (isCurrent(id)) {
                                            launchVerifiedMultiCart(
                                                activity = currentActivity,
                                                billing = billing,
                                                id = id,
                                                matchedOffers = matchedOffers,
                                                stage = stage,
                                                requireSameRecurring = requireSameRecurring,
                                                rules = rules,
                                                allOffers = allOffers,
                                                targetRecurringPeriod = targetRecurringPeriod,
                                                verifiedOkProducts = verifiedOkProducts,
                                                failedProducts = failedProducts + changedProducts,
                                            )
                                        }
                                    }
                                    .setNegativeButton(text(currentActivity, R.string.action_cancel), null)
                                    .show()
                            }
                            return@onUi
                        }
                        if (matchedOffers.size > 1) {
                            queryGoogleOneRecords(billing, id) { ok, records ->
                                val activeExisting = records.filter { it.isPurchased || it.isPending }
                                onUi(id) { activeActivity ->
                                    if (ok && activeExisting.isNotEmpty()) {
                                        val existingSummary = activeExisting.joinToString("\n") { "- ${formatRecordLabel(it)}" }
                                        AlertDialog.Builder(activeActivity)
                                            .setTitle(text(activeActivity, R.string.conflict_title))
                                            .setMessage(text(activeActivity, R.string.multi_cart_existing_sub_block, existingSummary))
                                            .setPositiveButton(text(activeActivity, R.string.action_seq_queue)) { _, _ ->
                                                if (isCurrent(id)) {
                                                    startSequentialQueueFlow(TrialStackPolicy.SequentialMode.INDIA_SAME_SKU_CHAINS)
                                                }
                                            }
                                            .setNeutralButton(text(activeActivity, R.string.action_account)) { _, _ ->
                                                if (isCurrent(id)) showAccountPicker(activeActivity, id, emptyList(), FilterMode.FREE_TRIALS, rescanOnSelect = false)
                                            }
                                            .setNegativeButton(text(activeActivity, R.string.action_new_anyway)) { _, _ ->
                                                if (isCurrent(id)) {
                                                    launchVerifiedMultiCart(
                                                        activity = activeActivity,
                                                        billing = billing,
                                                        id = id,
                                                        matchedOffers = matchedOffers,
                                                        stage = stage,
                                                        requireSameRecurring = requireSameRecurring,
                                                        rules = rules,
                                                        allOffers = allOffers,
                                                        targetRecurringPeriod = targetRecurringPeriod,
                                                        verifiedOkProducts = verifiedOkProducts,
                                                        failedProducts = failedProducts,
                                                    )
                                                }
                                            }
                                            .show()
                                    } else {
                                        launchVerifiedMultiCart(
                                            activity = activeActivity,
                                            billing = billing,
                                            id = id,
                                            matchedOffers = matchedOffers,
                                            stage = stage,
                                            requireSameRecurring = requireSameRecurring,
                                            rules = rules,
                                            allOffers = allOffers,
                                            targetRecurringPeriod = targetRecurringPeriod,
                                            verifiedOkProducts = verifiedOkProducts,
                                            failedProducts = failedProducts,
                                        )
                                    }
                                }
                            }
                        } else {
                            launchVerifiedMultiCart(
                                activity = currentActivity,
                                billing = billing,
                                id = id,
                                matchedOffers = matchedOffers,
                                stage = stage,
                                requireSameRecurring = requireSameRecurring,
                                rules = rules,
                                allOffers = allOffers,
                                targetRecurringPeriod = targetRecurringPeriod,
                                verifiedOkProducts = verifiedOkProducts,
                                failedProducts = failedProducts,
                            )
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(id, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun launchVerifiedMultiCart(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        matchedOffers: List<OfferEntry>,
        stage: String,
        requireSameRecurring: Boolean,
        rules: MultiCartPolicy.Rules,
        allOffers: List<OfferEntry> = matchedOffers,
        targetRecurringPeriod: String? = null,
        verifiedOkProducts: Set<String> = emptySet(),
        failedProducts: Set<String> = emptySet(),
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        val freshItems = matchedOffers.map(::toMultiCartItem)
        val paidItem = freshItems.firstOrNull { !it.isFreeFirstPhase }
        if (paidItem != null) {
            showErrorDialog(id, text(activity, R.string.error_paid_offer_blocked, paidItem.productId))
            return
        }
        val postIssue = MultiCartPolicy.validate(freshItems, rules)
        if (postIssue != null) {
            showErrorDialog(id, text(activity, R.string.multi_cart_invalid, postIssue.name))
            return
        }
        if (!billing.isReady) {
            showErrorDialog(id, text(activity, R.string.error_disconnected))
            return
        }
        try {
            val paramsList = matchedOffers.map { offer ->
                BillingFlowParams.ProductDetailsParams.newBuilder()
                    .setProductDetails(offer.product)
                    .setOfferToken(offer.details.offerToken)
                    .build()
            }
            val flowParams = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(paramsList)
                .build()
            val digestPrefix = MultiCartPolicy.cartDigest(freshItems).take(12)
            val traceItems = matchedOffers.joinToString(",") {
                "${it.product.productId}[${it.details.offerId ?: it.details.basePlanId}]"
            }
            recordLaunchTrace(
                flow = "$stage(${matchedOffers.size},dig=$digestPrefix)",
                itemsSummary = traceItems,
                mode = "new",
                currencies = freshItems.map { it.currencyCode },
            )
            pendingMultiCart = PendingMultiCart(
                offers = matchedOffers,
                stage = stage,
                requireSameRecurring = requireSameRecurring,
                allOffers = allOffers,
                targetRecurringPeriod = targetRecurringPeriod,
                verifiedOkProducts = verifiedOkProducts,
                failedProducts = failedProducts,
            )
            executeBillingFlow(
                activity = activity,
                billing = billing,
                id = id,
                skuLabel = "$stage:${matchedOffers.size}_skus",
                params = flowParams,
                expectedProducts = matchedOffers.map { it.product.productId }.toSet(),
            )
        } catch (t: Throwable) {
            pendingMultiCart = null
            awaitingCheckoutCallback = false
            Log.e(TAG, "Multi-cart launch threw", t)
            showErrorDialog(id, text(activity, R.string.error_checkout_exception, t.javaClass.simpleName))
        }
    }

    private fun accountSummary(activity: Activity): String {
        if (AccountHint.isPlayDefaultMode) {
            return text(activity, R.string.account_play_default_short)
        }
        AccountHint.selectedAccount?.let { return it }
        val observed = AccountHint.observedAccount
            ?: return if (AccountHint.googleAccounts(activity).size > 1) {
                text(activity, R.string.account_auto_unpinned_multi)
            } else {
                text(activity, R.string.account_auto_pending_short)
            }
        return text(activity, R.string.account_auto_short, observed)
    }

    private fun trialStackAccountSummary(activity: Activity): String = accountSummary(activity)

    private fun showAccountPicker(
        activity: Activity,
        id: Int,
        allOffers: List<OfferEntry>,
        mode: FilterMode,
        rescanOnSelect: Boolean,
        onAccountSelected: (() -> Unit)? = null,
    ) {
        val accounts = AccountHint.googleAccounts(activity)
        val observed = AccountHint.observedAccount
        val autoLabel = if (observed != null) {
            text(activity, R.string.account_auto_detected, observed)
        } else {
            text(activity, R.string.account_auto_pending)
        }
        val playDefaultLabel = text(activity, R.string.account_play_default)
        val entries = (listOf(autoLabel, playDefaultLabel) + accounts).toTypedArray()
        val selected = AccountHint.selectedAccount
        val checked = when {
            AccountHint.isPlayDefaultMode -> 1
            selected == null -> 0
            else -> accounts.indexOf(selected).let { if (it < 0) 0 else it + 2 }
        }
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.dialog_account_title))
            .setSingleChoiceItems(entries, checked) { dialog, index ->
                dialog.dismiss()
                if (!isCurrent(id)) return@setSingleChoiceItems
                val choice = when (index) {
                    0 -> null
                    1 -> AccountHint.MODE_PLAY_DEFAULT
                    else -> accounts[index - 2]
                }
                AccountHint.select(activity, choice)
                client?.endConnection()
                client = null
                suspendedTokens = emptySet()
                cachedCountryCode = null
                HookDiagnostics.clearBillingCountry()
                lastNoOfferSkus = emptyList()
                toastShort(R.string.status_account_saved, accountSummary(activity))
                if (onAccountSelected != null) {
                    onAccountSelected()
                } else if (rescanOnSelect) {
                    scanSkus(SkuCatalog.quickSkus(), text(activity, R.string.scan_label_quick))
                }
            }
            .setNegativeButton(text(activity, R.string.action_cancel)) { _, _ ->
                if (isCurrent(id) && allOffers.isNotEmpty()) showOfferList(activity, id, allOffers, mode)
            }
            .show()
        if (accounts.isEmpty()) {
            Toast.makeText(activity, text(activity, R.string.status_account_list_empty), Toast.LENGTH_LONG).show()
        }
    }

    private fun buildDiagnosticsReport(activity: Activity): String {
        syncObservedAccount(activity)
        val hostVersion = runCatching {
            val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName.orEmpty()} ($code)"
        }.getOrDefault("unknown")

        val maskedEffective = if (AccountHint.isPlayDefaultMode) {
            "Play Store default (no override)"
        } else {
            AccountHint.effectiveAccount?.let(AccountHint::mask) ?: "Auto (Play default)"
        }
        val maskedObserved = AccountHint.observedAccount?.let(AccountHint::mask) ?: "none observed yet"
        return HookDiagnostics.formatReport(
            moduleVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.COMMIT_HASH})",
            hostVersion = hostVersion,
            maskedEffectiveAccount = maskedEffective,
            maskedObservedAccount = maskedObserved,
            observedSkuCount = SkuCatalog.observedCount(),
            catalogSkuCount = SkuCatalog.allSkus().size,
        )
    }

    private fun formatScanReport(activity: Activity, allOffers: List<OfferEntry>): String = buildString {
        val ultraFree = allOffers.filter { it.isUltra && it.isFreeIntro }
        val ultraPromos = allOffers.filter { it.isUltra && it.kind == OfferKind.INTRO_PROMO }
        val ultraAll = allOffers.filter { it.isUltra }
        val allTrials = allOffers.filter { it.isFreeIntro }
        val currencies = allOffers.mapNotNull { it.currencyCode.takeIf(String::isNotEmpty) }.distinct().joinToString(", ").ifEmpty { "Unknown" }
        val maskedAccount = AccountHint.effectiveAccount?.let(AccountHint::mask) ?: "Auto (Play default)"
        append("OnePeek Scan Report\n")
        append("Account: $maskedAccount\n")
        cachedCountryCode?.let { append("Play billing country: $it\n") }
        append("Billing currency: $currencies\n")
        lastScanStats?.let { append("Scan: ${it.formatSummary()}\n") }
        if (lastNoOfferSkus.isNotEmpty()) {
            append("Ineligible SKUs (${lastNoOfferSkus.size}): ${lastNoOfferSkus.take(12).joinToString(", ")}\n")
        }
        append("Catalog SKUs: ${SkuCatalog.allSkus().size} (Ultra: ${SkuCatalog.ultraSkus.size}, Live captured: ${SkuCatalog.observedCount()})\n")
        append("Returned offers: ${allOffers.size} | Ultra free trials: ${ultraFree.size} | Ultra intro promos: ${ultraPromos.size} | Total Ultra: ${ultraAll.size} | All free trials: ${allTrials.size}\n")
        if (ultraAll.isNotEmpty()) {
            append("\n--- Ultra Plans & Trials ---\n")
            for (offer in ultraAll) {
                append(offer.rowLabel(activity))
                append('\n')
            }
        }
        if (allTrials.isNotEmpty()) {
            append("\n--- All Free Trials ---\n")
            for (offer in allTrials) {
                append(offer.rowLabel(activity))
                append('\n')
            }
        }
    }

    private fun showCustomSkuDialog(activity: Activity) {
        val input = EditText(activity).apply {
            hint = text(activity, R.string.hint_custom_sku)
            setSingleLine(true)
        }
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.dialog_custom_sku_title))
            .setMessage(text(activity, R.string.dialog_custom_sku_message))
            .setView(input)
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .setPositiveButton(text(activity, R.string.action_query)) { _, _ ->
                val added = SkuCatalog.addCustom(input.text?.toString().orEmpty())
                if (added.isEmpty()) {
                    toastShort(R.string.status_invalid_sku)
                } else {
                    scanSkus(added, text(activity, R.string.scan_label_custom))
                }
            }
            .show()
    }

    private fun showDiscoveryScanPicker(activity: Activity) {
        val known = SkuCatalog.allSkus()
        val oemPools = SkuDiscovery.candidates(SkuDiscovery.Family.AI_PRO_OEM_POOLS, known)
        val addonTrials = SkuDiscovery.candidates(SkuDiscovery.Family.ADDON_TRIALS_HUNT, known)
        val free = SkuDiscovery.candidates(SkuDiscovery.Family.FREE_TRIAL, known)
        val sweep = SkuDiscovery.candidates(SkuDiscovery.Family.ARCHIVE_SWEEP, known)
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.discovery_title))
            .setItems(
                arrayOf(
                    text(activity, R.string.discovery_ai_pro_oem_pools, oemPools.size),
                    text(activity, R.string.discovery_addon_trials, addonTrials.size),
                    text(activity, R.string.discovery_free, free.size),
                    text(activity, R.string.discovery_archive_sweep, sweep.size),
                ),
            ) { _, index ->
                val skus = when (index) {
                    0 -> oemPools
                    1 -> addonTrials
                    2 -> free
                    else -> sweep
                }
                scanSkus(skus, text(activity, R.string.scan_label_discovery), FilterMode.FREE_TRIALS)
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun startProToUltraUpgrade() {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        toastShort(R.string.status_querying_subs)
        val ultraProducts = TrialStackPolicy.ultraBundleProducts.map { it.second }
        connectBilling(
            activity = activity,
            id = currentId,
            onReady = { billing ->
                queryGoogleOneRecords(billing, currentId) { ok, records ->
                    if (!isCurrent(currentId)) return@queryGoogleOneRecords
                    if (!ok) {
                        showErrorDialog(currentId, text(activity, R.string.error_subs_failed, -1, "queryPurchasesAsync"))
                        return@queryGoogleOneRecords
                    }
                    val sources = SubscriptionPolicy.findUpgradeSources(records, ultraProducts.toSet())
                    if (sources.isEmpty()) {
                        showErrorDialog(currentId, text(activity, R.string.upgrade_no_source))
                        return@queryGoogleOneRecords
                    }
                    querySingleBatchProducts(billing, currentId, ultraProducts, "pro_to_ultra") { outcome ->
                        val offers = ultraProducts.mapNotNull { sku ->
                            val product = outcome.products.firstOrNull { it.productId == sku } ?: return@mapNotNull null
                            product.subscriptionOfferDetails.orEmpty()
                                .map { buildOfferEntry(product, it) }
                                .firstOrNull { SubscriptionPolicy.isRegularMonthlyPaid(it.phases) }
                        }
                        onUi(currentId) { currentActivity ->
                            if (offers.isEmpty()) {
                                showErrorDialog(currentId, text(currentActivity, R.string.upgrade_no_offer))
                                return@onUi
                            }
                            if (sources.size == 1) {
                                showUpgradeTargets(currentActivity, currentId, sources.first(), offers)
                            } else {
                                AlertDialog.Builder(currentActivity)
                                    .setTitle(text(currentActivity, R.string.replace_choose_title))
                                    .setItems(sources.map(::formatRecordLabel).toTypedArray()) { _, index ->
                                        if (isCurrent(currentId)) showUpgradeTargets(currentActivity, currentId, sources[index], offers)
                                    }
                                    .setNegativeButton(text(currentActivity, R.string.action_cancel), null)
                                    .show()
                            }
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun showUpgradeTargets(
        activity: Activity,
        id: Int,
        source: SubscriptionRecord,
        offers: List<OfferEntry>,
    ) {
        val labels = offers.map { "${it.product.productId} | ${it.phases[0].formattedPrice} / P1M" }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.upgrade_title))
            .setItems(labels) { _, index ->
                if (!isCurrent(id)) return@setItems
                val offer = offers[index]
                AlertDialog.Builder(activity)
                    .setTitle(text(activity, R.string.upgrade_title))
                    .setMessage(
                        text(
                            activity,
                            R.string.upgrade_confirm,
                            accountSummary(activity),
                            formatRecordLabel(source),
                            offer.product.productId,
                            offer.phases[0].formattedPrice,
                        ),
                    )
                    .setNegativeButton(text(activity, R.string.action_cancel), null)
                    .setPositiveButton(text(activity, R.string.action_checkout)) { _, _ ->
                        if (!isCurrent(id)) return@setPositiveButton
                        refreshAndLaunchCheckout(
                            activity,
                            id,
                            offer,
                            ReplacementRequest(source, BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE),
                            verifyUnchangedPrice = true,
                        )
                    }
                    .show()
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun showOfferDetail(
        activity: Activity,
        id: Int,
        offer: OfferEntry,
        allOffers: List<OfferEntry>,
        mode: FilterMode,
    ) {
        val summary = formatOfferSummary(activity, offer)
        val message = summary + text(activity, R.string.detail_disclaimer)

        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.dialog_details_title))
            .setMessage(message)
            .setNegativeButton(text(activity, R.string.action_back)) { _, _ ->
                if (isCurrent(id)) showOfferList(activity, id, allOffers, mode)
            }
            .setNeutralButton(text(activity, R.string.action_copy)) { _, _ ->
                copyToClipboard(activity, summary)
            }
            .setPositiveButton(text(activity, R.string.action_checkout)) { _, _ ->
                beginCheckoutFlow(activity, id, offer)
            }
            .show()
    }

    private fun beginCheckoutFlow(activity: Activity, id: Int, offer: OfferEntry) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        withReadyBilling(activity, id) { billing ->
            queryGoogleOneRecords(billing, id) { ok, records ->
                onUi(id) { currentActivity ->
                    if (ok && SubscriptionPolicy.hasConflictForNewPurchase(records, offer.product.productId)) {
                        showConflictDialog(currentActivity, id, offer, records)
                    } else {
                        showNewPurchaseConfirmation(currentActivity, id, offer)
                    }
                }
            }
        }
    }

    private fun showNewPurchaseConfirmation(activity: Activity, id: Int, offer: OfferEntry) {
        val message = buildString {
            append(
                text(
                    activity,
                    R.string.confirm_message,
                    accountSummary(activity),
                    offer.product.productId,
                    formatPhases(activity, offer.phases),
                ),
            )
            if (offer.gate != OfferGate.STANDARD) {
                append(text(activity, R.string.confirm_gate_warning, gateLabel(activity, offer.gate)))
            }
            if (offer.phases.firstOrNull()?.billingPeriod?.trim() == "P15M") {
                append(text(activity, R.string.confirm_p15m_note))
            }
        }
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.confirm_title))
            .setMessage(message)
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .setPositiveButton(text(activity, R.string.action_continue)) { _, _ ->
                refreshAndLaunchCheckout(activity, id, offer, replacement = null)
            }
            .show()
    }

    private fun showConflictDialog(
        activity: Activity,
        id: Int,
        offer: OfferEntry,
        records: List<SubscriptionRecord>,
    ) {
        val summary = records.joinToString("\n") { "- ${formatRecordLabel(it)}" }
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.conflict_title))
            .setMessage(text(activity, R.string.conflict_message, summary))
            .setPositiveButton(text(activity, R.string.action_replace_plan)) { _, _ ->
                if (!isCurrent(id)) return@setPositiveButton
                val replaceable = SubscriptionPolicy.findReplaceable(records)
                when {
                    replaceable.isEmpty() -> {
                        AlertDialog.Builder(activity)
                            .setTitle(text(activity, R.string.dialog_subs_title))
                            .setMessage(text(activity, R.string.replace_none))
                            .setNeutralButton(text(activity, R.string.action_manage_play)) { _, _ ->
                                openPlaySubscriptions(activity)
                            }
                            .setNegativeButton(text(activity, R.string.action_ok), null)
                            .show()
                    }

                    replaceable.size == 1 -> showReplacementModes(activity, id, offer, replaceable.first())

                    else -> showReplacementCandidates(activity, id, offer, replaceable)
                }
            }
            .setNeutralButton(text(activity, R.string.action_manage_play)) { _, _ ->
                openPlaySubscriptions(activity)
            }
            .setNegativeButton(text(activity, R.string.action_new_anyway)) { _, _ ->
                if (isCurrent(id)) showNewPurchaseConfirmation(activity, id, offer)
            }
            .show()
    }

    private fun showReplacementCandidates(
        activity: Activity,
        id: Int,
        offer: OfferEntry,
        candidates: List<SubscriptionRecord>,
    ) {
        val labels = candidates.map(::formatRecordLabel).toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.replace_choose_title))
            .setItems(labels) { _, index ->
                if (isCurrent(id)) showReplacementModes(activity, id, offer, candidates[index])
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun showReplacementModes(
        activity: Activity,
        id: Int,
        offer: OfferEntry,
        oldSub: SubscriptionRecord,
    ) {
        val modes = listOf(
            BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE to text(activity, R.string.mode_charge_full),
            BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITH_TIME_PRORATION to text(activity, R.string.mode_time_proration),
            BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_PRORATED_PRICE to text(activity, R.string.mode_charge_prorated),
            BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITHOUT_PRORATION to text(activity, R.string.mode_without_proration),
            BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.DEFERRED to text(activity, R.string.mode_deferred),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.replace_mode_title))
            .setItems(modes.map { it.second }.toTypedArray()) { _, index ->
                if (isCurrent(id)) {
                    val (modeCode, modeLabel) = modes[index]
                    showReplacementConfirmation(activity, id, offer, oldSub, modeCode, modeLabel)
                }
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun showReplacementConfirmation(
        activity: Activity,
        id: Int,
        offer: OfferEntry,
        oldSub: SubscriptionRecord,
        prorationMode: Int,
        modeLabel: String,
    ) {
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.replace_confirm_title))
            .setMessage(
                text(
                    activity,
                    R.string.replace_confirm_message,
                    accountSummary(activity),
                    formatRecordLabel(oldSub),
                    offer.product.productId,
                    modeLabel,
                    formatPhases(activity, offer.phases),
                ),
            )
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .setPositiveButton(text(activity, R.string.action_continue)) { _, _ ->
                refreshAndLaunchCheckout(activity, id, offer, ReplacementRequest(oldSub, prorationMode))
            }
            .show()
    }

    private fun withReadyBilling(
        activity: Activity,
        id: Int,
        onReady: (BillingClient) -> Unit,
    ) {
        val existing = client
        if (existing != null && existing.isReady) {
            onReady(existing)
            return
        }
        toastShort(R.string.status_reconnecting)
        connectBilling(
            activity = activity,
            id = id,
            onReady = onReady,
            onConnectFailed = { code, message ->
                showErrorDialog(id, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun queryGoogleOneRecords(
        billing: BillingClient,
        id: Int,
        onResult: (Boolean, List<SubscriptionRecord>) -> Unit,
    ) {
        val done = AtomicBoolean(false)
        val watchdog = Runnable {
            if (!done.compareAndSet(false, true)) return@Runnable
            if (isCurrent(id)) onResult(false, emptyList())
        }
        uiHandler.postDelayed(watchdog, BatchPolicy.BATCH_TIMEOUT_MS)
        try {
            val params = QueryPurchasesParams.newBuilder()
                .setProductType(BillingClient.ProductType.SUBS)
                .includeSuspendedSubscriptions(true)
                .build()
            billing.queryPurchasesAsync(params) { result, purchases ->
                uiHandler.post {
                    if (!done.compareAndSet(false, true)) return@post
                    uiHandler.removeCallbacks(watchdog)
                    if (!isCurrent(id)) return@post
                    if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                        onResult(false, emptyList())
                        return@post
                    }
                    val list = purchases.orEmpty()
                    suspendedTokens = list.filter { it.isSuspended }.map { it.purchaseToken }.toSet()
                    val records = list
                        .map(::toRecord)
                        .filter { it.packageName == SubscriptionPolicy.GOOGLE_ONE_PACKAGE }
                    onResult(true, SubscriptionPolicy.mergeWithHarvested(records))
                }
            }
        } catch (t: Throwable) {
            if (done.compareAndSet(false, true)) {
                uiHandler.removeCallbacks(watchdog)
                Log.w(TAG, "Active subscription check threw", t)
                val fallback = SubscriptionPolicy.harvestedRecords()
                if (isCurrent(id)) onResult(fallback.isNotEmpty(), fallback)
            }
        }
    }

    private fun refreshAndLaunchCheckout(
        activity: Activity,
        id: Int,
        offer: OfferEntry,
        replacement: ReplacementRequest?,
        verifyUnchangedPrice: Boolean = false,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        withReadyBilling(activity, id) { billing ->
            if (replacement == null) {
                refreshOfferAndLaunch(activity, billing, id, offer, replacement = null, verifyUnchangedPrice = verifyUnchangedPrice)
                return@withReadyBilling
            }
            queryGoogleOneRecords(billing, id) { ok, records ->
                if (!isCurrent(id)) return@queryGoogleOneRecords
                val stillValid = ok && records.any { SubscriptionPolicy.isSameSubscription(replacement.oldSubscription, it) }
                if (!stillValid) {
                    showErrorDialog(id, text(activity, R.string.replace_changed))
                    return@queryGoogleOneRecords
                }
                refreshOfferAndLaunch(activity, billing, id, offer, replacement, verifyUnchangedPrice = verifyUnchangedPrice)
            }
        }
    }

    private fun refreshOfferAndLaunch(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        offer: OfferEntry,
        replacement: ReplacementRequest?,
        verifyUnchangedPrice: Boolean = false,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        toastShort(R.string.status_refreshing_offer)
        val done = AtomicBoolean(false)
        val watchdog = Runnable {
            if (!done.compareAndSet(false, true)) return@Runnable
            if (verifyUnchangedPrice) {
                showErrorDialog(id, text(activity, R.string.error_query_timeout))
            } else {
                launchBillingFlowDirect(activity, billing, id, offer, replacement)
            }
        }
        uiHandler.postDelayed(watchdog, BatchPolicy.BATCH_TIMEOUT_MS)

        try {
            val product = QueryProductDetailsParams.Product.newBuilder()
                .setProductId(offer.product.productId)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(listOf(product))
                .build()
            billing.queryProductDetailsAsync(
                params,
                ProductDetailsResponseListener { result, queryResult ->
                    uiHandler.post {
                        if (!done.compareAndSet(false, true)) return@post
                        uiHandler.removeCallbacks(watchdog)
                        if (!isCurrent(id)) return@post
                        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                            if (verifyUnchangedPrice) {
                                showErrorDialog(id, text(activity, R.string.error_query_failed, result.responseCode, result.debugMessage))
                            } else {
                                launchBillingFlowDirect(activity, billing, id, offer, replacement)
                            }
                            return@post
                        }
                        val freshProduct = queryResult.productDetailsList.firstOrNull { it.productId == offer.product.productId }
                        val freshOffer = freshProduct?.subscriptionOfferDetails.orEmpty().firstOrNull {
                            it.basePlanId == offer.details.basePlanId && it.offerId == offer.details.offerId
                        }
                        if (freshProduct == null || freshOffer == null) {
                            pendingSequentialStack = null
                            val unfetchedCode = queryResult.unfetchedProductList
                                .firstOrNull { it.productId == offer.product.productId }
                                ?.statusCode
                            val reason = unfetchedCode?.let(::unfetchedStatusLabel) ?: "OFFER_GONE"
                            showErrorDialog(id, text(activity, R.string.error_offer_unavailable_detail, reason))
                            return@post
                        }
                        val freshEntry = buildOfferEntry(freshProduct, freshOffer)
                        if (verifyUnchangedPrice) {
                            val oldFirst = offer.phases.firstOrNull()
                            val newFirst = freshEntry.phases.firstOrNull()
                            val unchanged = oldFirst != null &&
                                newFirst != null &&
                                freshEntry.phases.size == offer.phases.size &&
                                newFirst.amountMicros == oldFirst.amountMicros &&
                                newFirst.currencyCode.equals(oldFirst.currencyCode, ignoreCase = true) &&
                                newFirst.billingPeriod.equals(oldFirst.billingPeriod, ignoreCase = true)
                            if (!unchanged) {
                                pendingSequentialStack = null
                                showErrorDialog(id, text(activity, R.string.upgrade_price_changed))
                                return@post
                            }
                        }
                        launchBillingFlowDirect(activity, billing, id, freshEntry, replacement)
                    }
                },
            )
        } catch (t: Throwable) {
            if (done.compareAndSet(false, true)) {
                uiHandler.removeCallbacks(watchdog)
                launchBillingFlowDirect(activity, billing, id, offer, replacement)
            }
        }
    }

    private fun launchBillingFlowDirect(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        offer: OfferEntry,
        replacement: ReplacementRequest?,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        if (!billing.isReady) {
            showErrorDialog(id, text(activity, R.string.error_disconnected))
            return
        }
        try {
            val item = BillingFlowParams.ProductDetailsParams.newBuilder()
                .setProductDetails(offer.product)
                .setOfferToken(offer.details.offerToken)
                .build()
            val paramsBuilder = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(listOf(item))
            if (replacement != null) {
                val updateParams = BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                    .setOldPurchaseToken(replacement.oldSubscription.purchaseToken)
                    .setSubscriptionReplacementMode(replacement.prorationMode)
                    .build()
                paramsBuilder.setSubscriptionUpdateParams(updateParams)
            }
            val offerTag = offer.details.offerId ?: offer.details.basePlanId
            val modeTag = replacement?.let { "upgrade(mode=${it.prorationMode}, oldTokenLen=${it.oldSubscription.purchaseToken.length})" } ?: "new"
            recordLaunchTrace(
                flow = "single",
                itemsSummary = "${offer.product.productId}[$offerTag]",
                mode = modeTag,
                currencies = listOf(offer.currencyCode),
            )
            executeBillingFlow(
                activity = activity,
                billing = billing,
                id = id,
                skuLabel = offer.product.productId,
                params = paramsBuilder.build(),
                expectedProducts = setOf(offer.product.productId),
                baselineTokens = replacement?.oldSubscription?.purchaseToken?.let(::setOf).orEmpty(),
            )
        } catch (t: Throwable) {
            awaitingCheckoutCallback = false
            Log.e(TAG, "launchBillingFlow threw", t)
            showErrorDialog(id, text(activity, R.string.error_checkout_exception, t.javaClass.simpleName))
        }
    }

    private fun executeBillingFlow(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        skuLabel: String,
        params: BillingFlowParams,
        expectedProducts: Set<String> = emptySet(),
        baselineTokens: Set<String> = emptySet(),
    ) {
        ensureLocalBillingReceiver(activity)
        lastLaunchedSku = skuLabel
        lastLaunchedProducts = expectedProducts
        lastBaselineTokens = baselineTokens
        awaitingCheckoutCallback = true
        val result = billing.launchBillingFlow(activity, params)
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            awaitingCheckoutCallback = false
            pendingPlanASpec = null
            val failedStack = pendingTrialStack
            pendingTrialStack = null
            val failedCart = pendingMultiCart
            pendingMultiCart = null
            val failedSeq = pendingSequentialStack
            pendingSequentialStack = null
            val failedProbe = pendingEligibilityProbe
            pendingEligibilityProbe = null
            val msgSuffix = result.debugMessage.trim().take(120).takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
            HookDiagnostics.recordLastCheckout("$skuLabel: launch_code=${result.responseCode}$msgSuffix")
            when {
                failedProbe != null -> handleEligibilityProbeResult(id, result.responseCode, result.debugMessage, failedProbe)

                failedStack != null -> showTrialStackFailureDialog(id, result.responseCode, result.debugMessage, failedStack)

                failedCart != null -> showMultiCartFailureDialog(id, result.responseCode, result.debugMessage, failedCart)

                failedSeq != null -> showSequentialStepFailureDialog(id, result.responseCode, result.debugMessage, failedSeq)

                else -> showErrorDialog(
                    id,
                    text(activity, R.string.error_checkout_failed, result.responseCode, result.debugMessage),
                )
            }
        }
    }

    private fun unfetchedStatusLabel(statusCode: Int): String = when (statusCode) {
        UnfetchedProduct.StatusCode.NO_ELIGIBLE_OFFER -> "NO_ELIGIBLE_OFFER"
        UnfetchedProduct.StatusCode.PRODUCT_NOT_FOUND -> "PRODUCT_NOT_FOUND"
        UnfetchedProduct.StatusCode.INVALID_PRODUCT_ID_FORMAT -> "INVALID_ID"
        else -> "STATUS_$statusCode"
    }

    private fun querySingleBatchProducts(
        billing: BillingClient,
        id: Int,
        skus: List<String>,
        flowLabel: String = "single_batch",
        onSuccess: (BatchQueryOutcome) -> Unit,
    ) {
        val activity = activityRef.get() ?: return
        val batches = SkuCatalog.chunkSkus(skus)
        if (batches.isEmpty()) {
            onSuccess(BatchQueryOutcome(emptyList()))
            return
        }
        val collected = LinkedHashMap<String, ProductDetails>()
        val unfetched = LinkedHashMap<String, UnfetchedProduct>()
        var failedBatches = 0
        var lastErrorCode: Int? = null
        var lastErrorMessage = ""

        fun queryNext(index: Int) {
            if (!isCurrent(id)) return
            if (index >= batches.size) {
                val errorCode = lastErrorCode
                if (collected.isEmpty() && unfetched.isEmpty() && failedBatches > 0 && errorCode != null) {
                    showErrorDialog(
                        id,
                        text(activity, R.string.error_query_failed, errorCode, lastErrorMessage),
                    )
                    return
                }
                val outcome = BatchQueryOutcome(
                    products = collected.values.toList(),
                    unfetchedProducts = unfetched.values.toList(),
                    failedBatchCount = failedBatches,
                    lastErrorCode = lastErrorCode,
                    lastErrorMessage = lastErrorMessage,
                )
                val breakdown = outcome.formatIncompleteBreakdown()
                val detail = if (breakdown.isNotEmpty()) " ($breakdown)" else ""
                HookDiagnostics.recordScanSummary(
                    "$flowLabel: state=${outcome.scanState.name.lowercase()} | fetched=${outcome.products.size}/${skus.size} | unfetched=${outcome.unfetchedProducts.size}$detail",
                )
                onSuccess(outcome)
                return
            }
            val done = AtomicBoolean(false)
            val watchdog = Runnable {
                if (!done.compareAndSet(false, true)) return@Runnable
                showErrorDialog(id, text(activity, R.string.error_query_timeout))
            }
            uiHandler.postDelayed(watchdog, BatchPolicy.BATCH_TIMEOUT_MS)
            try {
                val productList = batches[index].map { sku ->
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(sku)
                        .setProductType(BillingClient.ProductType.SUBS)
                        .build()
                }
                val params = QueryProductDetailsParams.newBuilder()
                    .setProductList(productList)
                    .build()
                billing.queryProductDetailsAsync(
                    params,
                    ProductDetailsResponseListener { result, queryResult ->
                        uiHandler.post {
                            if (!done.compareAndSet(false, true)) return@post
                            uiHandler.removeCallbacks(watchdog)
                            if (!isCurrent(id)) return@post
                            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                                failedBatches += 1
                                lastErrorCode = result.responseCode
                                lastErrorMessage = result.debugMessage
                                Log.w(TAG, "$flowLabel batch ${index + 1}/${batches.size} failed: code=${result.responseCode} (${result.debugMessage})")
                                queryNext(index + 1)
                                return@post
                            }
                            for (product in queryResult.productDetailsList) {
                                collected[product.productId] = product
                            }
                            for (item in queryResult.unfetchedProductList) {
                                if (item.productId !in collected) {
                                    unfetched[item.productId] = item
                                }
                            }
                            queryNext(index + 1)
                        }
                    },
                )
            } catch (t: Throwable) {
                if (done.compareAndSet(false, true)) {
                    uiHandler.removeCallbacks(watchdog)
                    showErrorDialog(id, text(activity, R.string.error_query_exception, t.javaClass.simpleName))
                }
            }
        }

        queryNext(0)
    }

    private fun toTrialStackCandidates(entries: List<OfferEntry>): List<TrialStackCandidate> = entries.mapNotNull { entry ->
        val firstPhase = entry.phases.firstOrNull() ?: return@mapNotNull null
        val recurringPhase = entry.phases.lastOrNull() ?: firstPhase
        TrialStackCandidate(
            productId = entry.product.productId,
            offerId = entry.details.offerId,
            basePlanId = entry.details.basePlanId,
            offerToken = entry.details.offerToken,
            period = firstPhase.billingPeriod,
            firstPhaseAmountMicros = firstPhase.amountMicros,
            months = TrialStackPolicy.periodToMonths(firstPhase.billingPeriod),
            recurringPeriod = recurringPhase.billingPeriod,
            isAutoRenewing = recurringPhase.recurrenceMode == OfferPhase.RECURRENCE_INFINITE,
            hasInstallmentPlan = entry.rawMeta.hasInstallmentPlan,
            offerTags = entry.details.offerTags,
            phaseCount = entry.phases.size,
            firstPhaseFormattedPrice = firstPhase.formattedPrice,
            currencyCode = firstPhase.currencyCode,
        )
    }

    private fun tierFamilyLabel(activity: Activity, family: TrialTierFamily): String = when (family) {
        TrialTierFamily.AI_PRO -> text(activity, R.string.tier_ai_pro)
        TrialTierFamily.AI_PLUS_HELIUM -> text(activity, R.string.tier_ai_plus)
        TrialTierFamily.ADDON -> text(activity, R.string.tier_addon)
        TrialTierFamily.STORAGE_2TB -> text(activity, R.string.tier_2tb)
        TrialTierFamily.STORAGE_200GB -> text(activity, R.string.tier_200gb)
        TrialTierFamily.STORAGE_100GB -> text(activity, R.string.tier_100gb)
        TrialTierFamily.STORAGE_30GB -> text(activity, R.string.tier_30gb)
        TrialTierFamily.ULTRA -> text(activity, R.string.tier_ultra)
        TrialTierFamily.OTHER -> text(activity, R.string.tier_other)
    }

    private fun startTrialStackFlow(includeRiskyLong: Boolean = false, allTiers: Boolean = false) {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        // Phonesky Lskr.f (FirstPartyOnPbl): Google One passes accountName so multi-account
        // devices bill the active Google One account instead of falling back to the installer
        // or first device account. Users can still opt out via Play Default mode.
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        toastShort(R.string.status_querying_trial_stack)
        val querySkus = when {
            allTiers && includeRiskyLong -> (TrialStackPolicy.allTierCandidateSkus + TrialStackPolicy.extendedAllTierCandidateSkus).distinct()
            allTiers -> MultiCartPolicy.liveAllP1mTrialSkus
            includeRiskyLong -> (TrialStackPolicy.liveAiPro18Skus + TrialStackPolicy.candidateSkus).distinct()
            else -> TrialStackPolicy.liveAiPro18Skus
        }

        connectBilling(
            activity = activity,
            id = currentId,
            autoReconnect = false,
            fetchCountry = true,
            onReady = { billing ->
                val flowLabel = if (allTiers) "trial_stack_all" else "trial_stack"
                querySingleBatchProducts(billing, currentId, querySkus, flowLabel) { outcome ->
                    val products = outcome.products
                    val productMap = products.associateBy { it.productId }
                    val entries = products.flatMap { product ->
                        product.subscriptionOfferDetails.orEmpty().map { offer ->
                            buildOfferEntry(product, offer)
                        }
                    }
                    val baseOnlySkus = products.mapNotNull { product ->
                        val prodEntries = product.subscriptionOfferDetails.orEmpty().map { buildOfferEntry(product, it) }
                        if (prodEntries.isNotEmpty() && prodEntries.none { it.isFreeIntro }) product.productId else null
                    }
                    val rawCandidates = toTrialStackCandidates(entries)
                    onUi(currentId) { currentActivity ->
                        val noteParts = buildList {
                            if (outcome.scanState == OfferScanState.PARTIAL) {
                                add(
                                    text(
                                        currentActivity,
                                        R.string.scan_partial_warning,
                                        outcome.unfetchedProducts.size + outcome.failedBatchCount,
                                        outcome.formatIncompleteBreakdown(),
                                    ),
                                )
                            }
                            if (baseOnlySkus.isNotEmpty()) {
                                add(
                                    text(
                                        currentActivity,
                                        R.string.stack_base_only_note,
                                        baseOnlySkus.take(10).joinToString(", "),
                                    ),
                                )
                            }
                        }
                        lastTrialStackPartialNote = noteParts.joinToString("").ifEmpty { null }
                        showTrialStackGroups(
                            activity = currentActivity,
                            id = currentId,
                            productMap = productMap,
                            rawCandidates = rawCandidates,
                            includeRiskyLong = includeRiskyLong,
                            incompleteDetail = if (outcome.isIncomplete) outcome.formatIncompleteBreakdown() else null,
                        ) {
                            startTrialStackFlow(includeRiskyLong = includeRiskyLong, allTiers = allTiers)
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun showTrialStackGroups(
        activity: Activity,
        id: Int,
        productMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        incompleteDetail: String? = null,
        onRescanAccount: () -> Unit,
    ) {
        AccountHint.setAutoInjectionSuppressed(false)
        val groups = TrialStackPolicy.partitionByFamily(rawCandidates, includeRiskyLong = includeRiskyLong)
        if (groups.isEmpty()) {
            val hasRiskyOnly = !includeRiskyLong && TrialStackPolicy.hasExcludedRiskyLong(rawCandidates)
            val emptyMessage = buildString {
                append(text(activity, R.string.stack_dialog_empty, trialStackAccountSummary(activity), billingCountryLabel()))
                if (!incompleteDetail.isNullOrBlank()) {
                    append("\n\n")
                    append(text(activity, R.string.error_scan_incomplete, incompleteDetail))
                }
            }
            val emptyDialog = AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.menu_stack_trials))
                .setMessage(emptyMessage)
                .setPositiveButton(text(activity, R.string.action_account)) { _, _ ->
                    if (isCurrent(id)) {
                        showAccountPicker(activity, id, emptyList(), FilterMode.ALL, rescanOnSelect = false, onAccountSelected = onRescanAccount)
                    }
                }
                .setNegativeButton(text(activity, R.string.action_ok), null)
            if (hasRiskyOnly) {
                emptyDialog.setNeutralButton(text(activity, R.string.action_include_p15m)) { _, _ ->
                    if (isCurrent(id)) {
                        showTrialStackGroups(activity, id, productMap, rawCandidates, includeRiskyLong = true, onRescanAccount = onRescanAccount)
                    }
                }
            } else {
                emptyDialog.setNeutralButton(text(activity, R.string.preset_scan_all_tiers)) { _, _ ->
                    if (isCurrent(id)) startTrialStackFlow(includeRiskyLong = includeRiskyLong, allTiers = true)
                }
            }
            emptyDialog.show()
            return
        }
        if (groups.size == 1) {
            showTrialStackPicker(
                activity = activity,
                id = id,
                productMap = productMap,
                rawCandidates = rawCandidates,
                includeRiskyLong = includeRiskyLong,
                group = groups.first(),
                selectedIds = groups.first().selection.defaultSelectedProductIds,
                onRescanAccount = onRescanAccount,
            )
            return
        }
        val labels = groups.map { group ->
            text(
                activity,
                R.string.stack_tier_row,
                tierFamilyLabel(activity, group.family),
                group.selection.included.size,
                group.selection.targetRecurringPeriod,
            )
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.stack_tier_title))
            .setItems(labels) { _, index ->
                if (isCurrent(id)) {
                    val chosen = groups[index]
                    showTrialStackPicker(
                        activity = activity,
                        id = id,
                        productMap = productMap,
                        rawCandidates = rawCandidates,
                        includeRiskyLong = includeRiskyLong,
                        group = chosen,
                        selectedIds = chosen.selection.defaultSelectedProductIds,
                        onRescanAccount = onRescanAccount,
                    )
                }
            }
            .setNeutralButton(text(activity, R.string.action_account)) { _, _ ->
                if (isCurrent(id)) {
                    showAccountPicker(activity, id, emptyList(), FilterMode.ALL, rescanOnSelect = false, onAccountSelected = onRescanAccount)
                }
            }
            .setNegativeButton(text(activity, R.string.action_close), null)
            .show()
    }

    private fun showTrialStackPicker(
        activity: Activity,
        id: Int,
        productMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        group: TrialStackGroup,
        selectedIds: Set<String>,
        onRescanAccount: () -> Unit,
    ) {
        val selection = group.selection
        val items = selection.included
        val checked = BooleanArray(items.size) { index ->
            items[index].productId in selectedIds
        }
        val labels = items.map { item ->
            val tag = when {
                TrialStackPolicy.isP15m(item) -> " [P15M risk]"
                TrialStackPolicy.isP18m(item) -> " [P18M risk]"
                "student" in item.productId.lowercase() -> " [student]"
                "subs_variant" in item.productId.lowercase() -> " [subs_variant]"
                item.productId !in selection.defaultSelectedProductIds -> " [extra]"
                else -> ""
            }
            val offerHint = item.offerId?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            "${item.productId}$offerHint | ${item.period} -> ${item.recurringPeriod}$tag"
        }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle(
                text(
                    activity,
                    R.string.stack_picker_title,
                    tierFamilyLabel(activity, group.family),
                    items.size,
                    selection.targetRecurringPeriod,
                ),
            )
            .setMultiChoiceItems(labels, checked) { _, index, isChecked ->
                checked[index] = isChecked
            }
            .setPositiveButton(text(activity, R.string.action_continue)) { _, _ ->
                if (!isCurrent(id)) return@setPositiveButton
                val picked = items.filterIndexed { index, _ -> checked[index] }
                if (picked.isEmpty()) {
                    toastShort(R.string.stack_none_selected)
                    showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, emptySet(), onRescanAccount)
                } else {
                    checkActiveAndConfirmTrialStack(activity, id, productMap, rawCandidates, includeRiskyLong, group, picked, onRescanAccount)
                }
            }
            .setNeutralButton(text(activity, R.string.action_presets)) { _, _ ->
                if (isCurrent(id)) {
                    val currentPicked = items.filterIndexed { index, _ -> checked[index] }.ifEmpty { items }
                    showTrialStackPresets(activity, id, productMap, rawCandidates, includeRiskyLong, group, currentPicked, onRescanAccount)
                }
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun showTrialStackPresets(
        activity: Activity,
        id: Int,
        productMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        group: TrialStackGroup,
        currentPicked: List<TrialStackCandidate>,
        onRescanAccount: () -> Unit,
    ) {
        val allItems = group.selection.included
        val riskyToggleLabel = text(
            activity,
            if (includeRiskyLong) R.string.preset_exclude_p15m else R.string.preset_include_p15m,
        )
        val entries = arrayOf(
            text(activity, R.string.preset_recommended),
            text(activity, R.string.preset_shortest_only),
            text(activity, R.string.preset_longest_only),
            text(activity, R.string.preset_minimal_pair),
            text(activity, R.string.preset_drop_longest),
            text(activity, R.string.preset_first_half),
            text(activity, R.string.preset_second_half),
            text(activity, R.string.preset_select_all),
            riskyToggleLabel,
            text(activity, R.string.preset_scan_all_tiers),
            text(activity, R.string.preset_mega_cart_safe),
            text(activity, R.string.preset_mega_cart_all),
            text(activity, R.string.preset_sequential_stack),
            text(activity, R.string.preset_play_default_account),
            text(activity, R.string.preset_switch_account),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.stack_presets_title))
            .setItems(entries) { _, index ->
                if (!isCurrent(id)) return@setItems
                when (index) {
                    0 -> showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, group.selection.defaultSelectedProductIds, onRescanAccount)
                    1 -> showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, TrialStackPolicy.shortestOnly(allItems), onRescanAccount)
                    2 -> showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, TrialStackPolicy.longestOnly(allItems), onRescanAccount)
                    3 -> showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, TrialStackPolicy.minimalPair(currentPicked), onRescanAccount)
                    4 -> showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, TrialStackPolicy.withoutLongest(currentPicked), onRescanAccount)
                    5 -> showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, TrialStackPolicy.firstHalf(currentPicked), onRescanAccount)
                    6 -> showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, TrialStackPolicy.secondHalf(currentPicked), onRescanAccount)
                    7 -> showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, allItems.map { it.productId }.toSet(), onRescanAccount)
                    8 -> toggleTrialStackRiskyLong(activity, id, productMap, rawCandidates, includeRiskyLong, group, currentPicked, onRescanAccount)
                    9 -> startTrialStackFlow(includeRiskyLong = includeRiskyLong, allTiers = true)
                    10 -> startMegaCartFlow(safe = true)
                    11 -> startMegaCartFlow(safe = false)
                    12 -> showSequentialStackPicker(activity)
                    13 -> switchToPlayDefaultAndRescan(activity, onRescanAccount)
                    14 -> showAccountPicker(activity, id, emptyList(), FilterMode.ALL, rescanOnSelect = false, onAccountSelected = onRescanAccount)
                }
            }
            .setNegativeButton(text(activity, R.string.action_back)) { _, _ ->
                if (isCurrent(id)) {
                    showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, currentPicked.map { it.productId }.toSet(), onRescanAccount)
                }
            }
            .show()
    }

    private fun switchToPlayDefaultAndRescan(activity: Activity, onRescanAccount: () -> Unit) {
        AccountHint.select(activity, AccountHint.MODE_PLAY_DEFAULT)
        client?.endConnection()
        client = null
        suspendedTokens = emptySet()
        cachedCountryCode = null
        HookDiagnostics.clearBillingCountry()
        lastNoOfferSkus = emptyList()
        toastShort(R.string.status_account_saved, accountSummary(activity))
        onRescanAccount()
    }

    private fun toggleTrialStackRiskyLong(
        activity: Activity,
        id: Int,
        productMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        group: TrialStackGroup,
        currentPicked: List<TrialStackCandidate>,
        onRescanAccount: () -> Unit,
    ) {
        val nextInclude = !includeRiskyLong
        if (nextInclude && !TrialStackPolicy.hasExcludedRiskyLong(rawCandidates)) {
            startTrialStackFlow(includeRiskyLong = true, allTiers = false)
            return
        }
        val updatedGroups = TrialStackPolicy.partitionByFamily(rawCandidates, includeRiskyLong = nextInclude)
        val updatedGroup = updatedGroups.firstOrNull { it.family == group.family }
        if (updatedGroup == null) {
            showTrialStackGroups(activity, id, productMap, rawCandidates, nextInclude, onRescanAccount = onRescanAccount)
            return
        }
        val validIds = updatedGroup.selection.included.map { it.productId }.toSet()
        val updatedIds = currentPicked.map { it.productId }.filter { it in validIds }.toMutableSet()
        if (nextInclude) {
            updatedGroup.selection.included
                .filter(TrialStackPolicy::isRiskyLongOffer)
                .forEach { updatedIds.add(it.productId) }
        }
        if (updatedIds.isEmpty()) {
            updatedIds.addAll(updatedGroup.selection.defaultSelectedProductIds)
        }
        showTrialStackPicker(activity, id, productMap, rawCandidates, nextInclude, updatedGroup, updatedIds, onRescanAccount)
    }

    private fun checkActiveAndConfirmTrialStack(
        activity: Activity,
        id: Int,
        productMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        group: TrialStackGroup,
        picked: List<TrialStackCandidate>,
        onRescanAccount: () -> Unit,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        withReadyBilling(activity, id) { billing ->
            queryGoogleOneRecords(billing, id) { ok, records ->
                onUi(id) { currentActivity ->
                    if (ok && records.isNotEmpty()) {
                        val existingSummary = records.joinToString("\n") { "- ${formatRecordLabel(it)}" }
                        AlertDialog.Builder(currentActivity)
                            .setTitle(text(currentActivity, R.string.stack_conflict_title))
                            .setMessage(text(currentActivity, R.string.stack_conflict_message, accountSummary(currentActivity), existingSummary))
                            .setPositiveButton(text(currentActivity, R.string.action_account)) { _, _ ->
                                if (isCurrent(id)) {
                                    showAccountPicker(currentActivity, id, emptyList(), FilterMode.ALL, rescanOnSelect = false, onAccountSelected = onRescanAccount)
                                }
                            }
                            .setNeutralButton(text(currentActivity, R.string.action_manage_play)) { _, _ ->
                                openPlaySubscriptions(currentActivity)
                            }
                            .setNegativeButton(text(currentActivity, R.string.action_new_anyway)) { _, _ ->
                                if (isCurrent(id)) {
                                    showTrialStackConfirmDialog(currentActivity, id, productMap, rawCandidates, includeRiskyLong, group, picked, onRescanAccount)
                                }
                            }
                            .show()
                    } else {
                        showTrialStackConfirmDialog(currentActivity, id, productMap, rawCandidates, includeRiskyLong, group, picked, onRescanAccount)
                    }
                }
            }
        }
    }

    private fun showTrialStackConfirmDialog(
        activity: Activity,
        id: Int,
        productMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        group: TrialStackGroup,
        picked: List<TrialStackCandidate>,
        onRescanAccount: () -> Unit,
    ) {
        val selection = group.selection
        val lines = picked.mapIndexed { index, item ->
            val offerLabel = item.offerId ?: item.basePlanId
            "${index + 1}. ${item.productId} ($offerLabel, ${item.period} -> ${item.recurringPeriod})"
        }.joinToString("\n")
        val notes = buildString {
            lastTrialStackPartialNote?.let { append(it) }
            if (picked.any(TrialStackPolicy::isRiskyLongOffer)) {
                append(text(activity, R.string.stack_p15m_included_warning))
            }
            if (selection.excludedRiskyLong.isNotEmpty()) {
                append(text(activity, R.string.stack_p15m_excluded, selection.excludedRiskyLong.joinToString(", ") { it.productId }))
            }
            if (selection.excludedIncompatible.isNotEmpty()) {
                append(text(activity, R.string.stack_incompatible_excluded, selection.excludedIncompatible.joinToString(", ")))
            }
            val selected = AccountHint.selectedAccount
            val observed = AccountHint.observedAccount
            if (selected != null && observed != null && selected != observed) {
                append(text(activity, R.string.stack_account_mismatch_note, selected, observed))
            } else if (AccountHint.resolveInjectionAccount() == null) {
                append(text(activity, R.string.stack_account_unpinned_note))
            }
        }
        val message = text(
            activity,
            R.string.stack_dialog_summary,
            trialStackAccountSummary(activity),
            tierFamilyLabel(activity, group.family),
            picked.size,
            selection.targetRecurringPeriod,
            lines,
            notes,
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.stack_dialog_title, picked.size))
            .setMessage(message)
            .setPositiveButton(text(activity, R.string.action_checkout)) { _, _ ->
                if (isCurrent(id)) {
                    refreshAndLaunchTrialStack(
                        activity = activity,
                        id = id,
                        productMap = productMap,
                        rawCandidates = rawCandidates,
                        includeRiskyLong = includeRiskyLong,
                        group = group,
                        picked = picked,
                        onRescanAccount = onRescanAccount,
                    )
                }
            }
            .setNeutralButton(text(activity, R.string.action_back)) { _, _ ->
                if (isCurrent(id)) {
                    showTrialStackPicker(activity, id, productMap, rawCandidates, includeRiskyLong, group, picked.map { it.productId }.toSet(), onRescanAccount)
                }
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun refreshAndLaunchTrialStack(
        activity: Activity,
        id: Int,
        productMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        group: TrialStackGroup,
        picked: List<TrialStackCandidate>,
        onRescanAccount: () -> Unit,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        AccountHint.setAutoInjectionSuppressed(false)
        toastShort(R.string.status_refreshing_offer)
        // Fresh BillingClient without auto-reconnect or concurrent queries, matching hoangsvit/google-ai --launch.
        connectBilling(
            activity = activity,
            id = id,
            autoReconnect = false,
            fetchCountry = false,
            onReady = { billing ->
                querySingleBatchProducts(billing, id, picked.map { it.productId }, "trial_stack_refresh") { outcome ->
                    if (!isCurrent(id)) return@querySingleBatchProducts
                    if (outcome.scanState == OfferScanState.UNAVAILABLE) {
                        onUi(id) { currentActivity ->
                            showErrorDialog(
                                id,
                                text(currentActivity, R.string.error_scan_incomplete, outcome.formatIncompleteBreakdown()),
                            )
                        }
                        return@querySingleBatchProducts
                    }
                    val freshProducts = outcome.products
                    val freshMap = freshProducts.associateBy { it.productId }
                    val freshEntries = freshProducts.flatMap { product ->
                        product.subscriptionOfferDetails.orEmpty().map { offer ->
                            buildOfferEntry(product, offer)
                        }
                    }
                    val match = TrialStackPolicy.matchFreshCandidates(
                        picked = picked,
                        freshCandidates = toTrialStackCandidates(freshEntries),
                        includeRiskyLong = includeRiskyLong,
                    )
                    val unfetchedReasons = outcome.unfetchedByProductId()
                    onUi(id) { currentActivity ->
                        if (match.missingProductIds.isNotEmpty()) {
                            showTrialStackRefreshPartialDialog(
                                activity = currentActivity,
                                billing = billing,
                                id = id,
                                productMap = freshMap,
                                pickerProductMap = productMap + freshMap,
                                rawCandidates = rawCandidates,
                                includeRiskyLong = includeRiskyLong,
                                group = group,
                                match = match,
                                unfetchedReasons = unfetchedReasons,
                                onRescanAccount = onRescanAccount,
                            )
                        } else {
                            launchTrialStackCheckout(
                                activity = currentActivity,
                                billing = billing,
                                id = id,
                                productMap = freshMap,
                                rawCandidates = rawCandidates,
                                includeRiskyLong = includeRiskyLong,
                                group = group,
                                items = match.matched,
                                onRescanAccount = onRescanAccount,
                            )
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(id, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun showTrialStackRefreshPartialDialog(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        productMap: Map<String, ProductDetails>,
        pickerProductMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        group: TrialStackGroup,
        match: FreshTrialStackMatch,
        unfetchedReasons: Map<String, Int> = emptyMap(),
        onRescanAccount: () -> Unit,
    ) {
        val missingText = match.missingProductIds.joinToString(", ") { sku ->
            val reason = unfetchedReasons[sku]?.let(::unfetchedStatusLabel)
            if (reason != null) "$sku [$reason]" else sku
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.stack_refresh_partial_title))
        if (match.matched.isEmpty()) {
            builder
                .setMessage(text(activity, R.string.stack_refresh_all_unavailable, missingText))
                .setPositiveButton(text(activity, R.string.action_account)) { _, _ ->
                    if (isCurrent(id)) {
                        showAccountPicker(activity, id, emptyList(), FilterMode.ALL, rescanOnSelect = false, onAccountSelected = onRescanAccount)
                    }
                }
                .setNeutralButton(text(activity, R.string.action_payments_guide)) { _, _ ->
                    if (isCurrent(id)) showPaymentsGuide(activity)
                }
                .setNegativeButton(text(activity, R.string.action_close), null)
        } else {
            builder
                .setMessage(text(activity, R.string.stack_refresh_partial_message, missingText, match.matched.size))
                .setPositiveButton(text(activity, R.string.action_continue_remaining, match.matched.size)) { _, _ ->
                    if (isCurrent(id)) {
                        launchTrialStackCheckout(
                            activity = activity,
                            billing = billing,
                            id = id,
                            productMap = productMap,
                            rawCandidates = rawCandidates,
                            includeRiskyLong = includeRiskyLong,
                            group = group,
                            items = match.matched,
                            onRescanAccount = onRescanAccount,
                        )
                    }
                }
                .setNeutralButton(text(activity, R.string.action_back)) { _, _ ->
                    if (isCurrent(id)) {
                        showTrialStackPicker(
                            activity = activity,
                            id = id,
                            productMap = pickerProductMap,
                            rawCandidates = rawCandidates,
                            includeRiskyLong = includeRiskyLong,
                            group = group,
                            selectedIds = match.matched.map { it.productId }.toSet(),
                            onRescanAccount = onRescanAccount,
                        )
                    }
                }
                .setNegativeButton(text(activity, R.string.action_cancel), null)
        }
        builder.show()
    }

    private fun launchTrialStackCheckout(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        productMap: Map<String, ProductDetails>,
        rawCandidates: List<TrialStackCandidate>,
        includeRiskyLong: Boolean,
        group: TrialStackGroup,
        items: List<TrialStackCandidate>,
        onRescanAccount: () -> Unit,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        if (!billing.isReady) {
            showErrorDialog(id, text(activity, R.string.error_disconnected))
            return
        }
        val cartIssue = MultiCartPolicy.validate(
            items.map { candidate ->
                MultiCartItem(
                    productId = candidate.productId,
                    basePlanId = candidate.basePlanId,
                    offerId = candidate.offerId,
                    offerToken = candidate.offerToken,
                    phases = listOf(
                        OfferPhase(
                            amountMicros = candidate.firstPhaseAmountMicros,
                            formattedPrice = candidate.firstPhaseFormattedPrice,
                            billingPeriod = candidate.period,
                            billingCycles = 1,
                            recurrenceMode = OfferPhase.RECURRENCE_FINITE,
                            currencyCode = candidate.currencyCode,
                        ),
                        OfferPhase(
                            amountMicros = 1L,
                            formattedPrice = "",
                            billingPeriod = candidate.recurringPeriod,
                            billingCycles = 0,
                            recurrenceMode = if (candidate.isAutoRenewing) OfferPhase.RECURRENCE_INFINITE else OfferPhase.RECURRENCE_NON_RECURRING,
                            currencyCode = candidate.currencyCode,
                        ),
                    ),
                    hasInstallmentPlan = candidate.hasInstallmentPlan,
                )
            },
            MultiCartPolicy.Rules(minItems = 1, maxItems = 35, requireSameRecurringPeriod = true),
        )
        if (cartIssue != null) {
            showErrorDialog(id, text(activity, R.string.multi_cart_invalid, cartIssue.name))
            return
        }
        val paramsList = items.mapNotNull { candidate ->
            val product = productMap[candidate.productId] ?: return@mapNotNull null
            BillingFlowParams.ProductDetailsParams.newBuilder()
                .setProductDetails(product)
                .setOfferToken(candidate.offerToken)
                .build()
        }
        if (paramsList.size != items.size) {
            showErrorDialog(id, text(activity, R.string.error_offer_unavailable))
            return
        }
        try {
            val flowParams = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(paramsList)
                .build()
            val label = "stack:${items.size}_trials"
            val traceItems = items.joinToString(",") { "${it.productId}[${it.offerId ?: it.basePlanId}:${it.period}]" }
            recordLaunchTrace(
                flow = "trial_stack(${items.size})",
                itemsSummary = traceItems,
                mode = "new",
                currencies = items.map { it.currencyCode },
            )
            pendingTrialStack = PendingTrialStack(
                productMap = productMap,
                rawCandidates = rawCandidates,
                includeRiskyLong = includeRiskyLong,
                group = group,
                picked = items,
                onRescanAccount = onRescanAccount,
            )
            executeBillingFlow(
                activity = activity,
                billing = billing,
                id = id,
                skuLabel = label,
                params = flowParams,
                expectedProducts = items.map { it.productId }.toSet(),
            )
        } catch (t: Throwable) {
            pendingTrialStack = null
            awaitingCheckoutCallback = false
            Log.e(TAG, "Trial stack launch threw", t)
            showErrorDialog(id, text(activity, R.string.error_checkout_exception, t.javaClass.simpleName))
        }
    }

    private fun showTrialStackFailureDialog(
        id: Int,
        responseCode: Int,
        detail: String,
        failedStack: PendingTrialStack,
    ) {
        val codeLabel = when (responseCode) {
            BillingClient.BillingResponseCode.ITEM_UNAVAILABLE -> "ITEM_UNAVAILABLE (4)"
            BillingClient.BillingResponseCode.USER_CANCELED -> "USER_CANCELED (1)"
            BillingClient.BillingResponseCode.DEVELOPER_ERROR -> "DEVELOPER_ERROR (5)"
            BillingClient.BillingResponseCode.BILLING_UNAVAILABLE -> "BILLING_UNAVAILABLE (3)"
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> "ITEM_ALREADY_OWNED (7)"
            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE -> "SERVICE_UNAVAILABLE (2)"
            else -> "CODE $responseCode"
        }
        val injectedHint = AccountHint.lastInjectedAccount?.let(AccountHint::mask) ?: "none (Play Store active)"
        val detailLine = buildString {
            append(codeLabel)
            if (detail.isNotBlank()) append(" ($detail)")
            append(" | accountName=$injectedHint")
        }
        val skuLines = failedStack.picked.joinToString("\n") { item ->
            val offerHint = item.offerId?.takeIf { it.isNotBlank() } ?: item.basePlanId
            "- ${item.productId} ($offerHint, ${item.period})"
        }
        onUi(id) { activity ->
            val builder = AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.stack_failure_title, codeLabel))
                .setMessage(
                    text(
                        activity,
                        R.string.stack_failure_message,
                        trialStackAccountSummary(activity),
                        billingCountryLabel(),
                        failedStack.picked.size,
                        skuLines,
                        detailLine,
                    ),
                )
            if (failedStack.picked.size > 1) {
                val singleShortest = failedStack.picked.first()
                builder
                    .setNegativeButton(text(activity, R.string.action_close), null)
                    .setPositiveButton(text(activity, R.string.action_bisect_presets)) { _, _ ->
                        if (isCurrent(id)) {
                            showTrialStackPresets(
                                activity = activity,
                                id = id,
                                productMap = failedStack.productMap,
                                rawCandidates = failedStack.rawCandidates,
                                includeRiskyLong = failedStack.includeRiskyLong,
                                group = failedStack.group,
                                currentPicked = failedStack.picked,
                                onRescanAccount = failedStack.onRescanAccount,
                            )
                        }
                    }
                    .setNeutralButton(text(activity, R.string.action_test_single_shortest)) { _, _ ->
                        if (isCurrent(id)) {
                            refreshAndLaunchTrialStack(
                                activity = activity,
                                id = id,
                                productMap = failedStack.productMap,
                                rawCandidates = failedStack.rawCandidates,
                                includeRiskyLong = failedStack.includeRiskyLong,
                                group = failedStack.group,
                                picked = listOf(singleShortest),
                                onRescanAccount = failedStack.onRescanAccount,
                            )
                        }
                    }
            } else {
                val failedSku = failedStack.picked.firstOrNull()?.productId.orEmpty()
                val nextCandidate = TrialStackPolicy.nextShorterCandidate(failedStack.group.selection.included, failedSku)
                builder.setNegativeButton(text(activity, R.string.action_close), null)
                if (nextCandidate != null) {
                    builder.setPositiveButton(text(activity, R.string.action_try_next_sku, nextCandidate.period)) { _, _ ->
                        if (isCurrent(id)) {
                            refreshAndLaunchTrialStack(
                                activity = activity,
                                id = id,
                                productMap = failedStack.productMap,
                                rawCandidates = failedStack.rawCandidates,
                                includeRiskyLong = failedStack.includeRiskyLong,
                                group = failedStack.group,
                                picked = listOf(nextCandidate),
                                onRescanAccount = failedStack.onRescanAccount,
                            )
                        }
                    }
                } else {
                    builder.setPositiveButton(text(activity, R.string.action_account)) { _, _ ->
                        if (isCurrent(id)) {
                            showAccountPicker(
                                activity = activity,
                                id = id,
                                allOffers = emptyList(),
                                mode = FilterMode.ALL,
                                rescanOnSelect = false,
                                onAccountSelected = failedStack.onRescanAccount,
                            )
                        }
                    }
                }
                builder.setNeutralButton(text(activity, R.string.action_payments_guide)) { _, _ ->
                    if (isCurrent(id)) showPaymentsGuide(activity)
                }
            }
            builder.show()
        }
    }

    private fun showSequentialStackPicker(activity: Activity) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        val modes = TrialStackPolicy.sequentialTargetModes
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.seq_stack_pick_title))
            .setItems(modes.map { it.first }.toTypedArray()) { _, index ->
                startSequentialQueueFlow(mode = modes[index].second)
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun startSequentialQueueFlow(
        mode: TrialStackPolicy.SequentialMode = TrialStackPolicy.SequentialMode.INDIA_SAME_SKU_CHAINS,
        manualToken: String? = null,
    ) {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        toastShort(R.string.status_querying_trial_stack)

        val querySkus = TrialStackPolicy.sequentialSkusForMode(mode)
        val title = TrialStackPolicy.sequentialTargetModes.firstOrNull { it.second == mode }?.first ?: mode.name

        connectBilling(
            activity = activity,
            id = currentId,
            autoReconnect = false,
            fetchCountry = true,
            onReady = { billing ->
                querySingleBatchProducts(billing, currentId, querySkus, "seq_queue:${mode.name.lowercase()}") { outcome ->
                    val entries = outcome.products.flatMap { product ->
                        product.subscriptionOfferDetails.orEmpty().map { offer ->
                            buildOfferEntry(product, offer)
                        }
                    }
                    queryGoogleOneRecords(billing, currentId) { _, records ->
                        val effectiveRecords = mergeManualTokenRecord(
                            manualToken,
                            querySkus.firstOrNull() ?: TrialStackPolicy.SUBS_VARIANT_PRODUCT_ID,
                            records,
                        )
                        val activeProducts = SubscriptionPolicy.findReplaceable(effectiveRecords)
                            .flatMap { it.products }
                            .toSet()
                        val preferOpen = mode == TrialStackPolicy.SequentialMode.INDIA_UNRESTRICTED ||
                            mode == TrialStackPolicy.SequentialMode.INDIA_SAME_SKU_CHAINS
                        val chainsOnly = mode == TrialStackPolicy.SequentialMode.INDIA_SAME_SKU_CHAINS
                        val preferredFamily = if (mode == TrialStackPolicy.SequentialMode.INDIA_ADDONS) {
                            TrialTierFamily.ADDON
                        } else {
                            null
                        }
                        val queue = buildSequentialSteps(
                            entries = entries,
                            includeRiskyLong = false,
                            preferredFamily = preferredFamily,
                            preferUnrestrictedFirst = preferOpen,
                            activeProductIds = activeProducts,
                            stackableChainsOnly = chainsOnly,
                        )
                        onUi(currentId) { currentActivity ->
                            showSequentialQueueDialog(
                                activity = currentActivity,
                                id = currentId,
                                title = title,
                                queue = queue,
                                activeRecords = effectiveRecords,
                                completedKeys = emptySet(),
                                failedKeys = emptySet(),
                                incompleteDetail = if (outcome.isIncomplete) outcome.formatIncompleteBreakdown() else null,
                                onReload = { token -> startSequentialQueueFlow(mode = mode, manualToken = token) },
                            )
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun launchSequentialQueueFromOffers(
        activity: Activity,
        id: Int,
        title: String,
        offers: List<OfferEntry>,
    ) {
        withReadyBilling(activity, id) { billing ->
            queryGoogleOneRecords(billing, id) { _, records ->
                val activeProducts = SubscriptionPolicy.findReplaceable(records)
                    .flatMap { it.products }
                    .toSet()
                val queue = buildSequentialSteps(
                    entries = offers,
                    includeRiskyLong = true,
                    preferredFamily = null,
                    activeProductIds = activeProducts,
                ).ifEmpty {
                    offers.mapNotNull { offer ->
                        val candidate = toTrialStackCandidates(listOf(offer)).firstOrNull() ?: return@mapNotNull null
                        SequentialStepItem(candidate, offer)
                    }
                }
                onUi(id) { currentActivity ->
                    if (queue.isEmpty()) {
                        startSequentialQueueFlow(TrialStackPolicy.SequentialMode.INDIA_SAME_SKU_CHAINS)
                        return@onUi
                    }
                    showSequentialQueueDialog(
                        activity = currentActivity,
                        id = id,
                        title = title,
                        queue = queue,
                        activeRecords = records,
                        completedKeys = emptySet(),
                        onReload = { token ->
                            val merged = mergeManualTokenRecord(token, queue.first().candidate.productId, records)
                            showSequentialQueueDialog(
                                activity = currentActivity,
                                id = id,
                                title = title,
                                queue = queue,
                                activeRecords = merged,
                                completedKeys = emptySet(),
                                onReload = { nextToken ->
                                    startSequentialQueueFlow(TrialStackPolicy.SequentialMode.INDIA_SAME_SKU_CHAINS, manualToken = nextToken)
                                },
                            )
                        },
                    )
                }
            }
        }
    }

    private fun buildSequentialSteps(
        entries: List<OfferEntry>,
        includeRiskyLong: Boolean,
        preferredFamily: TrialTierFamily?,
        preferUnrestrictedFirst: Boolean = false,
        activeProductIds: Set<String> = emptySet(),
        stackableChainsOnly: Boolean = false,
    ): List<SequentialStepItem> {
        val entryByKey = LinkedHashMap<String, OfferEntry>()
        for (entry in entries) {
            val key = "${entry.product.productId.lowercase()}|${entry.details.basePlanId}|${entry.details.offerId.orEmpty().lowercase()}"
            entryByKey.putIfAbsent(key, entry)
        }
        val ordered = TrialStackPolicy.selectSequentialQueue(
            candidates = toTrialStackCandidates(entries),
            includeRiskyLong = includeRiskyLong,
            preferredFamily = preferredFamily,
            excludeRestricted = true,
            preferUnrestrictedFirst = preferUnrestrictedFirst,
            activeProductIds = activeProductIds,
            stackableChainsOnly = stackableChainsOnly,
        )
        return ordered.mapNotNull { candidate ->
            val key = TrialStackPolicy.sequentialStepKey(candidate)
            val entry = entryByKey[key] ?: return@mapNotNull null
            SequentialStepItem(candidate, entry)
        }
    }

    private fun mergeManualTokenRecord(
        manualToken: String?,
        fallbackProductId: String,
        records: List<SubscriptionRecord>,
    ): List<SubscriptionRecord> {
        if (manualToken.isNullOrBlank()) return records
        val manual = SubscriptionRecord(
            orderId = "manual-token",
            packageName = SubscriptionPolicy.GOOGLE_ONE_PACKAGE,
            products = listOf(fallbackProductId),
            purchaseToken = manualToken.trim(),
            purchaseState = SubscriptionRecord.STATE_PURCHASED,
            isAutoRenewing = true,
            isAcknowledged = true,
            purchaseTime = System.currentTimeMillis(),
        )
        return listOf(manual) + records.filterNot { it.purchaseToken == manual.purchaseToken }
    }

    private fun showSequentialQueueDialog(
        activity: Activity,
        id: Int,
        title: String,
        queue: List<SequentialStepItem>,
        activeRecords: List<SubscriptionRecord>,
        completedKeys: Set<String>,
        failedKeys: Set<String> = emptySet(),
        incompleteDetail: String? = null,
        onReload: (String?) -> Unit,
    ) {
        if (queue.isEmpty()) {
            val emptyMessage = buildString {
                append(text(activity, R.string.seq_queue_empty, title, trialStackAccountSummary(activity)))
                if (!incompleteDetail.isNullOrBlank()) {
                    append("\n\n")
                    append(text(activity, R.string.error_scan_incomplete, incompleteDetail))
                }
            }
            AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.seq_stack_title))
                .setMessage(emptyMessage)
                .setPositiveButton(text(activity, R.string.action_india_scan)) { _, _ ->
                    if (isCurrent(id)) scanSkus(SkuCatalog.indiaScanSkus(), text(activity, R.string.scan_label_india), FilterMode.FREE_TRIALS)
                }
                .setNeutralButton(text(activity, R.string.action_account)) { _, _ ->
                    if (isCurrent(id)) {
                        showAccountPicker(activity, id, emptyList(), FilterMode.FREE_TRIALS, rescanOnSelect = false) {
                            onReload(null)
                        }
                    }
                }
                .setNegativeButton(text(activity, R.string.action_ok), null)
                .show()
            return
        }
        val activeSub = SubscriptionPolicy.findReplaceable(activeRecords).firstOrNull()
        val offerCountByProduct = queue.groupingBy { it.candidate.productId.lowercase() }.eachCount()
        val labels = queue.mapIndexed { idx, item ->
            val statePrefix = when {
                item.key in completedKeys -> "[DONE] "
                item.key in failedKeys -> "[FAIL] "
                else -> ""
            }
            val isAddon = TrialStackPolicy.tierFamilyOf(item.candidate.productId) == TrialTierFamily.ADDON
            val offerCount = offerCountByProduct[item.candidate.productId.lowercase()] ?: 1
            val sameSku = activeSub != null && activeSub.products.any { it.equals(item.candidate.productId, ignoreCase = true) }
            val gateTag = when {
                isAddon -> "addon"
                TrialStackPolicy.isUnrestrictedFreeTrial(item.candidate) -> "open"
                else -> "EFT"
            }
            val modeTag = when {
                isAddon -> "new"
                activeSub == null && offerCount >= 2 -> "x$offerCount/new"
                activeSub == null -> "1-shot/new"
                !activeSub.isAutoRenewing -> "canceled!"
                sameSku -> "STACK mode=5"
                else -> "CROSS-SKU!"
            }
            val offerTag = item.candidate.offerId ?: item.candidate.basePlanId
            "$statePrefix${idx + 1}. ${item.candidate.productId} ($offerTag) | ${item.candidate.period} [$gateTag/$modeTag]"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.seq_queue_title, queue.size))
            .setItems(labels) { _, index ->
                if (!isCurrent(id)) return@setItems
                confirmSequentialQueueStep(
                    activity = activity,
                    id = id,
                    title = title,
                    queue = queue,
                    stepIndex = index,
                    activeSub = activeSub,
                    prorationMode = BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE,
                    completedKeys = completedKeys,
                    failedKeys = failedKeys,
                )
            }
            .setPositiveButton(text(activity, R.string.action_paste_token)) { _, _ ->
                if (isCurrent(id)) showPasteTokenDialog(activity, onReload)
            }
            .setNeutralButton(text(activity, R.string.action_account)) { _, _ ->
                if (isCurrent(id)) {
                    showAccountPicker(activity, id, emptyList(), FilterMode.FREE_TRIALS, rescanOnSelect = false) {
                        onReload(null)
                    }
                }
            }
            .setNegativeButton(text(activity, R.string.action_close), null)
            .show()
    }

    private fun showPasteTokenDialog(
        activity: Activity,
        onTokenApplied: (String) -> Unit,
    ) {
        val input = EditText(activity).apply {
            hint = text(activity, R.string.seq_stack_paste_token_hint)
            setSingleLine(true)
        }
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.seq_stack_paste_token_title))
            .setMessage(text(activity, R.string.seq_stack_paste_token_message))
            .setView(input)
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .setPositiveButton(text(activity, R.string.action_continue)) { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.length < 16) {
                    toastShort(R.string.seq_stack_token_invalid)
                } else {
                    toastShort(R.string.seq_stack_token_applied)
                    onTokenApplied(raw)
                }
            }
            .show()
    }

    private fun prorationModeShortLabel(mode: Int): String = when (mode) {
        BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE -> "mode=5 CHARGE_FULL"
        BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITHOUT_PRORATION -> "mode=3 NO_PRORATE"
        BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITH_TIME_PRORATION -> "mode=1 TIME_PRORATE"
        BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.DEFERRED -> "mode=4 DEFERRED"
        0 -> "new sub"
        else -> "mode=$mode"
    }

    private fun showSequentialModePicker(
        activity: Activity,
        id: Int,
        title: String,
        queue: List<SequentialStepItem>,
        stepIndex: Int,
        activeSub: SubscriptionRecord?,
        completedKeys: Set<String>,
        failedKeys: Set<String> = emptySet(),
    ) {
        val modes = listOf(
            "mode=5 CHARGE_FULL_PRICE (Recommended)" to BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE,
            "mode=3 WITHOUT_PRORATION" to BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITHOUT_PRORATION,
            "mode=1 WITH_TIME_PRORATION" to BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITH_TIME_PRORATION,
            "mode=4 DEFERRED" to BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.DEFERRED,
            "New Subscription (no replacement token)" to 0,
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.replace_mode_title))
            .setItems(modes.map { it.first }.toTypedArray()) { _, idx ->
                if (!isCurrent(id)) return@setItems
                val chosenMode = modes[idx].second
                confirmSequentialQueueStep(
                    activity = activity,
                    id = id,
                    title = title,
                    queue = queue,
                    stepIndex = stepIndex,
                    activeSub = if (chosenMode == 0) null else activeSub,
                    prorationMode = if (chosenMode == 0) BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE else chosenMode,
                    completedKeys = completedKeys,
                    failedKeys = failedKeys,
                    allowCrossSkuOverride = chosenMode != 0,
                )
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun confirmSequentialQueueStep(
        activity: Activity,
        id: Int,
        title: String,
        queue: List<SequentialStepItem>,
        stepIndex: Int,
        activeSub: SubscriptionRecord?,
        prorationMode: Int,
        completedKeys: Set<String>,
        failedKeys: Set<String> = emptySet(),
        allowCrossSkuOverride: Boolean = false,
    ) {
        val item = queue.getOrNull(stepIndex) ?: return
        val step = item.candidate
        val offerEntry = item.offerEntry
        val offerLabel = step.offerId ?: step.basePlanId
        val isAddon = TrialStackPolicy.tierFamilyOf(step.productId) == TrialTierFamily.ADDON
        // Add-ons must never replace the user's base Google One subscription.
        val effectiveActiveSub = if (isAddon) null else activeSub
        val state = PendingSequentialStack(
            title = title,
            queue = queue,
            stepIndex = stepIndex,
            prorationMode = if (effectiveActiveSub == null) 0 else prorationMode,
            activeSub = effectiveActiveSub,
            completedKeys = completedKeys,
            failedKeys = failedKeys,
        )
        if (effectiveActiveSub != null && !effectiveActiveSub.isAutoRenewing) {
            val message = text(
                activity,
                R.string.seq_stack_confirm_upgrade_target,
                trialStackAccountSummary(activity),
                formatRecordLabel(effectiveActiveSub),
                step.productId,
                offerLabel,
                step.period,
                text(activity, R.string.seq_stack_canceled_warning),
            )
            AlertDialog.Builder(activity)
                .setTitle("${text(activity, R.string.seq_stack_title)} (${stepIndex + 1}/${queue.size})")
                .setMessage(message)
                .setPositiveButton(text(activity, R.string.action_manage_play)) { _, _ ->
                    openPlaySubscriptions(activity)
                }
                .setNeutralButton(text(activity, R.string.action_resubscribe_no_update)) { _, _ ->
                    if (!isCurrent(id)) return@setNeutralButton
                    pendingSequentialStack = state.copy(prorationMode = 0, activeSub = null)
                    launchSequentialOfferFresh(activity, id, offerEntry, replacement = null)
                }
                .setNegativeButton(text(activity, R.string.action_cancel), null)
                .show()
            return
        }
        val sameSku = effectiveActiveSub == null ||
            effectiveActiveSub.products.any { it.equals(step.productId, ignoreCase = true) }
        if (effectiveActiveSub != null && !sameSku && !allowCrossSkuOverride) {
            val activeSkuLabel = effectiveActiveSub.products.firstOrNull().orEmpty().ifBlank { "Google One" }
            val sameSkuIndex = queue.indexOfFirst { candidateItem ->
                candidateItem.key !in completedKeys &&
                    candidateItem.key !in failedKeys &&
                    effectiveActiveSub.products.any { it.equals(candidateItem.candidate.productId, ignoreCase = true) }
            }
            val blockBuilder = AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.seq_cross_sku_block_title))
                .setMessage(
                    text(
                        activity,
                        R.string.seq_cross_sku_block_message,
                        trialStackAccountSummary(activity),
                        activeSkuLabel,
                        step.productId,
                        offerLabel,
                    ),
                )
                .setNeutralButton(text(activity, R.string.action_change_mode, prorationModeShortLabel(prorationMode))) { _, _ ->
                    if (isCurrent(id)) {
                        showSequentialModePicker(activity, id, title, queue, stepIndex, effectiveActiveSub, completedKeys, failedKeys)
                    }
                }
                .setNegativeButton(text(activity, R.string.action_cancel), null)
            if (sameSkuIndex in queue.indices) {
                blockBuilder.setPositiveButton(text(activity, R.string.action_stack_same_sku, sameSkuIndex + 1, queue.size)) { _, _ ->
                    if (isCurrent(id)) {
                        confirmSequentialQueueStep(
                            activity = activity,
                            id = id,
                            title = title,
                            queue = queue,
                            stepIndex = sameSkuIndex,
                            activeSub = effectiveActiveSub,
                            prorationMode = prorationMode,
                            completedKeys = completedKeys,
                            failedKeys = failedKeys,
                        )
                    }
                }
            } else {
                blockBuilder.setPositiveButton(text(activity, R.string.action_try_new_no_token)) { _, _ ->
                    if (!isCurrent(id)) return@setPositiveButton
                    pendingSequentialStack = state.copy(prorationMode = 0, activeSub = null)
                    launchSequentialOfferFresh(activity, id, offerEntry, replacement = null)
                }
            }
            blockBuilder.show()
            return
        }
        val extraNotes = buildString {
            if (isAddon) append(text(activity, R.string.seq_addon_standalone_note))
            if (effectiveActiveSub != null) {
                append("\nMode: ${prorationModeShortLabel(prorationMode)}")
                val sameSku = effectiveActiveSub.products.any { it.equals(step.productId, ignoreCase = true) }
                val isInRegion = TrialStackPolicy.multiLineUnsupportedRegion(
                    cachedCountryCode ?: HookDiagnostics.currentBillingCountry(),
                    listOf(step.currencyCode),
                ) != null
                if (!sameSku && isInRegion) {
                    append(text(activity, R.string.seq_in_cross_sku_warning))
                }
            }
            if (AccountHint.resolveInjectionAccount() == null) {
                append(text(activity, R.string.stack_account_unpinned_note))
            }
        }
        val message = if (effectiveActiveSub == null) {
            text(activity, R.string.seq_stack_confirm_new_target, trialStackAccountSummary(activity), step.productId, offerLabel, step.period) + extraNotes
        } else {
            text(
                activity,
                R.string.seq_stack_confirm_upgrade_target,
                trialStackAccountSummary(activity),
                formatRecordLabel(effectiveActiveSub),
                step.productId,
                offerLabel,
                step.period,
                extraNotes,
            )
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("${text(activity, R.string.seq_stack_title)} (${stepIndex + 1}/${queue.size})")
            .setMessage(message)
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .setPositiveButton(text(activity, R.string.action_checkout)) { _, _ ->
                if (!isCurrent(id)) return@setPositiveButton
                val replacement = effectiveActiveSub?.let {
                    ReplacementRequest(
                        oldSubscription = it,
                        prorationMode = prorationMode,
                    )
                }
                pendingSequentialStack = state
                launchSequentialOfferFresh(activity, id, offerEntry, replacement)
            }
        if (effectiveActiveSub != null) {
            dialog.setNeutralButton(text(activity, R.string.action_change_mode, prorationModeShortLabel(prorationMode))) { _, _ ->
                if (isCurrent(id)) {
                    showSequentialModePicker(activity, id, title, queue, stepIndex, effectiveActiveSub, completedKeys, failedKeys)
                }
            }
        }
        dialog.show()
    }

    private fun launchSequentialOfferFresh(
        activity: Activity,
        id: Int,
        offerEntry: OfferEntry,
        replacement: ReplacementRequest?,
    ) {
        connectBilling(
            activity = activity,
            id = id,
            autoReconnect = false,
            fetchCountry = false,
            onReady = { freshBilling ->
                refreshOfferAndLaunch(activity, freshBilling, id, offerEntry, replacement, verifyUnchangedPrice = true)
            },
            onConnectFailed = { code, msg ->
                pendingSequentialStack = null
                showErrorDialog(id, text(activity, R.string.error_connect_failed, code, msg))
            },
        )
    }

    private fun showMultiCartFailureDialog(
        id: Int,
        responseCode: Int,
        detail: String,
        failedCart: PendingMultiCart,
    ) {
        val codeLabel = billingCodeLabel(responseCode)
        val detailLine = buildString {
            append(codeLabel)
            if (detail.isNotBlank()) append(" ($detail)")
        }
        val skuLines = failedCart.offers.joinToString("\n") { offer ->
            val offerTag = offer.details.offerId ?: offer.details.basePlanId
            "- ${offer.product.productId} ($offerTag)"
        }
        if (responseCode == BillingClient.BillingResponseCode.USER_CANCELED) {
            val cartProductIds = failedCart.offers.map { it.product.productId }
            onUi(id) { activity ->
                AlertDialog.Builder(activity)
                    .setTitle(text(activity, R.string.stack_working_subset_title, failedCart.offers.size))
                    .setMessage(
                        text(
                            activity,
                            R.string.stack_working_subset_message,
                            accountSummary(activity),
                            failedCart.offers.size,
                            skuLines,
                        ),
                    )
                    .setPositiveButton(text(activity, R.string.action_confirm_free_ok)) { _, _ ->
                        if (isCurrent(id)) {
                            showMultiCartPicker(
                                activity = activity,
                                id = id,
                                allOffers = failedCart.allOffers,
                                stage = failedCart.stage,
                                targetRecurringPeriod = failedCart.targetRecurringPeriod,
                                verifiedOkProducts = failedCart.verifiedOkProducts + cartProductIds,
                                failedProducts = failedCart.failedProducts - cartProductIds.toSet(),
                            )
                        }
                    }
                    .setNeutralButton(text(activity, R.string.action_mark_paid_bad)) { _, _ ->
                        if (isCurrent(id)) {
                            val nextFailed = if (failedCart.offers.size == 1) {
                                failedCart.failedProducts + cartProductIds
                            } else {
                                failedCart.failedProducts
                            }
                            showMultiCartPicker(
                                activity = activity,
                                id = id,
                                allOffers = failedCart.allOffers,
                                stage = failedCart.stage,
                                targetRecurringPeriod = failedCart.targetRecurringPeriod,
                                verifiedOkProducts = failedCart.verifiedOkProducts - cartProductIds.toSet(),
                                failedProducts = nextFailed,
                            )
                        }
                    }
                    .setNegativeButton(text(activity, R.string.action_close), null)
                    .show()
            }
            return
        }
        val updatedFailed = if (failedCart.offers.size == 1) {
            failedCart.failedProducts + failedCart.offers.first().product.productId
        } else {
            failedCart.failedProducts
        }
        onUi(id) { activity ->
            val items = failedCart.offers.map(::toMultiCartItem)
            val openOffers = MultiCartPolicy.openOnlyIndices(items).map(failedCart.offers::get)
            val cleanOffers = MultiCartPolicy.stripConflictIndices(items).map(failedCart.offers::get)
            val halfCount = ((failedCart.offers.size + 1) / 2).coerceAtLeast(1)
            val firstHalf = failedCart.offers.take(halfCount)
            val remainingWithoutBad = if (failedCart.offers.size == 1) {
                val filteredAll = failedCart.allOffers.filter { it.product.productId !in updatedFailed }
                val remIndices = MultiCartPolicy.selectPickerIndices(
                    items = filteredAll.map(::toMultiCartItem),
                    includeRiskyLong = false,
                    targetRecurringPeriod = failedCart.targetRecurringPeriod,
                )
                remIndices.map(filteredAll::get).take(18)
            } else {
                emptyList()
            }
            val builder = AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.stack_failure_title, codeLabel))
                .setMessage(
                    text(
                        activity,
                        R.string.multi_cart_failure_message,
                        accountSummary(activity),
                        billingCountryLabel(),
                        detailLine,
                        failedCart.offers.size,
                        skuLines,
                    ),
                )
            when {
                failedCart.offers.size == 1 && remainingWithoutBad.isNotEmpty() -> {
                    builder.setPositiveButton(text(activity, R.string.action_retry_without_bad, remainingWithoutBad.size)) { _, _ ->
                        if (isCurrent(id)) {
                            refreshAndLaunchMultiCart(
                                activity = activity,
                                id = id,
                                reviewedOffers = remainingWithoutBad,
                                stage = "${failedCart.stage}_nobad",
                                requireSameRecurring = failedCart.requireSameRecurring,
                                allOffers = failedCart.allOffers,
                                targetRecurringPeriod = failedCart.targetRecurringPeriod,
                                verifiedOkProducts = failedCart.verifiedOkProducts,
                                failedProducts = updatedFailed,
                            )
                        }
                    }
                }

                openOffers.size in 2 until failedCart.offers.size -> {
                    builder.setPositiveButton(text(activity, R.string.action_try_open_only, openOffers.size)) { _, _ ->
                        if (isCurrent(id)) {
                            refreshAndLaunchMultiCart(
                                activity = activity,
                                id = id,
                                reviewedOffers = openOffers,
                                stage = "${failedCart.stage}_open",
                                requireSameRecurring = failedCart.requireSameRecurring,
                                allOffers = failedCart.allOffers,
                                targetRecurringPeriod = failedCart.targetRecurringPeriod,
                                verifiedOkProducts = failedCart.verifiedOkProducts,
                                failedProducts = updatedFailed,
                            )
                        }
                    }
                }

                cleanOffers.size in 2 until failedCart.offers.size -> {
                    builder.setPositiveButton(text(activity, R.string.action_drop_gated_skus, cleanOffers.size)) { _, _ ->
                        if (isCurrent(id)) {
                            refreshAndLaunchMultiCart(
                                activity = activity,
                                id = id,
                                reviewedOffers = cleanOffers,
                                stage = "${failedCart.stage}_clean",
                                requireSameRecurring = failedCart.requireSameRecurring,
                                allOffers = failedCart.allOffers,
                                targetRecurringPeriod = failedCart.targetRecurringPeriod,
                                verifiedOkProducts = failedCart.verifiedOkProducts,
                                failedProducts = updatedFailed,
                            )
                        }
                    }
                }

                failedCart.offers.size >= 2 -> {
                    val isEligibilityError = "user_ineligible" in detail.lowercase() ||
                        responseCode == BillingClient.BillingResponseCode.BILLING_UNAVAILABLE
                    val probeQueue = MultiCartPolicy.orderForEligibilityProbe(failedCart.offers.map(::toMultiCartItem))
                        .map(failedCart.offers::get)
                    if (isEligibilityError && probeQueue.isNotEmpty()) {
                        builder.setPositiveButton(text(activity, R.string.action_probe_one_by_one)) { _, _ ->
                            if (isCurrent(id)) {
                                launchEligibilityProbeStep(
                                    activity = activity,
                                    id = id,
                                    probe = PendingEligibilityProbe(
                                        queue = probeQueue,
                                        allOffers = failedCart.allOffers,
                                        stepIndex = 0,
                                        stage = "${failedCart.stage}_probe",
                                        verifiedOkProducts = failedCart.verifiedOkProducts,
                                        failedProducts = updatedFailed,
                                    ),
                                )
                            }
                        }
                    } else {
                        builder.setPositiveButton(text(activity, R.string.action_bisect_first_half, firstHalf.size)) { _, _ ->
                            if (isCurrent(id)) {
                                refreshAndLaunchMultiCart(
                                    activity = activity,
                                    id = id,
                                    reviewedOffers = firstHalf,
                                    stage = "${failedCart.stage}_half1",
                                    requireSameRecurring = failedCart.requireSameRecurring,
                                    allOffers = failedCart.allOffers,
                                    targetRecurringPeriod = failedCart.targetRecurringPeriod,
                                    verifiedOkProducts = failedCart.verifiedOkProducts,
                                    failedProducts = updatedFailed,
                                )
                            }
                        }
                    }
                }

                else -> {
                    builder.setPositiveButton(text(activity, R.string.action_back_to_picker)) { _, _ ->
                        if (isCurrent(id)) {
                            showMultiCartPicker(
                                activity = activity,
                                id = id,
                                allOffers = failedCart.allOffers,
                                stage = failedCart.stage,
                                targetRecurringPeriod = failedCart.targetRecurringPeriod,
                                verifiedOkProducts = failedCart.verifiedOkProducts,
                                failedProducts = updatedFailed,
                            )
                        }
                    }
                }
            }
            builder
                .setNeutralButton(text(activity, R.string.action_isolate_cart)) { _, _ ->
                    if (isCurrent(id)) {
                        showMultiCartIsolateDialog(activity, id, failedCart, updatedFailed)
                    }
                }
                .setNegativeButton(text(activity, R.string.action_edit_cart)) { _, _ ->
                    if (isCurrent(id)) {
                        showMultiCartPicker(
                            activity = activity,
                            id = id,
                            allOffers = failedCart.allOffers,
                            stage = failedCart.stage,
                            targetRecurringPeriod = failedCart.targetRecurringPeriod,
                            verifiedOkProducts = failedCart.verifiedOkProducts,
                            failedProducts = updatedFailed,
                        )
                    }
                }
                .show()
        }
    }

    private fun showMultiCartIsolateDialog(
        activity: Activity,
        id: Int,
        failedCart: PendingMultiCart,
        updatedFailed: Set<String>,
    ) {
        val items = failedCart.offers.map(::toMultiCartItem)
        val openOffers = MultiCartPolicy.openOnlyIndices(items).map(failedCart.offers::get)
        val cleanOffers = MultiCartPolicy.stripConflictIndices(items).map(failedCart.offers::get)
        val halfCount = ((failedCart.offers.size + 1) / 2).coerceAtLeast(1)
        val firstHalf = failedCart.offers.take(halfCount)
        val secondHalf = MultiCartPolicy.secondHalfIndices(items).map(failedCart.offers::get)
        val pairOffers = MultiCartPolicy.minimalSafePairIndices(items).map(failedCart.offers::get)
        val longestIdx = MultiCartPolicy.longestOfferIndex(items).coerceAtLeast(0)
        val singleLongest = failedCart.offers[longestIdx]

        val actions = mutableListOf<Pair<String, () -> Unit>>()
        val probeOrder = MultiCartPolicy.orderForEligibilityProbe(failedCart.allOffers.map(::toMultiCartItem))
            .map(failedCart.allOffers::get)
            .filter { it.product.productId !in updatedFailed }
        if (probeOrder.isNotEmpty()) {
            actions.add(
                text(activity, R.string.action_probe_one_by_one) to {
                    launchEligibilityProbeStep(
                        activity = activity,
                        id = id,
                        probe = PendingEligibilityProbe(
                            queue = probeOrder,
                            allOffers = failedCart.allOffers,
                            stepIndex = 0,
                            stage = "${failedCart.stage}_probe",
                            verifiedOkProducts = failedCart.verifiedOkProducts,
                            failedProducts = updatedFailed,
                        ),
                    )
                },
            )
        }
        if (openOffers.size in 1 until failedCart.offers.size) {
            actions.add(
                text(activity, R.string.action_try_open_only, openOffers.size) to {
                    refreshAndLaunchMultiCart(
                        activity = activity,
                        id = id,
                        reviewedOffers = openOffers,
                        stage = "${failedCart.stage}_open",
                        requireSameRecurring = failedCart.requireSameRecurring,
                        allOffers = failedCart.allOffers,
                        targetRecurringPeriod = failedCart.targetRecurringPeriod,
                        verifiedOkProducts = failedCart.verifiedOkProducts,
                        failedProducts = updatedFailed,
                    )
                },
            )
        }
        if (cleanOffers.size in 1 until failedCart.offers.size) {
            actions.add(
                text(activity, R.string.action_drop_gated_skus, cleanOffers.size) to {
                    refreshAndLaunchMultiCart(
                        activity = activity,
                        id = id,
                        reviewedOffers = cleanOffers,
                        stage = "${failedCart.stage}_clean",
                        requireSameRecurring = failedCart.requireSameRecurring,
                        allOffers = failedCart.allOffers,
                        targetRecurringPeriod = failedCart.targetRecurringPeriod,
                        verifiedOkProducts = failedCart.verifiedOkProducts,
                        failedProducts = updatedFailed,
                    )
                },
            )
        }
        if (failedCart.offers.size >= 2) {
            actions.add(
                text(activity, R.string.action_bisect_first_half, firstHalf.size) to {
                    refreshAndLaunchMultiCart(
                        activity = activity,
                        id = id,
                        reviewedOffers = firstHalf,
                        stage = "${failedCart.stage}_half1",
                        requireSameRecurring = failedCart.requireSameRecurring,
                        allOffers = failedCart.allOffers,
                        targetRecurringPeriod = failedCart.targetRecurringPeriod,
                        verifiedOkProducts = failedCart.verifiedOkProducts,
                        failedProducts = updatedFailed,
                    )
                },
            )
            actions.add(
                text(activity, R.string.action_bisect_second_half, secondHalf.size) to {
                    refreshAndLaunchMultiCart(
                        activity = activity,
                        id = id,
                        reviewedOffers = secondHalf,
                        stage = "${failedCart.stage}_half2",
                        requireSameRecurring = failedCart.requireSameRecurring,
                        allOffers = failedCart.allOffers,
                        targetRecurringPeriod = failedCart.targetRecurringPeriod,
                        verifiedOkProducts = failedCart.verifiedOkProducts,
                        failedProducts = updatedFailed,
                    )
                },
            )
        }
        if (failedCart.offers.size > 2) {
            actions.add(
                text(activity, R.string.action_test_safe_pair) to {
                    refreshAndLaunchMultiCart(
                        activity = activity,
                        id = id,
                        reviewedOffers = pairOffers,
                        stage = "${failedCart.stage}_pair",
                        requireSameRecurring = failedCart.requireSameRecurring,
                        allOffers = failedCart.allOffers,
                        targetRecurringPeriod = failedCart.targetRecurringPeriod,
                        verifiedOkProducts = failedCart.verifiedOkProducts,
                        failedProducts = updatedFailed,
                    )
                },
            )
        }
        actions.add(
            text(activity, R.string.action_test_single_longest) to {
                refreshAndLaunchMultiCart(
                    activity = activity,
                    id = id,
                    reviewedOffers = listOf(singleLongest),
                    stage = "${failedCart.stage}_single",
                    requireSameRecurring = false,
                    allOffers = failedCart.allOffers,
                    targetRecurringPeriod = failedCart.targetRecurringPeriod,
                    verifiedOkProducts = failedCart.verifiedOkProducts,
                    failedProducts = updatedFailed,
                )
            },
        )
        actions.add(
            text(activity, R.string.action_edit_cart) to {
                showMultiCartPicker(
                    activity = activity,
                    id = id,
                    allOffers = failedCart.allOffers,
                    stage = failedCart.stage,
                    targetRecurringPeriod = failedCart.targetRecurringPeriod,
                    verifiedOkProducts = failedCart.verifiedOkProducts,
                    failedProducts = updatedFailed,
                )
            },
        )
        actions.add(
            text(activity, R.string.action_account) to {
                showAccountPicker(activity, id, emptyList(), FilterMode.FREE_TRIALS, rescanOnSelect = false)
            },
        )
        actions.add(
            text(activity, R.string.action_seq_queue) to {
                launchSequentialQueueFromOffers(
                    activity = activity,
                    id = id,
                    title = text(activity, R.string.action_seq_queue),
                    offers = failedCart.offers,
                )
            },
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.multi_cart_isolate_title))
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                if (isCurrent(id)) actions[which].second.invoke()
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun showSequentialStepFailureDialog(
        id: Int,
        responseCode: Int,
        detail: String,
        failedSeq: PendingSequentialStack,
    ) {
        val codeLabel = billingCodeLabel(responseCode)
        val detailLine = buildString {
            append(codeLabel)
            if (detail.isNotBlank()) append(" ($detail)")
        }
        val item = failedSeq.queue.getOrNull(failedSeq.stepIndex) ?: return
        val offerTag = item.candidate.offerId ?: item.candidate.basePlanId
        val updatedFailed = failedSeq.failedKeys + item.key
        val candidates = failedSeq.queue.map { it.candidate }
        val activeProducts = failedSeq.activeSub?.products?.toSet().orEmpty()
        val nextSameIdx = if (activeProducts.isNotEmpty()) {
            TrialStackPolicy.nextSequentialStepIndex(
                queue = candidates,
                activeProductIds = activeProducts,
                completedKeys = failedSeq.completedKeys,
                failedKeys = updatedFailed,
                afterIndex = failedSeq.stepIndex,
            )
        } else {
            -1
        }
        val nextSkuIndex = if (nextSameIdx >= 0) {
            nextSameIdx
        } else {
            TrialStackPolicy.nextDifferentProductIndex(candidates, failedSeq.stepIndex)
        }
        onUi(id) { activity ->
            val builder = AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.stack_failure_title, codeLabel))
                .setMessage(
                    text(
                        activity,
                        R.string.seq_step_failure_message,
                        accountSummary(activity),
                        billingCountryLabel(),
                        failedSeq.stepIndex + 1,
                        failedSeq.queue.size,
                        item.candidate.productId,
                        offerTag,
                        prorationModeShortLabel(failedSeq.prorationMode),
                        detailLine,
                    ),
                )
            if (nextSkuIndex in failedSeq.queue.indices) {
                val nextRes = if (nextSameIdx >= 0) R.string.action_stack_same_sku else R.string.action_skip_next_sku
                builder.setPositiveButton(text(activity, nextRes, nextSkuIndex + 1, failedSeq.queue.size)) { _, _ ->
                    if (isCurrent(id)) {
                        confirmSequentialQueueStep(
                            activity = activity,
                            id = id,
                            title = failedSeq.title,
                            queue = failedSeq.queue,
                            stepIndex = nextSkuIndex,
                            activeSub = failedSeq.activeSub,
                            prorationMode = if (failedSeq.prorationMode == 0) BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE else failedSeq.prorationMode,
                            completedKeys = failedSeq.completedKeys,
                            failedKeys = updatedFailed,
                        )
                    }
                }
            } else {
                builder.setPositiveButton(text(activity, R.string.action_close), null)
            }
            builder.setNeutralButton(text(activity, R.string.action_back_to_queue)) { _, _ ->
                if (isCurrent(id)) {
                    showSequentialQueueDialog(
                        activity = activity,
                        id = id,
                        title = failedSeq.title,
                        queue = failedSeq.queue,
                        activeRecords = listOfNotNull(failedSeq.activeSub),
                        completedKeys = failedSeq.completedKeys,
                        failedKeys = updatedFailed,
                        onReload = { token ->
                            startSequentialQueueFlow(
                                mode = TrialStackPolicy.SequentialMode.INDIA_SAME_SKU_CHAINS,
                                manualToken = token,
                            )
                        },
                    )
                }
            }
            if (failedSeq.activeSub != null) {
                builder.setNegativeButton(text(activity, R.string.action_change_mode, prorationModeShortLabel(failedSeq.prorationMode))) { _, _ ->
                    if (isCurrent(id)) {
                        showSequentialModePicker(
                            activity = activity,
                            id = id,
                            title = failedSeq.title,
                            queue = failedSeq.queue,
                            stepIndex = failedSeq.stepIndex,
                            activeSub = failedSeq.activeSub,
                            completedKeys = failedSeq.completedKeys,
                            failedKeys = updatedFailed,
                        )
                    }
                }
            } else {
                builder.setNegativeButton(text(activity, R.string.action_account)) { _, _ ->
                    if (isCurrent(id)) {
                        showAccountPicker(activity, id, emptyList(), FilterMode.FREE_TRIALS, rescanOnSelect = false) {
                            startSequentialQueueFlow(mode = TrialStackPolicy.SequentialMode.INDIA_SAME_SKU_CHAINS)
                        }
                    }
                }
            }
            builder.show()
        }
    }

    private fun billingCodeLabel(responseCode: Int): String = when (responseCode) {
        BillingClient.BillingResponseCode.ITEM_UNAVAILABLE -> "ITEM_UNAVAILABLE (4)"
        BillingClient.BillingResponseCode.USER_CANCELED -> "USER_CANCELED (1)"
        BillingClient.BillingResponseCode.DEVELOPER_ERROR -> "DEVELOPER_ERROR (5)"
        BillingClient.BillingResponseCode.BILLING_UNAVAILABLE -> "BILLING_UNAVAILABLE (3)"
        BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> "ITEM_ALREADY_OWNED (7)"
        BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE -> "SERVICE_UNAVAILABLE (2)"
        else -> "CODE $responseCode"
    }

    private fun showUltraBundlePicker(activity: Activity) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        val choices = TrialStackPolicy.ultraBundleProducts
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.ultra_bundle_pick_title))
            .setItems(choices.map { it.first }.toTypedArray()) { _, index ->
                startUltraBundleFlow(choices[index].second)
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun startUltraBundleFlow(ultraProductId: String) {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        toastShort(R.string.status_querying_trial_stack)
        val querySkus = TrialStackPolicy.safeProCandidateSkus + ultraProductId

        connectBilling(
            activity = activity,
            id = currentId,
            autoReconnect = false,
            fetchCountry = true,
            onReady = { billing ->
                querySingleBatchProducts(billing, currentId, querySkus, "ultra_bundle_scan") { outcome ->
                    val products = outcome.products
                    val entries = products.flatMap { product ->
                        product.subscriptionOfferDetails.orEmpty().map { offer ->
                            buildOfferEntry(product, offer)
                        }
                    }
                    val bundle = TrialStackPolicy.selectUltraBundle(toTrialStackCandidates(entries), ultraProductId)
                    onUi(currentId) { currentActivity ->
                        if (bundle == null) {
                            val emptyMessage = buildString {
                                append(
                                    text(
                                        currentActivity,
                                        R.string.ultra_bundle_empty,
                                        ultraProductId,
                                        trialStackAccountSummary(currentActivity),
                                    ),
                                )
                                if (outcome.isIncomplete) {
                                    append("\n\n")
                                    append(text(currentActivity, R.string.error_scan_incomplete, outcome.formatIncompleteBreakdown()))
                                }
                            }
                            AlertDialog.Builder(currentActivity)
                                .setTitle(text(currentActivity, R.string.ultra_bundle_title))
                                .setMessage(emptyMessage)
                                .setPositiveButton(text(currentActivity, R.string.action_account)) { _, _ ->
                                    if (isCurrent(currentId)) {
                                        showAccountPicker(currentActivity, currentId, emptyList(), FilterMode.ALL, rescanOnSelect = false) {
                                            startUltraBundleFlow(ultraProductId)
                                        }
                                    }
                                }
                                .setNegativeButton(text(currentActivity, R.string.action_ok), null)
                                .show()
                        } else {
                            val partialNote = if (outcome.scanState == OfferScanState.PARTIAL) {
                                text(
                                    currentActivity,
                                    R.string.scan_partial_warning,
                                    outcome.unfetchedProducts.size + outcome.failedBatchCount,
                                    outcome.formatIncompleteBreakdown(),
                                )
                            } else {
                                ""
                            }
                            if (bundle.trials.isNotEmpty()) {
                                showUltraBundleTrialPicker(currentActivity, currentId, ultraProductId, bundle, partialNote)
                            } else {
                                confirmUltraBundle(currentActivity, currentId, ultraProductId, bundle, partialNote)
                            }
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun showUltraBundleTrialPicker(
        activity: Activity,
        id: Int,
        ultraProductId: String,
        bundle: UltraBundleSelection,
        partialNote: String = "",
    ) {
        val trials = bundle.trials
        val checked = BooleanArray(trials.size) { true }
        val labels = trials.map { item ->
            val offerHint = item.offerId?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            "${item.productId}$offerHint | ${item.period} [Pro $0]"
        }.toTypedArray()
        val priceText = bundle.ultra.firstPhaseFormattedPrice.ifBlank { "${bundle.ultra.firstPhaseAmountMicros} micros" }
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.ultra_bundle_trials_title, bundle.ultra.productId, priceText))
            .setMultiChoiceItems(labels, checked) { _, index, isChecked ->
                checked[index] = isChecked
            }
            .setPositiveButton(text(activity, R.string.action_continue)) { _, _ ->
                if (!isCurrent(id)) return@setPositiveButton
                val pickedTrials = trials.filterIndexed { index, _ -> checked[index] }
                confirmUltraBundle(activity, id, ultraProductId, bundle.copy(trials = pickedTrials), partialNote)
            }
            .setNeutralButton(text(activity, R.string.action_ultra_only)) { _, _ ->
                if (!isCurrent(id)) return@setNeutralButton
                confirmUltraBundle(activity, id, ultraProductId, bundle.copy(trials = emptyList()), partialNote)
            }
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .show()
    }

    private fun confirmUltraBundle(
        activity: Activity,
        id: Int,
        ultraProductId: String,
        bundle: UltraBundleSelection,
        partialNote: String = "",
    ) {
        val trialLines = if (bundle.trials.isEmpty()) {
            text(activity, R.string.ultra_bundle_no_trials)
        } else {
            bundle.trials.mapIndexed { idx, item ->
                "${idx + 1}. ${item.productId} (${item.offerId ?: item.basePlanId}, ${item.period})"
            }.joinToString("\n")
        }
        val priceText = bundle.ultra.firstPhaseFormattedPrice.ifBlank { "${bundle.ultra.firstPhaseAmountMicros} micros" }
        val message = text(
            activity,
            R.string.ultra_bundle_confirm,
            trialStackAccountSummary(activity),
            bundle.ultra.productId,
            priceText,
            bundle.ultra.period,
            bundle.trials.size,
            trialLines,
        ) + partialNote
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.ultra_bundle_title))
            .setMessage(message)
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .setPositiveButton(text(activity, R.string.action_checkout)) { _, _ ->
                if (!isCurrent(id)) return@setPositiveButton
                refreshAndLaunchUltraBundle(activity, id, ultraProductId, bundle)
            }
            .show()
    }

    private fun refreshAndLaunchUltraBundle(
        activity: Activity,
        id: Int,
        ultraProductId: String,
        reviewed: UltraBundleSelection,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        AccountHint.setAutoInjectionSuppressed(false)
        toastShort(R.string.status_refreshing_offer)
        val querySkus = reviewed.orderedItems.map { it.productId }
        connectBilling(
            activity = activity,
            id = id,
            autoReconnect = false,
            fetchCountry = false,
            onReady = { billing ->
                querySingleBatchProducts(billing, id, querySkus, "ultra_bundle_refresh") { outcome ->
                    if (outcome.failedBatchCount > 0 || outcome.scanState == OfferScanState.UNAVAILABLE) {
                        onUi(id) { currentActivity ->
                            showErrorDialog(
                                id,
                                text(currentActivity, R.string.error_scan_incomplete, outcome.formatIncompleteBreakdown()),
                            )
                        }
                        return@querySingleBatchProducts
                    }
                    val products = outcome.products
                    val freshMap = products.associateBy { it.productId }
                    val entries = products.flatMap { product ->
                        product.subscriptionOfferDetails.orEmpty().map { offer ->
                            buildOfferEntry(product, offer)
                        }
                    }
                    val freshBundle = TrialStackPolicy.selectUltraBundle(toTrialStackCandidates(entries), ultraProductId)
                    onUi(id) { currentActivity ->
                        if (freshBundle == null) {
                            showErrorDialog(id, text(currentActivity, R.string.error_offer_unavailable))
                            return@onUi
                        }
                        if (!TrialStackPolicy.matchesReviewedUltraBundle(reviewed, freshBundle)) {
                            showErrorDialog(id, text(currentActivity, R.string.ultra_bundle_changed))
                            return@onUi
                        }
                        launchUltraBundleCheckout(currentActivity, billing, id, freshMap, freshBundle)
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(id, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun launchUltraBundleCheckout(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        productMap: Map<String, ProductDetails>,
        bundle: UltraBundleSelection,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        if (!billing.isReady) {
            showErrorDialog(id, text(activity, R.string.error_disconnected))
            return
        }
        val items = bundle.orderedItems
        val paramsList = items.mapNotNull { candidate ->
            val product = productMap[candidate.productId] ?: return@mapNotNull null
            BillingFlowParams.ProductDetailsParams.newBuilder()
                .setProductDetails(product)
                .setOfferToken(candidate.offerToken)
                .build()
        }
        if (paramsList.size != items.size) {
            showErrorDialog(id, text(activity, R.string.error_offer_unavailable))
            return
        }
        try {
            val flowParams = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(paramsList)
                .build()
            val traceItems = items.joinToString(",") { "${it.productId}[${it.offerId ?: it.basePlanId}:${it.period}]" }
            recordLaunchTrace(
                flow = "ultra_bundle(${items.size})",
                itemsSummary = traceItems,
                mode = "new",
                currencies = items.map { it.currencyCode },
            )
            executeBillingFlow(
                activity = activity,
                billing = billing,
                id = id,
                skuLabel = "ultra_bundle:${bundle.ultra.productId}+${bundle.trials.size}trials",
                params = flowParams,
                expectedProducts = items.map { it.productId }.toSet(),
            )
        } catch (t: Throwable) {
            awaitingCheckoutCallback = false
            Log.e(TAG, "Ultra bundle launch threw", t)
            showErrorDialog(id, text(activity, R.string.error_checkout_exception, t.javaClass.simpleName))
        }
    }

    private fun recordLaunchTrace(
        flow: String,
        itemsSummary: String,
        mode: String,
        currencies: Collection<String> = emptyList(),
    ) {
        val injected = AccountHint.resolveInjectionAccount()?.let(AccountHint::mask) ?: "none(play-default)"
        val currencyTag = currencies.mapNotNull { it.trim().uppercase().takeIf(String::isNotEmpty) }.distinct().joinToString(",")
        val regionSuffix = buildString {
            val country = cachedCountryCode ?: HookDiagnostics.currentBillingCountry()
            if (!country.isNullOrBlank()) append(" | country=$country")
            if (currencyTag.isNotEmpty()) append(" | currency=$currencyTag")
        }
        val trace = "$flow | mode=$mode | accountInject=$injected$regionSuffix | items=$itemsSummary"
        HookDiagnostics.recordLastLaunchTrace(trace)
        Log.i(TAG, "Launching Play Billing: $trace")
    }

    private fun showPlanAMenu() {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        syncObservedAccount(activity)
        val state = planAStore.load(AccountHint.effectiveAccount)
        val stageText = state.lastStage.ifBlank { "-" }
        val linesText = state.products.joinToString(", ").ifBlank { "-" }
        val entries = arrayOf(
            text(activity, R.string.plan_a_stage_initial),
            text(activity, R.string.plan_a_stage_add_ultra),
            text(activity, R.string.plan_a_stage_upgrade_prorated),
            text(activity, R.string.plan_a_stage_strip_base),
            text(activity, R.string.plan_a_verify),
            text(activity, R.string.plan_a_reset),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.plan_a_title))
            .setMessage(text(activity, R.string.plan_a_state_summary, accountSummary(activity), stageText, linesText))
            .setItems(entries) { _, index ->
                when (index) {
                    0 -> startPlanAStage(PlanAPolicy.STAGE_INITIAL)

                    1 -> startPlanAStage(PlanAPolicy.STAGE_ADD_ULTRA)

                    2 -> startPlanAStage(PlanAPolicy.STAGE_UPGRADE_PRORATED)

                    3 -> startPlanAStage(PlanAPolicy.STAGE_STRIP_BASE)

                    4 -> verifyPlanAActiveState()

                    5 -> {
                        planAStore.reset()
                        toastShort(R.string.plan_a_reset_done)
                    }
                }
            }
            .setNegativeButton(text(activity, R.string.action_close), null)
            .show()
    }

    private fun startPlanAStage(stage: String) {
        if (closed) return
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AccountHint.load(activity.applicationContext)
        AccountHint.setAutoInjectionSuppressed(false)
        val state = planAStore.load(AccountHint.effectiveAccount)
        try {
            PlanAPolicy.validateStage(stage, state)
        } catch (_: PlanAException) {
            showErrorDialog(requestId, text(activity, R.string.plan_a_error_state))
            return
        }

        val currentId = startNewRequest()
        toastShort(R.string.status_querying_trial_stack)
        connectBilling(
            activity = activity,
            id = currentId,
            onReady = { billing ->
                val proceedQuery = {
                    querySingleBatchProducts(billing, currentId, PlanAPolicy.productsForStage(stage), "planA:$stage") { outcome ->
                        if (outcome.scanState == OfferScanState.UNAVAILABLE) {
                            showErrorDialog(
                                currentId,
                                text(activity, R.string.error_scan_incomplete, outcome.formatIncompleteBreakdown()),
                            )
                            return@querySingleBatchProducts
                        }
                        val products = outcome.products
                        val productMap = products.associateBy { it.productId }
                        val snapshots = buildList {
                            for (product in products) {
                                for (offer in product.subscriptionOfferDetails.orEmpty()) {
                                    val entry = buildOfferEntry(product, offer)
                                    add(PlanAOfferSnapshot(product.productId, offer.offerToken, entry.phases))
                                }
                            }
                        }
                        val spec = try {
                            PlanAPolicy.buildCheckoutSpec(stage, snapshots, state)
                        } catch (err: PlanAException) {
                            val baseMsg = if (err.reason == PlanAException.Reason.MISSING_OFFER) {
                                text(activity, R.string.plan_a_error_offer)
                            } else {
                                text(activity, R.string.plan_a_error_state)
                            }
                            val extra = if (err.reason == PlanAException.Reason.MISSING_OFFER && outcome.isIncomplete) {
                                " (${outcome.formatIncompleteBreakdown()})"
                            } else {
                                ""
                            }
                            showErrorDialog(currentId, baseMsg + extra)
                            return@querySingleBatchProducts
                        }
                        onUi(currentId) { currentActivity ->
                            confirmPlanACheckout(currentActivity, billing, currentId, productMap, spec)
                        }
                    }
                }
                if (stage == PlanAPolicy.STAGE_INITIAL || stage == PlanAPolicy.STAGE_STRIP_BASE) {
                    queryGoogleOneRecords(billing, currentId) { ok, records ->
                        if (!isCurrent(currentId)) return@queryGoogleOneRecords
                        if (ok && stage == PlanAPolicy.STAGE_INITIAL && PlanAPolicy.hasActiveSubscription(records)) {
                            val adopted = PlanAPolicy.adoptActiveStage(records)
                            if (adopted != null) {
                                planAStore.save(AccountHint.effectiveAccount, adopted.second, emptyMap(), adopted.first)
                                showErrorDialog(
                                    currentId,
                                    text(
                                        activity,
                                        R.string.plan_a_adopted,
                                        adopted.first,
                                        adopted.second.products.joinToString(", "),
                                    ),
                                )
                            } else {
                                val existingSummary = records.joinToString("\n") { "- ${formatRecordLabel(it)}" }
                                showErrorDialog(currentId, text(activity, R.string.plan_a_requires_clean, existingSummary))
                            }
                            return@queryGoogleOneRecords
                        }
                        if (ok && stage == PlanAPolicy.STAGE_STRIP_BASE) {
                            val alreadyStripped = records.firstOrNull { PlanAPolicy.isStripCompleted(it) }
                            if (alreadyStripped != null) {
                                planAStore.save(AccountHint.effectiveAccount, alreadyStripped, emptyMap(), PlanAPolicy.STAGE_STRIP_BASE)
                                showErrorDialog(
                                    currentId,
                                    text(
                                        activity,
                                        R.string.plan_a_strip_already_done,
                                        alreadyStripped.products.firstOrNull().orEmpty().ifBlank { PlanAPolicy.ULTRA_SKU },
                                    ),
                                )
                                return@queryGoogleOneRecords
                            }
                        }
                        proceedQuery()
                    }
                } else {
                    proceedQuery()
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun confirmPlanACheckout(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        productMap: Map<String, ProductDetails>,
        spec: PlanACheckoutSpec,
    ) {
        val itemSummary = spec.items.mapIndexed { index, item ->
            val desc = when {
                item.keep -> "keep existing"

                item.replaceFrom != null && item.replacementMode == PlanAPolicy.MODE_CHARGE_PRORATED_PRICE ->
                    "replace ${item.replaceFrom} (charge prorated price)"

                item.replaceFrom != null -> "replace ${item.replaceFrom} (without proration)"

                else -> "new regular line"
            }
            "${index + 1}. ${item.productId} ($desc)"
        }.joinToString("\n")
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.plan_a_confirm_title))
            .setMessage(text(activity, R.string.plan_a_confirm_message, accountSummary(activity), spec.stage, itemSummary))
            .setNegativeButton(text(activity, R.string.action_cancel), null)
            .setPositiveButton(text(activity, R.string.action_checkout)) { _, _ ->
                if (isCurrent(id)) launchPlanAFlow(activity, billing, id, productMap, spec)
            }
            .show()
    }

    private fun launchPlanAFlow(
        activity: Activity,
        billing: BillingClient,
        id: Int,
        productMap: Map<String, ProductDetails>,
        spec: PlanACheckoutSpec,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        if (!billing.isReady) {
            showErrorDialog(id, text(activity, R.string.error_disconnected))
            return
        }
        val paramsList = spec.items.mapNotNull { item ->
            val product = productMap[item.productId] ?: return@mapNotNull null
            val itemBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
                .setProductDetails(product)
            if (item.keep) {
                val replacement = BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.newBuilder()
                    .setOldProductId(item.productId)
                    .setReplacementMode(
                        BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.ReplacementMode.KEEP_EXISTING,
                    )
                    .build()
                itemBuilder.setSubscriptionProductReplacementParams(replacement)
            } else {
                itemBuilder.setOfferToken(item.offerToken)
                if (item.replaceFrom != null) {
                    val replacement = BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.newBuilder()
                        .setOldProductId(item.replaceFrom)
                        .setReplacementMode(item.replacementMode)
                        .build()
                    itemBuilder.setSubscriptionProductReplacementParams(replacement)
                }
            }
            itemBuilder.build()
        }
        if (paramsList.size != spec.items.size) {
            showErrorDialog(id, text(activity, R.string.plan_a_error_offer))
            return
        }
        try {
            val flowBuilder = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(paramsList)
            if (spec.oldToken.isNotBlank()) {
                val updateParams = BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                    .setOldPurchaseToken(spec.oldToken)
                    .build()
                flowBuilder.setSubscriptionUpdateParams(updateParams)
            }
            pendingPlanASpec = spec
            val traceItems = spec.items.joinToString(",") { item ->
                when {
                    item.keep -> "${item.productId}[keep]"
                    item.replaceFrom != null -> "${item.productId}[replace:${item.replaceFrom}]"
                    else -> "${item.productId}[new]"
                }
            }
            recordLaunchTrace(
                flow = "planA:${spec.stage}",
                itemsSummary = traceItems,
                mode = if (spec.oldToken.isNotBlank()) "update(oldTokenLen=${spec.oldToken.length})" else "new",
            )
            executeBillingFlow(
                activity = activity,
                billing = billing,
                id = id,
                skuLabel = "planA:${spec.stage}",
                params = flowBuilder.build(),
                expectedProducts = spec.expectedProducts,
                baselineTokens = spec.oldToken.takeIf { it.isNotBlank() }?.let(::setOf).orEmpty(),
            )
        } catch (t: Throwable) {
            pendingPlanASpec = null
            awaitingCheckoutCallback = false
            Log.e(TAG, "Plan A launch threw", t)
            showErrorDialog(id, text(activity, R.string.error_checkout_exception, t.javaClass.simpleName))
        }
    }

    private fun verifyPlanAActiveState() {
        if (closed) return
        val activity = activityRef.get() ?: return
        AccountHint.load(activity.applicationContext)
        AccountHint.setAutoInjectionSuppressed(false)
        val currentId = startNewRequest()
        val state = planAStore.load(AccountHint.effectiveAccount)
        val targetStage = when (state.lastStage) {
            PlanAPolicy.STAGE_INITIAL -> PlanAPolicy.STAGE_ADD_ULTRA
            PlanAPolicy.STAGE_ADD_ULTRA -> PlanAPolicy.STAGE_STRIP_BASE
            else -> PlanAPolicy.STAGE_INITIAL
        }
        toastShort(R.string.status_rechecking)
        connectBilling(
            activity = activity,
            id = currentId,
            onReady = { billing ->
                queryGoogleOneRecords(billing, currentId) { ok, records ->
                    if (!ok || !isCurrent(currentId)) return@queryGoogleOneRecords
                    val match = PlanAPolicy.selectCompletedPurchase(targetStage, records, state.latestToken)
                    if (match != null) {
                        planAStore.save(AccountHint.effectiveAccount, match, emptyMap(), targetStage)
                        toastLong(R.string.plan_a_verified, targetStage)
                    } else {
                        val adopted = PlanAPolicy.adoptActiveStage(records)
                        if (adopted != null) {
                            planAStore.save(AccountHint.effectiveAccount, adopted.second, emptyMap(), adopted.first)
                            toastLong(R.string.plan_a_adopted, adopted.first, adopted.second.products.joinToString(", "))
                        } else {
                            toastLong(R.string.plan_a_not_verified, targetStage)
                        }
                    }
                }
            },
            onConnectFailed = { code, message ->
                showErrorDialog(currentId, text(activity, R.string.error_connect_failed, code, message))
            },
        )
    }

    private fun showProgressDialog(
        activity: Activity,
        id: Int,
        message: String,
        onStop: () -> Unit,
    ) {
        dismissProgressDialog()
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        progressDialog = AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.progress_title))
            .setMessage(message)
            .setNegativeButton(text(activity, R.string.action_stop)) { _, _ ->
                onStop()
            }
            .setOnCancelListener {
                onStop()
            }
            .show()
    }

    private fun dismissProgressDialog() {
        runCatching { progressDialog?.dismiss() }
        progressDialog = null
    }

    private fun cancelCurrentScan(id: Int) {
        if (!isCurrent(id)) return
        requestId += 1
        dismissProgressDialog()
        client?.endConnection()
        client = null
        toastShort(R.string.status_scan_stopped)
    }

    private fun showErrorDialog(id: Int, message: String) {
        Log.w(TAG, message)
        onUi(id) { activity ->
            dismissProgressDialog()
            AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.dialog_error_title))
                .setMessage(message)
                .setPositiveButton(text(activity, R.string.action_account)) { _, _ ->
                    if (isCurrent(id)) showAccountPicker(activity, id, emptyList(), FilterMode.ALL, rescanOnSelect = true)
                }
                .setNeutralButton(text(activity, R.string.action_diagnostics)) { _, _ ->
                    showDiagnostics()
                }
                .setNegativeButton(text(activity, R.string.action_ok), null)
                .show()
        }
    }

    private fun startNewRequest(): Int {
        requestId += 1
        awaitingCheckoutCallback = false
        pendingPlanASpec = null
        pendingTrialStack = null
        pendingMultiCart = null
        pendingSequentialStack = null
        pendingEligibilityProbe = null
        lastTrialStackPartialNote = null
        dismissProgressDialog()
        dismissCheckoutStatusDialog()
        return requestId
    }

    private fun formatOfferSummary(activity: Activity, offer: OfferEntry): String = buildString {
        append(text(activity, R.string.detail_account, accountSummary(activity)))
        append(text(activity, R.string.detail_category, categoryLabel(activity, offer)))
        append(text(activity, R.string.detail_kind, kindLabel(activity, offer)))
        append(text(activity, R.string.detail_server_gate, gateLabel(activity, offer.gate)))
        append(text(activity, R.string.detail_product, offer.product.productId))
        if (offer.product.title.isNotBlank()) {
            append(text(activity, R.string.detail_title, offer.product.title))
        }
        val offerId = offer.details.offerId ?: text(activity, R.string.detail_no_offer_id)
        append(text(activity, R.string.detail_offer_id, offerId))
        append(text(activity, R.string.detail_base_plan, offer.details.basePlanId))
        if (offer.currencyCode.isNotEmpty()) {
            append(text(activity, R.string.detail_currency, offer.currencyCode))
        }
        if (offer.details.offerTags.isNotEmpty()) {
            append(text(activity, R.string.detail_tags, offer.details.offerTags.joinToString(", ")))
        }
        if (offer.rawMeta.hasInstallmentPlan) {
            append(
                text(
                    activity,
                    R.string.detail_installment,
                    offer.rawMeta.commitmentPayments,
                    offer.rawMeta.subsequentCommitmentPayments,
                ),
            )
        }
        val docId = offer.rawMeta.serializedDocId
        if (!docId.isNullOrBlank()) {
            append(text(activity, R.string.detail_doc_id, docId))
        }
        append(text(activity, R.string.detail_phases_header))
        append(formatPhases(activity, offer.phases))
    }

    private fun categoryLabel(activity: Activity, offer: OfferEntry): String = when (offer.ultraTier) {
        UltraTier.ULTRA_20X_30TB -> text(activity, R.string.category_ultra_20x)

        UltraTier.ULTRA_5X_20TB -> text(activity, R.string.category_ultra_5x)

        UltraTier.ULTRA_GENERIC -> text(activity, R.string.category_ultra)

        UltraTier.NONE -> when (offer.category) {
            SkuCategory.ULTRA -> text(activity, R.string.category_ultra)
            SkuCategory.AI_PRO_PLUS -> text(activity, R.string.category_ai_pro)
            SkuCategory.STORAGE -> text(activity, R.string.category_storage)
            SkuCategory.ADDON -> text(activity, R.string.category_addon)
            SkuCategory.DYNAMIC -> text(activity, R.string.category_dynamic)
        }
    }

    private fun kindLabel(activity: Activity, offer: OfferEntry): String = when (offer.kind) {
        OfferKind.FREE_TRIAL -> if (offer.isEft) text(activity, R.string.kind_free_eft) else text(activity, R.string.kind_free_trial)
        OfferKind.INTRO_PROMO -> text(activity, R.string.kind_intro_promo, offer.discountPct)
        OfferKind.BASE_PLAN -> text(activity, R.string.kind_base_plan)
    }

    private fun gateLabel(activity: Activity, gate: OfferGate): String = when (gate) {
        OfferGate.EFT_PROMO -> text(activity, R.string.gate_eft)
        OfferGate.STUDENT -> text(activity, R.string.gate_student)
        OfferGate.PROMO_TIER_5TB -> text(activity, R.string.gate_promo_5tb)
        OfferGate.STANDARD -> text(activity, R.string.gate_standard)
    }

    private fun formatPhases(activity: Activity, phases: List<OfferPhase>): String {
        if (phases.isEmpty()) return text(activity, R.string.detail_phases_empty)
        return phases.mapIndexed { index, phase ->
            val price = if (phase.amountMicros == 0L) {
                text(activity, R.string.price_free)
            } else {
                phase.formattedPrice
            }
            val cadence = when {
                phase.recurrenceMode == OfferPhase.RECURRENCE_INFINITE || phase.billingCycles == 0 -> text(activity, R.string.phase_ongoing)
                phase.recurrenceMode == OfferPhase.RECURRENCE_NON_RECURRING && phase.billingCycles <= 1 -> text(activity, R.string.phase_once)
                else -> text(activity, R.string.phase_cycles, phase.billingCycles)
            }
            text(activity, R.string.phase_line, index + 1, price, phase.billingPeriod, cadence)
        }.joinToString("\n")
    }

    private fun copyToClipboard(activity: Activity, content: String) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("OnePeek", content))
        toastShort(R.string.status_copied)
    }

    private fun isCurrent(id: Int): Boolean = !closed && id == requestId

    private fun onUi(id: Int, block: (Activity) -> Unit) {
        val activity = activityRef.get() ?: return
        activity.runOnUiThread {
            if (isCurrent(id) && !activity.isFinishing && !activity.isDestroyed) {
                try {
                    block(activity)
                } catch (t: Throwable) {
                    Log.e(TAG, "UI action failed", t)
                }
            }
        }
    }

    private fun text(activity: Activity, resId: Int, vararg args: Any): String = ModuleResources.text(activity, resId, *args)

    private fun toastShort(resId: Int, vararg args: Any) {
        val activity = activityRef.get() ?: return
        activity.runOnUiThread {
            if (!closed && !activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, text(activity, resId, *args), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toastLong(resId: Int, vararg args: Any) {
        val activity = activityRef.get() ?: return
        activity.runOnUiThread {
            if (!closed && !activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, text(activity, resId, *args), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun toRecord(purchase: Purchase): SubscriptionRecord = SubscriptionRecord(
        orderId = purchase.orderId.orEmpty(),
        packageName = purchase.packageName,
        products = purchase.products.toList(),
        purchaseToken = purchase.purchaseToken,
        purchaseState = purchase.purchaseState,
        isAutoRenewing = purchase.isAutoRenewing,
        isAcknowledged = purchase.isAcknowledged,
        purchaseTime = purchase.purchaseTime,
    )

    private fun formatRecordBlock(record: SubscriptionRecord): String = buildString {
        val suspendedNote = if (record.purchaseToken in suspendedTokens) " | Suspended" else ""
        val state = when {
            record.isPurchased -> "Purchased"
            record.isPending -> "Pending"
            else -> "Unspecified"
        }
        val renew = if (record.isAutoRenewing) "Auto-renewing" else "Canceled / not renewing"
        val ack = if (record.isAcknowledged) "Acknowledged by server" else "Pending Google One server check"
        append("- ${record.products.joinToString(", ")}\n")
        if (record.products.size > 1) {
            append("  Base item: ${record.products.first()}\n")
        }
        if (record.orderId.isNotBlank()) {
            append("  Order: ${record.orderId}\n")
        }
        append("  $state$suspendedNote | $renew\n")
        append("  $ack")
        if (record.purchaseTime > 0L) {
            append("\n  Purchased: ${formatTimestamp(record.purchaseTime)}")
        }
    }

    private fun formatRecordLabel(record: SubscriptionRecord): String {
        val skus = record.products.joinToString(", ").ifBlank { "Google One" }
        val status = when {
            record.isPending -> "Pending"
            record.isAutoRenewing -> "Auto-renewing"
            else -> "Not renewing"
        }
        return if (record.orderId.isNotBlank()) "$skus (${record.orderId}, $status)" else "$skus ($status)"
    }

    private fun formatTimestamp(millis: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))

    private fun openPlaySubscriptions(activity: Activity) {
        openExternalUrl(activity, PLAY_SUBSCRIPTIONS_URL)
    }

    private fun openPaymentsActivity(activity: Activity) {
        openExternalUrl(activity, PAYMENTS_ACTIVITY_URL)
    }

    private fun openPaymentsSettings(activity: Activity) {
        openExternalUrl(activity, PAYMENTS_SETTINGS_URL)
    }

    private fun openAccountSecurity(activity: Activity) {
        openExternalUrl(activity, ACCOUNT_SECURITY_URL)
    }

    private fun openExternalUrl(activity: Activity, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            activity.startActivity(intent)
        }.onFailure {
            Log.w(TAG, "Unable to open $url", it)
        }
    }

    private fun handleCheckoutCallback(
        id: Int,
        responseCode: Int,
        subResponseCode: Int = BillingClient.OnPurchasesUpdatedSubResponseCode.NO_APPLICABLE_SUB_RESPONSE_CODE,
        callbackPurchases: List<Purchase> = emptyList(),
        debugMessage: String = "",
    ) {
        if (!isCurrent(id) || !awaitingCheckoutCallback) return
        awaitingCheckoutCallback = false
        val sku = lastLaunchedSku.orEmpty().ifBlank { "Google One" }
        toastShort(R.string.status_purchase_callback, responseCode)
        if (responseCode != BillingClient.BillingResponseCode.OK) {
            val subSuffix = when (subResponseCode) {
                BillingClient.OnPurchasesUpdatedSubResponseCode.USER_INELIGIBLE -> ", sub=user_ineligible"
                BillingClient.OnPurchasesUpdatedSubResponseCode.PAYMENT_DECLINED_DUE_TO_INSUFFICIENT_FUNDS -> ", sub=insufficient_funds"
                else -> ""
            }
            val detail = listOf(subSuffix.removePrefix(", "), debugMessage.trim())
                .filter { it.isNotEmpty() }
                .joinToString("; ")
            val failedStack = pendingTrialStack
            pendingTrialStack = null
            val failedCart = pendingMultiCart
            pendingMultiCart = null
            val failedSeq = pendingSequentialStack
            pendingSequentialStack = null
            val failedProbe = pendingEligibilityProbe
            pendingEligibilityProbe = null
            val msgSuffix = debugMessage.trim().take(120).takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
            HookDiagnostics.recordLastCheckout("$sku: code=$responseCode$subSuffix$msgSuffix")
            when {
                failedProbe != null -> handleEligibilityProbeResult(id, responseCode, detail, failedProbe)
                failedStack != null -> showTrialStackFailureDialog(id, responseCode, detail, failedStack)
                failedCart != null -> showMultiCartFailureDialog(id, responseCode, detail, failedCart)
                failedSeq != null -> showSequentialStepFailureDialog(id, responseCode, detail, failedSeq)
                responseCode != BillingClient.BillingResponseCode.USER_CANCELED -> showSingleCheckoutFailureDialog(id, sku, responseCode, detail)
            }
            return
        }
        pendingTrialStack = null
        pendingMultiCart = null
        pendingEligibilityProbe = null
        val completedSeq = pendingSequentialStack
        pendingSequentialStack = null
        requestAccountStateSync()
        val expectedProducts = lastLaunchedProducts
        val baselineTokens = lastBaselineTokens
        val googleOneRecords = callbackPurchases.map(::toRecord)
            .filter { it.packageName == SubscriptionPolicy.GOOGLE_ONE_PACKAGE }
        googleOneRecords.forEach { SubscriptionPolicy.recordObservedPurchase(it) }
        val nextSeqState = completedSeq?.let { seq ->
            val currentItem = seq.queue.getOrNull(seq.stepIndex)
            val updatedCompleted = if (currentItem != null) seq.completedKeys + currentItem.key else seq.completedKeys
            val freshReplaceable = SubscriptionPolicy.findReplaceable(googleOneRecords).firstOrNull()
                ?: seq.activeSub
            val activeProducts = buildSet {
                googleOneRecords.filter { it.isPurchased }.forEach { addAll(it.products) }
                if (isEmpty()) {
                    currentItem?.candidate?.productId
                        ?.takeIf { TrialStackPolicy.tierFamilyOf(it) != TrialTierFamily.ADDON }
                        ?.let(::add)
                    seq.activeSub?.products?.let(::addAll)
                }
            }
            val nextIdx = TrialStackPolicy.nextSequentialStepIndex(
                queue = seq.queue.map { it.candidate },
                activeProductIds = activeProducts,
                completedKeys = updatedCompleted,
                failedKeys = seq.failedKeys,
                afterIndex = seq.stepIndex,
            )
            if (nextIdx in seq.queue.indices) {
                seq.copy(
                    stepIndex = nextIdx,
                    activeSub = freshReplaceable,
                    completedKeys = updatedCompleted,
                )
            } else {
                null
            }
        }
        if (googleOneRecords.isNotEmpty()) {
            val matchedInitial = SubscriptionPolicy.findCheckoutRecords(googleOneRecords, expectedProducts, baselineTokens)
            recordCheckoutOutcome(sku, googleOneRecords)
            showCheckoutStatusDialog(id, sku, googleOneRecords, expectedProducts, baselineTokens, nextSeqState)
            scheduleCheckoutWatch(id, sku, matchedInitial.size, expectedProducts, baselineTokens)
            return
        }
        val activeClient = client
        if (activeClient != null && activeClient.isReady) {
            queryGoogleOneRecords(activeClient, id) { _, records ->
                val resolvedNext = nextSeqState?.let { seq ->
                    val fresh = SubscriptionPolicy.findReplaceable(records).firstOrNull()
                    val activeProducts = records.filter { it.isPurchased }.flatMap { it.products }.toSet()
                        .ifEmpty { seq.activeSub?.products?.toSet().orEmpty() }
                    val recheckedIdx = if (activeProducts.isNotEmpty()) {
                        TrialStackPolicy.nextSequentialStepIndex(
                            queue = seq.queue.map { it.candidate },
                            activeProductIds = activeProducts,
                            completedKeys = seq.completedKeys,
                            failedKeys = seq.failedKeys,
                            afterIndex = -1,
                        )
                    } else {
                        seq.stepIndex
                    }
                    if (recheckedIdx in seq.queue.indices) {
                        seq.copy(
                            stepIndex = recheckedIdx,
                            activeSub = fresh ?: seq.activeSub,
                        )
                    } else {
                        null
                    }
                }
                val matchedInitial = SubscriptionPolicy.findCheckoutRecords(records, expectedProducts, baselineTokens)
                recordCheckoutOutcome(sku, records)
                showCheckoutStatusDialog(id, sku, records, expectedProducts, baselineTokens, resolvedNext)
                scheduleCheckoutWatch(id, sku, matchedInitial.size, expectedProducts, baselineTokens)
            }
        } else {
            recordCheckoutOutcome(sku, emptyList())
            showCheckoutStatusDialog(id, sku, emptyList(), expectedProducts, baselineTokens, nextSeqState)
            scheduleCheckoutWatch(id, sku, 0, expectedProducts, baselineTokens)
        }
    }

    private fun showSingleCheckoutFailureDialog(
        id: Int,
        sku: String,
        responseCode: Int,
        detail: String,
    ) {
        val codeLabel = when (responseCode) {
            BillingClient.BillingResponseCode.ITEM_UNAVAILABLE -> "ITEM_UNAVAILABLE (4)"
            BillingClient.BillingResponseCode.DEVELOPER_ERROR -> "DEVELOPER_ERROR (5)"
            BillingClient.BillingResponseCode.BILLING_UNAVAILABLE -> "BILLING_UNAVAILABLE (3)"
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> "ITEM_ALREADY_OWNED (7)"
            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE -> "SERVICE_UNAVAILABLE (2)"
            else -> "CODE $responseCode"
        }
        val injectedHint = AccountHint.lastInjectedAccount?.let(AccountHint::mask) ?: "none (Play Store active)"
        val detailLine = buildString {
            append(codeLabel)
            if (detail.isNotBlank()) append(" ($detail)")
            append(" | accountName=$injectedHint")
        }
        val isEligibilityBlock = responseCode == BillingClient.BillingResponseCode.BILLING_UNAVAILABLE ||
            responseCode == BillingClient.BillingResponseCode.ITEM_UNAVAILABLE ||
            responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED ||
            "user_ineligible" in detail.lowercase()
        onUi(id) { activity ->
            val baseMessage = text(
                activity,
                R.string.checkout_single_failure_message,
                sku,
                accountSummary(activity),
                billingCountryLabel(),
                detailLine,
            )
            val fullMessage = if (isEligibilityBlock) {
                baseMessage + text(activity, R.string.checkout_ineligible_hint)
            } else {
                baseMessage
            }
            AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.stack_failure_title, codeLabel))
                .setMessage(fullMessage)
                .setPositiveButton(text(activity, R.string.action_india_scan)) { _, _ ->
                    if (isCurrent(id)) scanSkus(SkuCatalog.indiaScanSkus(), text(activity, R.string.scan_label_india), FilterMode.FREE_TRIALS)
                }
                .setNeutralButton(text(activity, R.string.action_oem_pools)) { _, _ ->
                    if (isCurrent(id)) {
                        val oemSkus = SkuDiscovery.candidates(SkuDiscovery.Family.AI_PRO_OEM_POOLS, SkuCatalog.allSkus())
                        scanSkus(oemSkus, text(activity, R.string.scan_label_discovery), FilterMode.FREE_TRIALS)
                    }
                }
                .setNegativeButton(text(activity, R.string.action_account)) { _, _ ->
                    if (isCurrent(id)) {
                        showAccountPicker(activity, id, emptyList(), FilterMode.ALL, rescanOnSelect = false)
                    }
                }
                .show()
        }
    }

    private fun scheduleCheckoutWatch(
        id: Int,
        sku: String,
        initialActiveCount: Int,
        expectedProducts: Set<String>,
        baselineTokens: Set<String>,
    ) {
        val sawActive = AtomicBoolean(initialActiveCount > 0)
        for (delayMs in CHECKOUT_WATCH_DELAYS_MS) {
            uiHandler.postDelayed(
                {
                    if (!isCurrent(id)) return@postDelayed
                    val activity = activityRef.get() ?: return@postDelayed
                    if (activity.isFinishing || activity.isDestroyed) return@postDelayed
                    val billing = client
                    if (billing == null || !billing.isReady) return@postDelayed
                    queryGoogleOneRecords(billing, id) { ok, records ->
                        if (!ok || !isCurrent(id)) return@queryGoogleOneRecords
                        val matching = SubscriptionPolicy.findCheckoutRecords(records, expectedProducts, baselineTokens)
                        if (matching.isNotEmpty()) {
                            sawActive.set(true)
                            recordCheckoutOutcome(sku, records)
                        } else if (sawActive.get()) {
                            HookDiagnostics.recordLastCheckout("$sku: revoked_server_side after ${delayMs / 1000}s")
                            toastLong(R.string.status_checkout_revoked, sku)
                        } else {
                            recordCheckoutOutcome(sku, records)
                        }
                        checkoutStatusDialog?.takeIf { it.isShowing }?.setMessage(
                            formatCheckoutStatusMessage(activity, sku, records, expectedProducts, baselineTokens),
                        )
                    }
                },
                delayMs,
            )
        }
    }

    private fun formatCheckoutStatusMessage(
        activity: Activity,
        sku: String,
        records: List<SubscriptionRecord>,
        expectedProducts: Set<String>,
        baselineTokens: Set<String>,
    ): String {
        val matching = SubscriptionPolicy.findCheckoutRecords(records, expectedProducts, baselineTokens)
        return if (matching.isNotEmpty()) {
            val block = matching.joinToString("\n\n", transform = ::formatRecordBlock)
            text(activity, R.string.checkout_status_active, accountSummary(activity), sku, block)
        } else {
            text(activity, R.string.checkout_status_missing, accountSummary(activity), sku)
        }
    }

    private fun dismissCheckoutStatusDialog() {
        runCatching { checkoutStatusDialog?.dismiss() }
        checkoutStatusDialog = null
    }

    private fun recordCheckoutOutcome(sku: String, records: List<SubscriptionRecord>) {
        val ackCount = records.count { it.isAcknowledged }
        val orderHint = records.firstOrNull { it.orderId.isNotBlank() }?.orderId?.let { ", order=$it" }.orEmpty()
        HookDiagnostics.recordLastCheckout("$sku: code=0 (active=${records.size}, ack=$ackCount$orderHint)")
        val spec = pendingPlanASpec ?: return
        val state = planAStore.load(AccountHint.effectiveAccount)
        val match = PlanAPolicy.selectCompletedPurchase(spec.stage, records, state.latestToken) ?: return
        val offerTokens = spec.items.associate { it.productId to it.offerToken }
        planAStore.save(AccountHint.effectiveAccount, match, offerTokens, spec.stage)
        pendingPlanASpec = null
    }

    private fun showCheckoutStatusDialog(
        id: Int,
        sku: String,
        records: List<SubscriptionRecord>,
        expectedProducts: Set<String>,
        baselineTokens: Set<String>,
        nextSequential: PendingSequentialStack? = null,
    ) {
        onUi(id) { activity ->
            dismissCheckoutStatusDialog()
            val message = formatCheckoutStatusMessage(activity, sku, records, expectedProducts, baselineTokens)
            val builder = AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.dialog_checkout_status_title))
                .setMessage(message)
            if (nextSequential != null && nextSequential.stepIndex < nextSequential.queue.size) {
                builder
                    .setPositiveButton(text(activity, R.string.action_next_seq_step, nextSequential.stepIndex + 1, nextSequential.queue.size)) { _, _ ->
                        if (isCurrent(id)) {
                            advanceSequentialStep(activity, id, nextSequential)
                        }
                    }
                    .setNeutralButton(text(activity, R.string.action_recheck)) { _, _ ->
                        if (isCurrent(id)) recheckCheckoutStatus(activity, id, sku, expectedProducts, baselineTokens, nextSequential)
                    }
                    .setNegativeButton(text(activity, R.string.action_close), null)
            } else {
                builder
                    .setPositiveButton(text(activity, R.string.action_recheck)) { _, _ ->
                        if (isCurrent(id)) recheckCheckoutStatus(activity, id, sku, expectedProducts, baselineTokens)
                    }
                    .setNeutralButton(text(activity, R.string.action_payments_activity)) { _, _ ->
                        openPaymentsActivity(activity)
                    }
                    .setNegativeButton(text(activity, R.string.action_close), null)
            }
            checkoutStatusDialog = builder
                .setOnDismissListener {
                    checkoutStatusDialog = null
                }
                .show()
        }
    }

    private fun advanceSequentialStep(
        activity: Activity,
        id: Int,
        nextSequential: PendingSequentialStack,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        val targetItem = nextSequential.queue.getOrNull(nextSequential.stepIndex) ?: return
        val isAddon = TrialStackPolicy.tierFamilyOf(targetItem.candidate.productId) == TrialTierFamily.ADDON
        toastShort(R.string.status_rechecking)
        withReadyBilling(activity, id) { billing ->
            queryGoogleOneRecords(billing, id) { _, records ->
                val replaceable = SubscriptionPolicy.findReplaceable(records).firstOrNull()
                val unacked = records.firstOrNull { it.isPurchased && !it.isAcknowledged && it.purchaseToken.isNotBlank() }
                onUi(id) { currentActivity ->
                    if (!isAddon && replaceable == null && unacked != null) {
                        val subLabel = unacked.products.firstOrNull().orEmpty().ifBlank { "Google One" }
                        AlertDialog.Builder(currentActivity)
                            .setTitle(text(currentActivity, R.string.seq_ack_wait_title))
                            .setMessage(text(currentActivity, R.string.seq_ack_wait_message, subLabel))
                            .setPositiveButton(text(currentActivity, R.string.action_recheck_continue)) { _, _ ->
                                if (isCurrent(id)) advanceSequentialStep(currentActivity, id, nextSequential)
                            }
                            .setNeutralButton(text(currentActivity, R.string.action_try_mode5_anyway)) { _, _ ->
                                if (isCurrent(id)) {
                                    confirmSequentialQueueStep(
                                        activity = currentActivity,
                                        id = id,
                                        title = nextSequential.title,
                                        queue = nextSequential.queue,
                                        stepIndex = nextSequential.stepIndex,
                                        activeSub = unacked,
                                        prorationMode = BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE,
                                        completedKeys = nextSequential.completedKeys,
                                        failedKeys = nextSequential.failedKeys,
                                    )
                                }
                            }
                            .setNegativeButton(text(currentActivity, R.string.action_cancel), null)
                            .show()
                        return@onUi
                    }
                    confirmSequentialQueueStep(
                        activity = currentActivity,
                        id = id,
                        title = nextSequential.title,
                        queue = nextSequential.queue,
                        stepIndex = nextSequential.stepIndex,
                        activeSub = replaceable ?: nextSequential.activeSub,
                        prorationMode = BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE,
                        completedKeys = nextSequential.completedKeys,
                        failedKeys = nextSequential.failedKeys,
                    )
                }
            }
        }
    }

    private fun recheckCheckoutStatus(
        activity: Activity,
        id: Int,
        sku: String,
        expectedProducts: Set<String>,
        baselineTokens: Set<String>,
        nextSequential: PendingSequentialStack? = null,
    ) {
        if (!isCurrent(id) || activity.isFinishing || activity.isDestroyed) return
        toastShort(R.string.status_rechecking)
        withReadyBilling(activity, id) { billing ->
            queryGoogleOneRecords(billing, id) { _, records ->
                recordCheckoutOutcome(sku, records)
                showCheckoutStatusDialog(id, sku, records, expectedProducts, baselineTokens, nextSequential)
            }
        }
    }

    private fun requestAccountStateSync() {
        val email = AccountHint.effectiveAccount ?: return
        runCatching {
            val extras = Bundle().apply {
                putBoolean("expedited", true)
            }
            ContentResolver.requestSync(
                Account(email, "com.google"),
                ACCOUNT_STATE_AUTHORITY,
                extras,
            )
        }.onFailure {
            Log.w(TAG, "Account state sync request failed", it)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun ensureLocalBillingReceiver(activity: Activity) {
        if (localBillingReceiver != null) return
        val appContext = activity.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (closed || !awaitingCheckoutCallback) return
                if (intent == null || !intent.hasExtra(EXTRA_RESPONSE_CODE)) return
                intent.getStringArrayListExtra(EXTRA_PURCHASE_DATA_LIST)?.forEach { raw ->
                    SubscriptionPolicy.recordHarvestedJson(raw)
                }
                val code = intent.getIntExtra(EXTRA_RESPONSE_CODE, BillingClient.BillingResponseCode.ERROR)
                val msg = intent.getStringExtra(EXTRA_DEBUG_MESSAGE).orEmpty()
                handleCheckoutCallback(requestId, code, debugMessage = msg)
            }
        }
        val filter = IntentFilter(ACTION_LOCAL_PURCHASES_UPDATED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }
            localBillingReceiver = receiver
            receiverContext = appContext
        }.onFailure {
            Log.w(TAG, "Unable to register local billing callback receiver", it)
        }
    }

    private fun unregisterLocalBillingReceiver() {
        val receiver = localBillingReceiver ?: return
        localBillingReceiver = null
        val ctx = receiverContext
        receiverContext = null
        runCatching { ctx?.unregisterReceiver(receiver) }
    }

    fun close() {
        closed = true
        AccountHint.setAutoInjectionSuppressed(false)
        awaitingCheckoutCallback = false
        pendingPlanASpec = null
        pendingTrialStack = null
        pendingMultiCart = null
        pendingSequentialStack = null
        pendingEligibilityProbe = null
        lastTrialStackPartialNote = null
        lastLaunchedSku = null
        lastLaunchedProducts = emptySet()
        lastBaselineTokens = emptySet()
        suspendedTokens = emptySet()
        cachedCountryCode = null
        lastNoOfferSkus = emptyList()
        requestId += 1
        uiHandler.removeCallbacksAndMessages(null)
        dismissProgressDialog()
        dismissCheckoutStatusDialog()
        unregisterLocalBillingReceiver()
        client?.endConnection()
        client = null
        activityRef.clear()
    }

    private companion object {
        const val TAG = "OnePeek"
        const val ACTION_LOCAL_PURCHASES_UPDATED = "com.android.vending.billing.LOCAL_BROADCAST_PURCHASES_UPDATED"
        const val EXTRA_RESPONSE_CODE = "RESPONSE_CODE"
        const val EXTRA_DEBUG_MESSAGE = "DEBUG_MESSAGE"
        const val EXTRA_PURCHASE_DATA_LIST = "INAPP_PURCHASE_DATA_LIST"
        const val ACCOUNT_STATE_AUTHORITY = "com.google.android.gms.auth.accountstate"
        const val PLAY_SUBSCRIPTIONS_URL = "https://play.google.com/store/account/subscriptions"
        const val PAYMENTS_ACTIVITY_URL = "https://pay.google.com"
        const val PAYMENTS_SETTINGS_URL = "https://payments.google.com/gp/w/u/0/home/settings"
        const val ACCOUNT_SECURITY_URL = "https://myaccount.google.com/security"
        val CHECKOUT_WATCH_DELAYS_MS = longArrayOf(30_000L, 85_000L, 150_000L)
    }
}
