package io.github.sheikhmehraann.onepeek

import java.util.Collections

internal object HookDiagnostics {
    @Volatile
    private var flavor: String = "unknown"

    @Volatile
    private var framework: String = "unknown"

    @Volatile
    private var lastActivity: String? = null

    @Volatile
    private var attachedCount: Int = 0

    @Volatile
    private var lastScan: String? = null

    @Volatile
    private var lastCheckout: String? = null

    @Volatile
    private var lastLaunchTrace: String? = null

    @Volatile
    private var billingCountry: String? = null

    @Volatile
    private var playCompatibility: String? = null

    private val installed = Collections.synchronizedSet(LinkedHashSet<String>())
    private val failed = Collections.synchronizedMap(LinkedHashMap<String, String>())

    fun setRuntime(flavorName: String, frameworkInfo: String) {
        flavor = flavorName
        framework = frameworkInfo
    }

    fun recordHookInstalled(id: String) {
        failed.remove(id)
        installed.add(id)
    }

    fun recordHookFailed(id: String, reason: String) {
        failed[id] = reason
    }

    fun recordActivityAttached(activityName: String) {
        lastActivity = activityName
        attachedCount += 1
    }

    fun recordScanSummary(summary: String) {
        lastScan = summary
    }

    fun recordLastCheckout(summary: String) {
        lastCheckout = summary
    }

    fun recordLastLaunchTrace(trace: String) {
        lastLaunchTrace = trace
    }

    fun recordBillingCountry(countryCode: String?) {
        val clean = countryCode?.trim()?.uppercase().orEmpty()
        if (clean.isNotEmpty()) {
            billingCountry = clean
        }
    }

    fun clearBillingCountry() {
        billingCountry = null
    }

    fun currentBillingCountry(): String? = billingCountry

    fun recordPlayCompatibility(summary: String?) {
        val clean = summary?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            playCompatibility = clean
        }
    }

    fun installedHooks(): List<String> = synchronized(installed) { installed.toList() }

    fun failedHooks(): Map<String, String> = synchronized(failed) { LinkedHashMap(failed) }

    fun formatReport(
        moduleVersion: String,
        hostVersion: String,
        maskedEffectiveAccount: String,
        maskedObservedAccount: String,
        observedSkuCount: Int,
        catalogSkuCount: Int,
    ): String = buildString {
        append("OnePeek Diagnostics\n")
        append("Module: $moduleVersion ($flavor)\n")
        append("Framework: $framework\n")
        append("Host app: $hostVersion\n")
        append("Active account: $maskedEffectiveAccount\n")
        append("Observed Google One account: $maskedObservedAccount\n")
        billingCountry?.let { append("Play billing country: $it\n") }
        playCompatibility?.let { append("Play Store compat: $it\n") }
        append("Catalog SKUs: $catalogSkuCount (Live captured: $observedSkuCount)\n")
        append("Attached activities: $attachedCount")
        lastActivity?.let { append(" (last: ${it.substringAfterLast('.')})") }
        append('\n')
        val ok = installedHooks()
        val bad = failedHooks()
        append("Installed hooks (${ok.size}): ${if (ok.isEmpty()) "none" else ok.joinToString(", ")}\n")
        if (bad.isNotEmpty()) {
            append("Failed hooks (${bad.size}):\n")
            for ((hookId, reason) in bad) {
                append("- $hookId: $reason\n")
            }
        }
        lastScan?.let {
            append("Last scan: $it\n")
        }
        lastCheckout?.let {
            append("Last checkout: $it\n")
        }
        lastLaunchTrace?.let {
            append("Last launch trace: $it\n")
        }
    }

    internal fun resetForTest() {
        flavor = "unknown"
        framework = "unknown"
        lastActivity = null
        attachedCount = 0
        lastScan = null
        lastCheckout = null
        lastLaunchTrace = null
        billingCountry = null
        playCompatibility = null
        installed.clear()
        failed.clear()
    }
}
