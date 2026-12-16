package io.github.sheikhmehraann.onepeek

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HookDiagnosticsTest {
    @After
    fun tearDown() {
        HookDiagnostics.resetForTest()
    }

    @Test
    fun tracksInstalledAndFailedHooksAndFormatsDiagnosticsReport() {
        HookDiagnostics.setRuntime("universal-api82", "XposedBridge API 93")
        HookDiagnostics.recordHookInstalled("onepeek.activity.resume")
        HookDiagnostics.recordHookFailed("onepeek.bundle.details", "NoSuchMethodException")
        HookDiagnostics.recordActivityAttached("com.google.android.apps.subscriptions.red.main.MainActivity")
        HookDiagnostics.recordBillingCountry("in")
        HookDiagnostics.recordPlayCompatibility("52.1.26-31 (85212600) | SUBS=0 DETAILS=0 UPDATE=0")
        HookDiagnostics.recordScanSummary("Quick Scan: 2/2 batches OK | 28/28 SKUs, 14 products, 25 offers")
        HookDiagnostics.recordLastCheckout("g1.5tb.ai.12months_eft: code=0 (active=1)")

        assertEquals(listOf("onepeek.activity.resume"), HookDiagnostics.installedHooks())
        assertEquals(mapOf("onepeek.bundle.details" to "NoSuchMethodException"), HookDiagnostics.failedHooks())
        assertEquals("IN", HookDiagnostics.currentBillingCountry())

        val report = HookDiagnostics.formatReport(
            moduleVersion = "0.7.0-beta.1 (abc1234)",
            hostVersion = "1.336.1024043136 (682232)",
            maskedEffectiveAccount = "a***@gmail.com",
            maskedObservedAccount = "a***@gmail.com",
            observedSkuCount = 2,
            catalogSkuCount = 231,
        )
        assertTrue(report.contains("universal-api82"))
        assertTrue(report.contains("XposedBridge API 93"))
        assertTrue(report.contains("1.336.1024043136 (682232)"))
        assertTrue(report.contains("Play billing country: IN"))
        assertTrue(report.contains("Play Store compat: 52.1.26-31 (85212600) | SUBS=0 DETAILS=0 UPDATE=0"))
        assertTrue(report.contains("onepeek.activity.resume"))
        assertTrue(report.contains("onepeek.bundle.details: NoSuchMethodException"))
        assertTrue(report.contains("MainActivity"))
        assertTrue(report.contains("Last checkout: g1.5tb.ai.12months_eft: code=0 (active=1)"))

        HookDiagnostics.clearBillingCountry()
        assertNull(HookDiagnostics.currentBillingCountry())
    }

    @Test
    fun excludesBillingProxyAndGatewayActivitiesButAllowsMainActivity() {
        assertTrue(OverlayController.shouldAttachClassName("com.google.android.apps.subscriptions.red.main.MainActivity"))
        assertTrue(OverlayController.shouldAttachClassName("com.google.android.apps.subscriptions.red.settings.storage.StorageChangeActivity"))
        assertFalse(OverlayController.shouldAttachClassName("com.android.billingclient.api.ProxyBillingActivity"))
        assertFalse(OverlayController.shouldAttachClassName("com.android.billingclient.api.ProxyBillingActivityV2"))
        assertFalse(OverlayController.shouldAttachClassName("com.google.apps.tiktok.nav.gateway.GatewayActivity"))
        assertFalse(OverlayController.shouldAttachClassName("com.google.android.apps.subscriptions.red.sdk.TransparentGoogleOneSdkActivity"))
    }
}
