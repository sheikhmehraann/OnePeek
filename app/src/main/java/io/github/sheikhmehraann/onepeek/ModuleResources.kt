package io.github.sheikhmehraann.onepeek

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.util.DisplayMetrics
import android.util.Log
import java.util.Locale

internal object ModuleResources {
    private const val TAG = "OnePeek"

    @Volatile
    private var moduleInfo: ApplicationInfo? = null

    @Volatile
    private var modulePath: String? = null

    private var cached: Resources? = null

    fun init(applicationInfo: ApplicationInfo) {
        synchronized(this) {
            moduleInfo = applicationInfo
            modulePath = applicationInfo.publicSourceDir?.takeIf { it.isNotBlank() }
                ?: applicationInfo.sourceDir?.takeIf { it.isNotBlank() }
            cached = null
        }
    }

    fun initPath(apkPath: String?) {
        val cleaned = apkPath?.takeIf { it.isNotBlank() } ?: return
        synchronized(this) {
            modulePath = cleaned
            cached = null
        }
    }

    fun text(context: Context, resId: Int, vararg args: Any): String {
        val resolved = runCatching {
            val resources = resolveResources(context) ?: return@runCatching null
            if (args.isEmpty()) resources.getString(resId) else resources.getString(resId, *args)
        }.getOrNull()
        if (resolved != null) return resolved
        return fallbackText(resId, args)
    }

    private fun resolveResources(context: Context): Resources? {
        if (context.packageName == BuildConfig.APPLICATION_ID) {
            return context.resources
        }
        val config = context.resources.configuration
        val metrics = context.resources.displayMetrics
        return synchronized(this) {
            val current = cached
            if (current != null && current.configuration == config) {
                return@synchronized current
            }
            val loaded = loadViaPackageManager(context, config, metrics)
                ?: loadViaAssetPath(modulePath, config, metrics)
            if (loaded != null) {
                cached = loaded
            }
            loaded
        }
    }

    private fun loadViaPackageManager(
        context: Context,
        config: Configuration,
        metrics: DisplayMetrics,
    ): Resources? {
        val info = moduleInfo ?: return null
        return runCatching {
            context.packageManager.getResourcesForApplication(info).also {
                @Suppress("DEPRECATION")
                it.updateConfiguration(config, metrics)
            }
        }.onFailure {
            Log.w(TAG, "PackageManager resource load failed; falling back to direct APK path", it)
        }.getOrNull()
    }

    @SuppressLint("DiscouragedPrivateApi")
    private fun loadViaAssetPath(
        apkPath: String?,
        config: Configuration,
        metrics: DisplayMetrics,
    ): Resources? {
        if (apkPath.isNullOrBlank()) return null
        return runCatching {
            val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
            val addAssetPath = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
            addAssetPath.isAccessible = true
            val cookie = addAssetPath.invoke(assets, apkPath) as? Int ?: 0
            if (cookie == 0) return@runCatching null
            @Suppress("DEPRECATION")
            Resources(assets, metrics, config)
        }.onFailure {
            Log.w(TAG, "Direct AssetManager resource load failed; using built-in English strings", it)
        }.getOrNull()
    }

    private fun fallbackText(resId: Int, args: Array<out Any>): String {
        val template = fallbackStrings[resId] ?: return "OnePeek"
        return if (args.isEmpty()) {
            template
        } else {
            runCatching { String.format(Locale.US, template, *args) }.getOrDefault(template)
        }
    }

    private val fallbackStrings: Map<Int, String> = mapOf(
        R.string.app_name to "OnePeek",
        R.string.xposed_description to "Inspect Google Play subscription offers inside Google One",
        R.string.button_inspect to "Offers",
        R.string.button_inspect_desc to "Inspect Google One Play Billing offers",
        R.string.menu_title to "OnePeek (%1\$s)",
        R.string.menu_quick_scan to "Quick Scan: Ultra & Top Trials (%1\$d SKUs)",
        R.string.menu_ultra_scan to "Ultra Plans & Trials Scan (%1\$d SKUs)",
        R.string.menu_full_scan to "Full Catalog Scan (%1\$d SKUs)",
        R.string.menu_stack_trials to "Stack Free Trials by Tier (1 Checkout)",
        R.string.menu_sequential_stack to "Sequential Pro Stack (12+6+6m, 1-by-1)",
        R.string.menu_ultra_bundle to "Ultra One-Shot Bundle (Pro + Paid Ultra)",
        R.string.menu_plan_a to "Multi-Line Ultra (Plan A)",
        R.string.menu_custom_sku to "Add Custom SKU",
        R.string.menu_account to "Account: %1\$s",
        R.string.menu_subscriptions to "Active & Suspended Subscriptions",
        R.string.menu_payments_guide to "Payments Profile & No-Trial Guide",
        R.string.menu_diagnostics to "Diagnostics & Last Report",
        R.string.status_querying_trial_stack to "Scanning free-trial SKUs for stack checkout...",
        R.string.stack_tier_title to "Choose Trial Tier to Stack",
        R.string.stack_tier_row to "%1\$s (%2\$d trials | %3\$s)",
        R.string.tier_ai_pro to "Google AI Pro (2 TB / 5 TB)",
        R.string.tier_ai_plus to "Google AI Plus (Helium / 400 GB)",
        R.string.tier_2tb to "Core Storage 2 TB",
        R.string.tier_200gb to "Core Storage 200 GB",
        R.string.tier_100gb to "Core Storage 100 GB",
        R.string.tier_30gb to "Core Storage 30 GB",
        R.string.tier_ultra to "Google AI Ultra",
        R.string.tier_other to "Other Trials",
        R.string.stack_picker_title to "%1\$s (%2\$d | %3\$s)",
        R.string.stack_presets_title to "Cart Presets & Conflict Isolation",
        R.string.preset_recommended to "Recommended (Core Safe Set)",
        R.string.preset_shortest_only to "Shortest Single Trial (1 SKU - Sanity Check)",
        R.string.preset_longest_only to "Longest Single Trial (1 SKU - Lowest Risk)",
        R.string.preset_minimal_pair to "Minimal Pair (Shortest + Longest)",
        R.string.preset_drop_longest to "Drop Longest Item (Skip Last)",
        R.string.preset_first_half to "First Half of Selected (Bisect)",
        R.string.preset_second_half to "Second Half of Selected (Bisect)",
        R.string.preset_select_all to "Select All Compatible",
        R.string.preset_include_p15m to "Include 15m/18m Offers (Risky Opt-In)",
        R.string.preset_exclude_p15m to "Exclude 15m/18m Offers (Safe Default)",
        R.string.preset_scan_all_tiers to "Scan All Tiers (AI Plus / Storage)",
        R.string.preset_sequential_stack to "Try Sequential 1-by-1 Stack (subs_variant)",
        R.string.preset_play_default_account to "Use Play Store Active Account (No Override)",
        R.string.preset_switch_account to "Switch Account & Rescan",
        R.string.action_presets to "Presets",
        R.string.stack_none_selected to "Select at least one trial to open checkout.",
        R.string.stack_dialog_title to "Stack Free Trials (%1\$d in 1 Checkout)",
        R.string.stack_dialog_empty to "No stackable $0 free-trial offers were returned for %1\$s (Play country: %2\$s).\n\nCommon reasons:\n- Account already has an active Google One plan or previously used a trial.\n- Regional/country eligibility: VPN alone does not change Play billing country; Payments Profile and Play Store country are separate (90-day cooldown, up to 48h sync, blocked in Family groups).\n- India (IN/INR): prepaid 1-year passes have no trial and unverified UPI AutoPay / RBI e-mandate methods block recurring trials.",
        R.string.stack_dialog_summary to "Account: %1\$s\nTier: %2\$s\nSelected $0 trials: %3\$d (%4\$s recurring, $0 today)\n\n%5\$s%6\$s\n\nEntitlement duration equals only the longest individual trial (durations are not additive), and each stacked SKU adds its own independent renewal charge date. Tap Back -> Presets -> Longest Single Trial (1 SKU) to minimize renewal exposure and server-side revocation risk, or use Drop Longest / Minimal Pair / Bisect if Play rejects the cart.\n\nNote: Google One still validates EFT/promo eligibility per item server-side after checkout.",
        R.string.stack_p15m_excluded to "\n\nExcluded 15m/18m offers that fail Play checkout: %1\$s (opt in via Back -> Presets -> Include 15m/18m)",
        R.string.stack_p15m_included_warning to "\n\nWarning (15m/18m Opt-In): Play commonly rejects 15-month (P15M) and 18-month (P18M) offers with \"item is not available for purchase\", failing the whole cart; 15m may also restrict Antigravity models.",
        R.string.stack_incompatible_excluded to "\n\nExcluded incompatible offers: %1\$s",
        R.string.stack_conflict_title to "Existing Google One subscription on this account",
        R.string.stack_conflict_message to "Account %1\$s already has active Google One subscription(s):\n%2\$s\n\nLaunching a multi-trial stack on an account with an existing subscription causes Google Play to reject the cart ('The selected items cannot be purchased together').\n\nTap Account to switch to a clean account, or manage existing plans first.",
        R.string.stack_account_mismatch_note to "\n\nNotice: Pinned account (%1\$s) differs from Google One observed account (%2\$s).",
        R.string.stack_account_unpinned_note to "\n\nWarning: No Google One account detected yet (or Play Default mode is active). On multi-account devices, Play Store falls back to the account that originally installed Google One (or account #0). Tap Back -> Presets -> Switch Account to pin your exact email.",
        R.string.stack_refresh_partial_title to "Some Selected Trials Are Unavailable",
        R.string.stack_refresh_partial_message to "Fresh Play Billing check dropped unavailable or paid-only SKU(s):\n%1\$s\n\nLaunching a multi-item cart with an unavailable SKU causes Play to reject the entire cart (\"The item you requested is not available for purchase\"). Continue with the %2\$d remaining $0 trial(s)?",
        R.string.stack_refresh_all_unavailable to "Fresh Play Billing check returned no eligible $0 free-trial offers for:\n%1\$s\n\nPlay rejected or withdrew these offers on the active account or country. Try another clean account or open the No-Trial Guide.",
        R.string.stack_failure_title to "Play Rejected Checkout: %1\$s",
        R.string.stack_failure_message to "Account: %1\$s | Play country: %2\$s\nResult: %5\$s\nCart (%3\$d SKU):\n%4\$s\n\nWhy Play shows \"The item you requested is not available for purchase\":\n- In a multi-SKU cart, ONE region-locked, partner-gated, withdrawn (e.g. 18m/15m), or previously-used SKU rejects the ENTIRE cart.\n- Account already had Google One (lost new-user trial eligibility) or Play Store is signed into a different Google account.\n\nTap Test 1 SKU (Shortest) to isolate whether the cart or the account was rejected, or use Bisect / Presets to drop the failing SKU.",
        R.string.checkout_single_failure_message to "SKU: %1\$s\nAccount: %2\$s | Play country: %3\$s\nResult: %4\$s\n\nWhy Play rejects single-SKU offers:\n- \"User is not eligible\": server-side EFT/OEM/student gate or this account previously used a Google One trial.\n- \"Item not available\": SKU/offer is withdrawn or unavailable in your Play country (IN/KR also block >1 SKU carts).\n\nTap India Trials + Add-ons to scan unrestricted free trials, Helium, winback (.wb), and add-on trials, or tap Account to pin a clean Google account.",
        R.string.action_continue_remaining to "Continue (%1\$d)",
        R.string.action_test_single_shortest to "Test 1 SKU (Shortest)",
        R.string.action_test_single_longest to "Test 1 SKU (Longest)",
        R.string.action_bisect_presets to "Bisect / Presets",
        R.string.action_try_next_sku to "Try Next (%1\$s)",
        R.string.action_sequential_stack to "Sequential Stack",
        R.string.action_paste_token to "Paste Token",
        R.string.action_resubscribe_no_update to "Resubscribe (No Update)",
        R.string.seq_stack_title to "Sequential Pro Stack (subs_variant)",
        R.string.seq_stack_empty to "No $0 free-trial offers were returned on g1.2tb.ai.subs_variant for %1\$s.\n\nEnsure Google Play Store is on an eligible clean account/country, or try Stack Free Trials by Tier.",
        R.string.seq_stack_confirm_new to "Account: %1\$s\nMode: Step 1 New Single-SKU Checkout\nSKU: g1.2tb.ai.subs_variant (%2\$s | %3\$s)\n\nLaunches a standard single-item checkout (no multi-SKU cart). Confirm $0.00 today in Google Play. Keep auto-renew ON if you plan to stack +6m steps next.",
        R.string.seq_stack_confirm_upgrade to "Account: %1\$s\nMode: Upgrade Stack (CHARGE_FULL_PRICE=5)\nExisting plan: %2\$s\nNext offer: g1.2tb.ai.subs_variant (%3\$s | %4\$s)%5\$s\n\nLaunches a single-item Play Billing upgrade that extends your existing subscription when eligible. Verify $0.00 today and the extended renewal date in Google Play before confirming.",
        R.string.seq_stack_autorenew_warning to "\n\nWarning: Auto-renew appears OFF on your existing subscription. Google Play may reject stacking until auto-renew is active.",
        R.string.seq_stack_canceled_warning to "\n\nAuto-renew is OFF on this subscription. Sending Upgrade mode=5 on a canceled subscription triggers ITEM_UNAVAILABLE in Google Play.\n\nOpen Play Subscriptions to resume auto-renew first, or tap Resubscribe (No Update) to launch a plain same-SKU checkout without SubscriptionUpdateParams.",
        R.string.seq_stack_paste_token_title to "Paste Active Purchase Token",
        R.string.seq_stack_paste_token_message to "If Play Billing returned no active subscriptions on Android 16/17, paste the active Google One purchaseToken (e.g. from library.db or Diagnostics) to launch Upgrade mode=5:",
        R.string.seq_stack_paste_token_hint to "Paste purchaseToken...",
        R.string.seq_stack_token_invalid to "Token looks too short (needs at least 16 characters).",
        R.string.seq_stack_token_applied to "Using pasted purchase token for Upgrade mode=5.",
        R.string.ultra_bundle_title to "Ultra One-Shot Bundle (Paid)",
        R.string.ultra_bundle_pick_title to "Choose Paid Ultra Plan (Added Last)",
        R.string.ultra_bundle_trials_title to "Bundle Pro $0 Trials + %1\$s (%2\$s)",
        R.string.action_ultra_only to "Ultra Only",
        R.string.menu_india_scan to "India Free Trials + Add-ons (%1\$d SKUs)",
        R.string.scan_label_india to "India Free Trials + Add-ons",
        R.string.action_india_scan to "India Trials + Add-ons",
        R.string.seq_stack_pick_title to "Sequential Single-SKU Stack (IN/KR Safe)",
        R.string.seq_stack_target_empty to "No $0 free-trial offers were returned on %1\$s for %2\$s.\n\nTry India Trials & Winback Scan (unrestricted trials, Helium, and winback offers), or switch to a clean Google account.",
        R.string.seq_stack_confirm_new_target to "Account: %1\$s\nMode: Step 1 New Single-SKU Checkout\nSKU: %2\$s (%3\$s | %4\$s)\n\nLaunches a standard single-item checkout (safe for India/Korea). Confirm $0.00 today in Google Play and keep auto-renew ON if you plan to stack more offers next.",
        R.string.seq_stack_confirm_upgrade_target to "Account: %1\$s\nMode: Upgrade Stack (CHARGE_FULL_PRICE=5)\nExisting plan: %2\$s\nNext offer: %3\$s (%4\$s | %5\$s)%6\$s\n\nLaunches a single-item Play Billing upgrade that extends your existing subscription when eligible. Verify $0.00 today and the extended renewal date in Google Play before confirming.",
        R.string.discovery_ai_pro_hunt to "AI Pro & Helium Deep Hunt (%1\$d SKUs)",
        R.string.action_multi_cart to "Multi-SKU Cart",
        R.string.multi_cart_pick_title to "Build Multi-SKU Cart (%1\$d offers)",
        R.string.multi_cart_title to "Confirm Multi-SKU Cart (%1\$d SKUs)",
        R.string.multi_cart_confirm to "Account: %1\$s\nItems (%2\$d, recurring %3\$s):\n%4\$s%5\$s\n\nEach item is refreshed and verified against Play Billing before checkout opens. Google Play decides final eligibility and total due today.",
        R.string.multi_cart_invalid to "Multi-SKU cart cannot launch (%1\$s). Pick 2 to 18 distinct products with the same recurring period, same currency, and no installment plans.",
        R.string.multi_cart_changed to "One or more offers changed or became unavailable when refreshing from Google Play (%1\$s). Scan again and review the updated cart before opening checkout.",
        R.string.multi_cart_conflict to "Google Play reports an active Google One subscription on %1\$s:\n%2\$s\n\nLaunching a new multi-SKU cart while subscribed is usually rejected by Play or refunded. Switch accounts or manage subscriptions first.",
        R.string.preset_mega_cart_safe to "Mega-Cart Safe (5 Cross-Tier SKUs)",
        R.string.preset_mega_cart_all to "Mega-Cart Full (12 Cross-Tier SKUs)",
        R.string.mega_cart_empty to "No matching $0 cross-tier Mega-Cart offers were returned on this account (%1\$s).",
        R.string.discovery_archive_sweep to "MaiHoku Archive Sweep (%1\$d SKUs)",
        R.string.discovery_ultra_matrix to "Ultra 3-Month Promo Matrix (%1\$d SKUs)",
        R.string.upgrade_price_changed to "Google Play returned a different price or currency when refreshing this Ultra offer. Re-scan and review the updated quote before opening paid checkout.",
        R.string.menu_pro_to_ultra to "Upgrade Existing Pro to Ultra (Paid)",
        R.string.menu_discovery_scan to "Discovery Scan (Generated SKUs)",
        R.string.discovery_title to "Discovery Scan",
        R.string.discovery_free to "Free-trial name patterns (%1\$d SKUs)",
        R.string.discovery_intro to "Intro-price name patterns (%1\$d SKUs)",
        R.string.scan_label_discovery to "Discovery Scan",
        R.string.upgrade_title to "Upgrade Pro to Ultra",
        R.string.upgrade_no_source to "No active, acknowledged, auto-renewing Google One subscription that can be upgraded was returned. Turn auto-renew back on in Play Subscriptions first.",
        R.string.upgrade_no_offer to "Google Play returned no regular 1-phase paid monthly (P1M) offer for g1.20tb.v2 or g1.ai.pro on this account.",
        R.string.upgrade_confirm to "PAID UPGRADE (CHARGE_FULL_PRICE, mode 5)\nAccount: %1\$s\nCurrent plan: %2\$s\nTarget: %3\$s (%4\$s / month)\n\nGoogle Play charges the full Ultra price today and credits remaining Pro time according to its own rules. No proration or extra days are guaranteed. Check the Next charge date on the Play sheet before tapping Subscribe; press Back if it is not what you expect.",
        R.string.ultra_bundle_empty to "No regular 1-phase paid monthly Ultra offer was returned for %1\$s on %2\$s.\n\nEnsure Play Store is signed into an eligible account and country.",
        R.string.ultra_bundle_confirm to "PAID CHECKOUT WARNING (NOT FREE)\nAccount: %1\$s\nUltra plan (last item): %2\$s (%3\$s / %4\$s)\nEstimated due today: %3\$s (confirm actual total in Google Play)\n\nPro $0 free trials bundled before Ultra (%5\$d):\n%6\$s\n\nOpening Play checkout does not charge you until you manually tap Subscribe. Google Play decides final eligibility, total due today, and renewal dates.",
        R.string.ultra_bundle_no_trials to "(None - Ultra paid monthly only)",
        R.string.ultra_bundle_changed to "The reviewed Ultra bundle changed when Google Play re-queried offers (trials, price, currency, or period no longer matches). Re-scan the bundle before opening paid checkout.",
        R.string.plan_a_title to "Multi-Line Ultra (Plan A)",
        R.string.plan_a_state_summary to "Account: %1\$s\nStage: %2\$s\nActive lines: %3\$s\n\nUses Play Billing 9.1.0 item-level SubscriptionProductReplacementParams (P1M regular lines: g1.30gb + g1.workspace_addon -> g1.ai.pro).",
        R.string.plan_a_stage_initial to "1. Initial: 30 GB + Workspace Add-on",
        R.string.plan_a_stage_add_ultra to "2. Add Ultra: Replace Add-on (No Proration)",
        R.string.plan_a_stage_upgrade_prorated to "2b. Plan B: Replace Add-on (Prorated Price)",
        R.string.plan_a_stage_strip_base to "3. Strip Base: Keep AI Ultra Only",
        R.string.plan_a_verify to "Verify / Adopt Active Subscription",
        R.string.plan_a_reset to "Reset Plan A State",
        R.string.plan_a_confirm_title to "Confirm Plan A Checkout",
        R.string.plan_a_confirm_message to "Account: %1\$s\nStage: %2\$s\n\n%3\$s\n\nReview regular pricing and replacement dates on Google Play before confirming.",
        R.string.plan_a_error_state to "Plan A prerequisite not met. Complete the previous stage and verify your active subscription first.",
        R.string.plan_a_error_offer to "Required regular P1M monthly offer is unavailable on this account or region.",
        R.string.plan_a_requires_clean to "Plan A Step 1 requires a clean account with no active Google One subscription.\n\nActive plan(s):\n%1\$s\n\nLaunching Step 1 on an already-subscribed account can trigger a Play conflict or 0.00 refund. Switch accounts or manage subscriptions first.",
        R.string.plan_a_adopted to "Adopted active Google One subscription into Plan A state (%1\$s: %2\$s).",
        R.string.plan_a_strip_already_done to "Step 3 is already active on this account (base item: %1\$s). Saved state without re-opening checkout.",
        R.string.plan_a_verified to "Plan A state verified and saved (%1\$s).",
        R.string.plan_a_not_verified to "No matching active Google One order was found for stage %1\$s yet.",
        R.string.plan_a_reset_done to "Plan A saved state cleared.",
        R.string.scan_label_quick to "Quick Scan",
        R.string.scan_label_ultra to "Ultra Scan",
        R.string.scan_label_full to "Full Scan",
        R.string.scan_label_custom to "Custom SKU Scan",
        R.string.progress_title to "Scanning Google One",
        R.string.progress_connecting to "Connecting to Google Play Billing...\nAccount: %1\$s",
        R.string.progress_body to "%1\$s\nBatches: %2\$d / %3\$d\nSKUs checked: %4\$d / %5\$d\nOffers found: %6\$d\nAccount: %7\$s",
        R.string.action_stop to "Stop",
        R.string.status_scan_stopped to "Scan stopped early",
        R.string.status_partial_failure to "%1\$d batch(es) failed; showing %2\$d offers",
        R.string.scan_partial_warning to "\n\nPartial scan note: Google Play could not fetch %1\$d requested SKU(s) (%2\$s). Showing only offers returned in this scan.",
        R.string.status_refreshing_offer to "Refreshing offer before opening checkout...",
        R.string.status_reconnecting to "Reconnecting to Google Play Billing...",
        R.string.status_querying_subs to "Querying active subscriptions...",
        R.string.status_purchase_callback to "Play billing callback code: %1\$d",
        R.string.status_copied to "Copied to clipboard",
        R.string.status_invalid_sku to "Enter one or more valid SKU IDs",
        R.string.status_filter_empty to "No matching offers in that category on this account",
        R.string.status_account_saved to "Billing account set to: %1\$s",
        R.string.status_account_list_empty to "Google One cannot see any Google accounts on this device.",
        R.string.error_connect_failed to "Billing connection failed (%1\$d): %2\$s",
        R.string.error_disconnected to "Play Billing disconnected. Please try again.",
        R.string.error_query_failed to "Offer query failed (%1\$d): %2\$s",
        R.string.error_scan_incomplete to "Scan incomplete: Google Play could not fetch all requested products (%1\$s).\n\nSwitch accounts or check your Play Store network/country and try again.",
        R.string.error_query_timeout to "Play Billing timed out before returning offers. Check your network and Play Store account.",
        R.string.error_query_exception to "Offer query threw %1\$s",
        R.string.error_offer_unavailable to "Offer is no longer returned by Google Play on this account.",
        R.string.error_checkout_failed to "Checkout launch failed (%1\$d): %2\$s",
        R.string.error_checkout_exception to "Checkout launch threw %1\$s",
        R.string.error_subs_failed to "Active subscription query failed (%1\$d): %2\$s",
        R.string.offer_row to "%1\$s | %2\$s | %3\$s",
        R.string.dialog_offers_title to "Google One Offers",
        R.string.dialog_ultra_trials_count to "Ultra Free Trials (%1\$d of %2\$d)",
        R.string.dialog_ultra_all_count to "Ultra Plans & Promos (%1\$d of %2\$d)",
        R.string.dialog_trials_count to "Free Trials (%1\$d of %2\$d)",
        R.string.dialog_promos_count to "Trials & Intro Promos (%1\$d of %2\$d)",
        R.string.dialog_all_count to "All Offers (%1\$d | %2\$d trials)",
        R.string.title_live_suffix to " | +%1\$d live",
        R.string.dialog_filter_title to "Filter Offers",
        R.string.filter_ultra_free_trials to "Ultra Free Trials (%1\$d)",
        R.string.filter_ultra_all to "All Ultra Plans & Promos (%1\$d)",
        R.string.filter_free_trials to "All Free Trials (%1\$d)",
        R.string.filter_trials_and_promos to "All Trials & Intro Promos (%1\$d)",
        R.string.filter_all_offers to "All Returned Offers (%1\$d)",
        R.string.dialog_offers_empty to "Play Billing returned no offers for the queried Google One SKUs.\n\nActive account: %1\$s\n\nTip: If you have multiple Google accounts, tap Account to select the right one.",
        R.string.dialog_error_title to "Billing Query Error",
        R.string.dialog_subs_title to "Active Subscriptions",
        R.string.dialog_subs_empty to "No active Google One Play Billing subscriptions were returned for %1\$s.",
        R.string.dialog_diagnostics_title to "OnePeek Diagnostics",
        R.string.dialog_payments_guide_title to "Payments Profile & No-Trial Guide",
        R.string.payments_guide_message to "Account: %1\$s\nPlay billing country: %2\$s\n\n1. Payments Profile vs Play Country: Google Payments Profile (payments.google.com) and Google Play Store country are separate systems.\n2. VPN Is Not Enough: Turning on a VPN alone does not change your billing profile, currency, or regional trial eligibility.\n3. Safe Profile Setup: Create a new country Payments Profile with a valid local address before closing any old profile; keep old profiles if active subscriptions or balances depend on them.\n4. Play Country Limits: Switching Play Store country requires a matching local payment method, can take up to 48 hours to sync, has a 90-day cooldown, and is blocked while in a Google Family group.\n5. India (IN/INR): Prepaid 1-year passes never include trials; recurring trials require a verified UPI AutoPay or RBI e-mandate card.\n6. OR-REH-04 Security Hold: If Play says \"To continue this transaction, secure your account (OR-REH-04)\", stop retrying and check alerts in Payments Settings and Account Security.",
        R.string.dialog_account_title to "Account for Offers & Checkout",
        R.string.account_auto_detected to "Auto: follow Google One (%1\$s)",
        R.string.account_auto_pending to "Auto: follow Google One (not detected yet)",
        R.string.account_play_default to "Play Store installer/first account (no accountName)",
        R.string.account_auto_short to "Auto (%1\$s)",
        R.string.account_auto_pending_short to "Auto (Play default)",
        R.string.account_play_default_short to "Play Store default",
        R.string.dialog_custom_sku_title to "Add Custom SKU",
        R.string.dialog_custom_sku_message to "Enter one or more Google One subscription SKUs separated by commas or spaces.",
        R.string.hint_custom_sku to "g1.play.20tb, g1.play.ai.pro, g1.20tb.v2",
        R.string.dialog_details_title to "Offer Breakdown",
        R.string.detail_account to "Account: %1\$s\n",
        R.string.detail_category to "Category: %1\$s\n",
        R.string.detail_kind to "Offer type: %1\$s\n",
        R.string.detail_server_gate to "Server gate: %1\$s\n",
        R.string.gate_eft to "EFT / Partner Promo (server-verified)",
        R.string.gate_student to "Student Verification (SheerID / server-verified)",
        R.string.gate_promo_5tb to "5 TB Hardware / Promo Tier (server-verified)",
        R.string.gate_standard to "Standard Play Billing",
        R.string.detail_product to "SKU: %1\$s\n",
        R.string.detail_title to "Title: %1\$s\n",
        R.string.detail_offer_id to "Offer ID: %1\$s\n",
        R.string.detail_base_plan to "Base plan: %1\$s\n",
        R.string.detail_currency to "Currency: %1\$s\n",
        R.string.detail_tags to "Tags: %1\$s\n",
        R.string.detail_installment to "Installments: %1\$d initial, %2\$d subsequent\n",
        R.string.detail_doc_id to "Doc ID: %1\$s\n",
        R.string.detail_no_offer_id to "Base plan only",
        R.string.detail_phases_header to "\nPricing phases:\n",
        R.string.detail_phases_empty to "No pricing phases reported",
        R.string.category_ultra_20x to "Google AI Ultra 20x (30 TB)",
        R.string.category_ultra_5x to "Google AI Ultra 5x (20 TB)",
        R.string.category_ultra to "Google AI Ultra",
        R.string.category_ai_pro to "Google AI Pro / Plus",
        R.string.category_storage to "Core Storage",
        R.string.category_addon to "Add-On / Bundle",
        R.string.category_dynamic to "Live / Custom SKU",
        R.string.kind_free_eft to "Free Trial (EFT)",
        R.string.kind_free_trial to "Free Trial",
        R.string.kind_intro_promo to "Intro Promo (-%1\$d%%)",
        R.string.kind_base_plan to "Base Plan",
        R.string.price_free to "Free",
        R.string.phase_cycles to " x %1\$d",
        R.string.phase_ongoing to " (recurring)",
        R.string.phase_once to " (one-time)",
        R.string.phase_line to "%1\$d. %2\$s / %3\$s%4\$s",
        R.string.detail_disclaimer to "\n\nListing an offer here does not guarantee eligibility. Google Play decides eligibility, currency, and renewal terms on the checkout sheet.",
        R.string.confirm_title to "Verify account before continuing",
        R.string.confirm_message to "Account: %1\$s\nSKU: %2\$s\n\n%3\$s\n\nDouble-check the signed-in account, trial or promo price, renewal rate, and first charge date on Google Play before confirming.\n\nNote: Google One validates promotional and EFT eligibility server-side after checkout and may revoke ineligible or conflicting subscriptions with a 0.00 refund.",
        R.string.confirm_gate_warning to "\n\nWarning (%1\$s): Google Play lists this offer before Google One checks server entitlements. Without a matching server grant, Google One may revoke it with a 0.00 refund shortly after checkout.",
        R.string.confirm_p15m_note to "\n\nWarning: Google Play commonly rejects 15-month (P15M) free offers at checkout launch, and community reports warn it may restrict advanced Antigravity models.",
        R.string.dialog_checkout_status_title to "Post-Checkout Status",
        R.string.checkout_status_active to "Account: %1\$s\nSKU: %2\$s\n%3\$s\n\nGoogle One verifies eligibility and acknowledges subscriptions server-side. Auto-rechecking at 30s, 85s, and 150s (or tap Recheck Status), or open Payments Activity to check Refunded vs Canceled.",
        R.string.checkout_status_missing to "Account: %1\$s\nSKU: %2\$s\n\nNo active Google One subscription for this SKU is currently returned by Google Play.\n\nIf you completed checkout and received a 0.00 refund email, open Payments Activity:\n- Refunded: revoked server-side by Google One (eligibility or plan conflict).\n- Canceled: declined by UPI Autopay / bank mandate or Google Payments.",
        R.string.status_rechecking to "Rechecking active subscriptions...",
        R.string.status_checkout_revoked to "Subscription %1\$s was revoked server-side (0.00 refund)",
        R.string.action_recheck to "Recheck Status",
        R.string.action_payments_activity to "Payments Activity",
        R.string.action_payments_settings to "Payments Settings",
        R.string.action_account_security to "Account Security",
        R.string.action_payments_guide to "No-Trial Guide",
        R.string.action_include_p15m to "Include 15m/18m",
        R.string.conflict_title to "Existing Google One subscription detected",
        R.string.conflict_message to "Google Play already shows an active Google One subscription on this account:\n%1\$s\n\nOpening a second subscription without replacing the existing one can trigger an automatic 0.00 refund and revocation by Google One. Choose how to proceed:",
        R.string.replace_choose_title to "Choose subscription to replace",
        R.string.replace_mode_title to "Choose replacement proration mode",
        R.string.replace_none to "No acknowledged active Google One subscription is eligible for Play Billing replacement on this account.",
        R.string.replace_confirm_title to "Confirm subscription replacement",
        R.string.replace_confirm_message to "Account: %1\$s\nCurrent plan: %2\$s\nNew SKU: %3\$s\nMode: %4\$s\n\n%5\$s\n\nGoogle Play determines final proration, eligibility, and billing dates on the checkout sheet.",
        R.string.replace_changed to "Your active subscription changed before checkout opened. Re-check Active Subscriptions and try again.",
        R.string.mode_time_proration to "Immediate with time proration",
        R.string.mode_charge_prorated to "Immediate and charge prorated price",
        R.string.mode_charge_full to "Immediate and charge full price (Recommended)",
        R.string.mode_without_proration to "Immediate without proration",
        R.string.mode_deferred to "Deferred until next billing date",
        R.string.action_replace_plan to "Replace Existing Plan",
        R.string.action_manage_play to "Play Subscriptions",
        R.string.action_new_anyway to "New Subscription Anyway",
        R.string.action_ok to "OK",
        R.string.action_close to "Close",
        R.string.action_back to "Back",
        R.string.action_copy to "Copy",
        R.string.action_copy_report to "Copy Report",
        R.string.action_checkout to "Open Play Checkout",
        R.string.action_cancel to "Cancel",
        R.string.action_continue to "Continue",
        R.string.action_add_sku to "Add SKU",
        R.string.action_stack_trials to "Stack Trials",
        R.string.action_query to "Query",
        R.string.action_filter to "Filter",
        R.string.action_account to "Account",
        R.string.action_diagnostics to "Diagnostics",
        R.string.offer_free_until to "free until %1\$s",
        R.string.discovery_ai_pro_oem_pools to "AI Pro OEM numbered EFT pools (%1\$d)",
        R.string.action_seq_queue to "Sequential Queue (IN)",
        R.string.action_next_seq_step to "Next Step (%1\$d/%2\$d)",
        R.string.action_change_mode to "Mode (%1\$s)",
        R.string.action_try_next_step to "Try Next Step (%1\$d/%2\$d)",
        R.string.action_bisect_first_half to "Try First Half (%1\$d)",
        R.string.multi_cart_failure_message to "Account: %1\$s\nPlay country: %2\$s\n\nGoogle Play returned %3\$s for this %4\$d-SKU cart:\n%5\$s\n\nEven when Multi-SKU works, 1 ineligible or used SKU rejects the entire cart. Use Isolate, Half Split, or Drop Gated to find working trials, or Sequential Queue (IN) if multi-line is blocked.",
        R.string.seq_step_failure_message to "Account: %1\$s\nPlay country: %2\$s\nStep %3\$d/%4\$d: %5\$s (%6\$s)\nMode: %7\$s\n\nGoogle Play returned %8\$s.\n\nTry the next offer in the queue, switch replacement mode, or verify your active subscription token.",
        R.string.seq_queue_title to "Sequential Stack Queue (%1\$d steps)",
        R.string.seq_queue_empty to "No eligible \$0 free-trial offers were returned for %1\$s on %2\$s.\n\nTry India Trials + Add-ons, AI Pro OEM numbered EFT pools, or switch to a clean Google account.",
        R.string.account_auto_unpinned_multi to "Auto (unpinned — pick Account!)",
        R.string.error_offer_unavailable_detail to "This free-trial offer is no longer available on this account (%1\$s). Try OEM EFT pools, India Trials + Add-ons (.wb EFTs / YouTube / Workspace / Home / Pass), or switch account.",
        R.string.action_oem_pools to "OEM EFT Pools",
        R.string.checkout_ineligible_hint to "\n\nWhy Play blocked this:\n- New-user EFTs fail with \"user not eligible\" / \"item not available\" if this account ever had a Google One trial or sub.\n- Multi-account devices with accountName=none may bill the wrong Play Store account — tap Account to pin a fresh account.\n- For old accounts, tap OEM EFT Pools (independent .1..30 counters) or India Trials + Add-ons (.wb free trials & add-ons).",
        R.string.tier_addon to "Add-ons (YouTube, Workspace, Home, Pass)",
        R.string.filter_addon_free_trials to "Add-on Free Trials (%1\$d)",
        R.string.dialog_addon_trials_count to "Add-on Free Trials (%1\$d of %2\$d)",
        R.string.discovery_addon_trials to "Add-on Free Trials Hunt (%1\$d SKUs)",
        R.string.dialog_no_free_trials to "No \$0 free trials were returned on this account (%1\$s).\n\nPaid plans and paid intro promos are hidden (trials-only mode).\n\nTry India Trials + Add-ons, Discovery Scan (OEM pools / Add-ons), or switch to a clean Google account.",
        R.string.action_skip_next_sku to "Skip to Next SKU (%1\$d/%2\$d)",
        R.string.action_back_to_queue to "Queue List",
        R.string.seq_in_cross_sku_warning to "\n\nIndia (IN) notice: Google Play often rejects SubscriptionUpdateParams upgrades across different SKUs or on UPI AutoPay mandates (\"item not available\"). If rejected, tap Mode -> New Subscription or Skip to Next SKU.",
        R.string.seq_addon_standalone_note to "\n\nAdd-on checkout: launched standalone without replacing your base Google One plan (requires an active base Google One subscription on Play).",
        R.string.seq_cross_sku_block_title to "Cross-SKU Stacking Blocked (IN)",
        R.string.seq_cross_sku_block_message to "Account: %1\$s\nActive subscription: %2\$s\nSelected step: %3\$s (%4\$s)\n\nGoogle Play in India only allows mode=5 free-trial stacking between offers of the SAME product (%2\$s). Sending mode=5 to a different SKU causes \"The item you requested is not available for purchase\".\n\nUse another offer on %2\$s to stack, pick standalone Add-ons, or test New Subscription (no token) on a clean account.",
        R.string.action_stack_same_sku to "Stack Same SKU (%1\$d/%2\$d)",
        R.string.action_try_new_no_token to "Try New Sub (No Token)",
        R.string.seq_ack_wait_title to "Waiting for Google One Acknowledgment",
        R.string.seq_ack_wait_message to "Your previous checkout (%1\$s) is purchased in Google Play, but Google One has not acknowledged it yet.\n\nLaunching the next mode=5 step before acknowledgment fails with \"item not available\". Wait 5-10 seconds and tap Recheck & Continue.",
        R.string.action_recheck_continue to "Recheck & Continue",
        R.string.action_try_mode5_anyway to "Try mode=5 Anyway",
        R.string.menu_multi_sku_hub to "Multi-SKU Cart (Safe & Custom)",
        R.string.multi_sku_hub_title to "Multi-SKU Free-Trial Cart",
        R.string.multi_sku_hub_core_pro to "Live Google AI Pro Trials (18 P1M SKUs, 1 batch)",
        R.string.multi_sku_hub_safe_mega to "Safe Cross-Tier Mega-Cart (1 per tier)",
        R.string.multi_sku_hub_in_sequential to "India / Korea Fallback: Same-SKU Sequential Chains",
        R.string.action_drop_gated_skus to "Drop Gated SKUs (%1\$d)",
        R.string.action_test_safe_pair to "Test 2-SKU Pair",
        R.string.multi_cart_partial_refresh_message to "Some selected SKUs are no longer eligible on fresh Play refresh: %1\$s.\n\nContinue Multi-SKU checkout with the %2\$d remaining verified SKUs?",
        R.string.multi_cart_existing_sub_block to "Google Play shows an active Google One subscription on this account:\n%1\$s\n\nPlay rejects Multi-SKU new-subscription carts while an existing Google One subscription is active. Switch to a clean account or use Sequential Same-SKU Stack.",
        R.string.multi_sku_hub_live_p1m to "All 49 Live P1M Trials (OPEN + Pro + OEM + Storage)",
        R.string.multi_sku_hub_live_pro to "All 22 Live AI Pro P1M Trials (Core + OEM .1..4 + .wb)",
        R.string.multi_sku_hub_live_p1y to "All 17 Live P1Y Annual Trials (10TB / 5TB / 1-Year, 1 batch)",
        R.string.action_try_open_only to "Try Open Only (%1\$d)",
        R.string.action_edit_cart to "Edit / Remove SKUs",
        R.string.action_bisect_second_half to "Try Second Half (%1\$d)",
        R.string.multi_cart_isolate_title to "Isolate Working Multi-SKU Trials",
        R.string.action_isolate_cart to "Isolate / Split",
        R.string.action_retry_without_bad to "Remove Failed & Retry (%1\$d)",
        R.string.action_back_to_picker to "Back to Picker",
        R.string.stack_working_subset_title to "Did Play Show \$0.00 FREE Today? (%1\$d)",
        R.string.stack_working_subset_message to "Account: %1\$s\n\nGoogle Play opened checkout for this %2\$d-SKU cart and you backed out:\n%3\$s\n\nIMPORTANT: If Play stripped the trial and showed a PAID price instead of \$0.00 today, tap No, Paid [BAD]. Only tap Yes, \$0 Free [OK] if today was actually \$0.00.",
        R.string.stack_base_only_note to "\n\nBase-plan only (no \$0 trial phase returned on this account): %1\$s",
        R.string.multi_sku_hub_probe_ai_pro to "Find Working Google AI Pro Trials (1-by-1 Probe)",
        R.string.action_probe_one_by_one to "Probe 1-by-1 (Find Working)",
        R.string.action_next_probe_sku to "Next Trial (%1\$d/%2\$d)",
        R.string.action_stack_verified_ok to "Checkout Working [OK] (%1\$d)",
        R.string.probe_step_ok_title to "Did Play Show \$0.00 FREE Today? (%1\$d/%2\$d)",
        R.string.probe_step_ok_message to "Google Play opened checkout for %1\$s (%2\$s).\n\nIMPORTANT: If Play stripped the free trial and showed a PAID price today, tap No, Paid [BAD]. Only mark [OK] if Play actually showed \$0.00 due today.\n\nConfirmed \$0 [OK] so far (%3\$d):\n%4\$s",
        R.string.probe_step_bad_title to "Ineligible / Rejected (%1\$d/%2\$d)",
        R.string.probe_step_bad_message to "Google Play rejected %1\$s (%2\$s) with %3\$s.\n\nMarked [BAD]. Confirmed \$0 [OK] so far: %4\$d.\n\nTap Next Trial to test the next Google AI Pro offer.",
        R.string.multi_sku_hub_ai_pro_6m to "Google AI Pro 6-Month Stack (6m SKUs + subs_variant 6m)",
        R.string.action_confirm_free_ok to "Yes, \$0 Free [OK]",
        R.string.action_mark_paid_bad to "No, Paid [BAD]",
        R.string.error_paid_offer_blocked to "Blocked: Google Play returned a paid first phase (not \$0 free trial) for %1\$s. Trials-only mode will never launch paid offers.",
        R.string.menu_offer_hub to "Student & Official Offer Hub",
        R.string.offer_hub_title to "Official Google AI Offer Hub (%1\$s)",
        R.string.offer_hub_student_item to "Google AI Student Offer (one.google.com/ai-student)",
        R.string.offer_hub_my_country_item to "Offers for My Country (%1\$s) (%2\$d)",
        R.string.offer_hub_ai_pro_item to "Active Google AI Pro Free Trials (%1\$d)",
        R.string.offer_hub_no_device_item to "No-Device Offers: Student / Account / Edu (%1\$d)",
        R.string.offer_hub_all_item to "All Tracked Official Offers (%1\$d)",
        R.string.offer_hub_open_github to "Open google-ai-offer-hub on GitHub",
        R.string.student_offer_title to "Google AI Student Offer (SheerID)",
        R.string.student_offer_message to "Account: %1\$s | Play country: %2\$s\nPortal: https://one.google.com/ai-student\nDeadline: 2026-12-31\n\n- US students: Google AI Pro (5 TB), 12 months free (\$0), then \$19.99/mo.\n- 140+ non-US markets (incl. India): Google AI Plus (400 GB), 12 months free (\$0), plus discounted Student AI Pro / YouTube bundles in select markets.\n- Exclusions: Canada, Hong Kong, Macau, Tunisia; Family Group non-managers, supervised accounts, and carrier/Fi bundles.\n\nRequires real SheerID university verification (cannot be bypassed by hooks). After verifying or on a previously verified student account, tap Scan Student Play SKUs.",
        R.string.action_open_ai_student to "Open ai-student",
        R.string.action_scan_student_skus to "Scan Student SKUs",
        R.string.scan_label_student to "Student SKUs",
        R.string.offer_hub_list_title to "%1\$s (%2\$d)",
        R.string.offer_hub_empty to "No tracked official offers matched %1\$s. Open google-ai-offer-hub on GitHub for the latest updates.",
        R.string.offer_hub_detail_message to "Partner: %1\$s\nPlan: %2\$s | Duration: %3\$s | Price: %4\$s\nStatus: %5\$s | Eligibility: %6\$s\nVerification: %7\$s | Deadline: %8\$s\nCountry (%9\$s): %10\$s\n\n%11\$s\n\nCatalog snapshot: %12\$s (hoangsvit/google-ai-offer-hub)",
        R.string.action_open_redeem to "Open Claim Page",
        R.string.action_open_terms to "Open Official Terms",
        R.string.action_scan_related_skus to "Scan Play SKUs",
    )
}
