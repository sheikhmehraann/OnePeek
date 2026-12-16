package io.github.sheikhmehraann.onepeek

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountHintTest {
    @After
    fun tearDown() {
        AccountHint.resetForTest()
    }

    @Test
    fun sanitizesAndMasksAccountEmails() {
        assertEquals("alice@gmail.com", AccountHint.sanitizeAccount("  alice@gmail.com  "))
        assertNull(AccountHint.sanitizeAccount(""))
        assertNull(AccountHint.sanitizeAccount("not-an-email"))
        assertNull(AccountHint.sanitizeAccount("@gmail.com"))
        assertNull(AccountHint.sanitizeAccount("alice@"))
        assertNull(AccountHint.sanitizeAccount("alice smith@gmail.com"))

        assertEquals("a***@gmail.com", AccountHint.mask("alice@gmail.com"))
        assertEquals("***", AccountHint.mask("invalid"))
    }

    @Test
    fun prefersManualSelectionOverObservedGoogleOneAccount() {
        assertNull(AccountHint.effectiveAccount)
        assertTrue(AccountHint.recordObserved("first@gmail.com"))
        assertFalse(AccountHint.recordObserved("first@gmail.com"))
        assertEquals("first@gmail.com", AccountHint.observedAccount)
        assertEquals("first@gmail.com", AccountHint.effectiveAccount)

        AccountHint.setSelectedForTest("second@gmail.com")
        assertEquals("second@gmail.com", AccountHint.selectedAccount)
        assertEquals("second@gmail.com", AccountHint.effectiveAccount)

        AccountHint.setSelectedForTest(null)
        assertNull(AccountHint.selectedAccount)
        assertEquals("first@gmail.com", AccountHint.effectiveAccount)
    }

    @Test
    fun identifiesModuleBillingVersionWritesOnly() {
        assertTrue(AccountHint.isModuleBillingVersionWrite("playBillingLibraryVersion", "9.1.0"))
        assertFalse(AccountHint.isModuleBillingVersionWrite("playBillingLibraryVersion", "9.2.1"))
        assertFalse(AccountHint.isModuleBillingVersionWrite("otherKey", "9.1.0"))
    }

    @Test
    fun supportsPlayDefaultNoOverrideModeWithoutDroppingObservedAccount() {
        assertTrue(AccountHint.recordObserved("observed@gmail.com"))
        assertEquals("observed@gmail.com", AccountHint.effectiveAccount)
        assertFalse(AccountHint.isPlayDefaultMode)

        AccountHint.setSelectedForTest(AccountHint.MODE_PLAY_DEFAULT)
        assertTrue(AccountHint.isPlayDefaultMode)
        assertNull(AccountHint.effectiveAccount)
        assertEquals("observed@gmail.com", AccountHint.observedAccount)

        AccountHint.setSelectedForTest(null)
        assertFalse(AccountHint.isPlayDefaultMode)
        assertEquals("observed@gmail.com", AccountHint.effectiveAccount)
    }

    @Test
    fun suppressesObservedAccountInjectionDuringTrialStackUnlessManuallyPinned() {
        assertTrue(AccountHint.recordObserved("googleone@gmail.com"))
        assertEquals("googleone@gmail.com", AccountHint.resolveInjectionAccount())

        AccountHint.setAutoInjectionSuppressed(true)
        assertTrue(AccountHint.isAutoInjectionSuppressed)
        assertNull(AccountHint.resolveInjectionAccount())

        AccountHint.setSelectedForTest("pinned@gmail.com")
        assertEquals("pinned@gmail.com", AccountHint.resolveInjectionAccount())

        AccountHint.setSelectedForTest(AccountHint.MODE_PLAY_DEFAULT)
        assertNull(AccountHint.resolveInjectionAccount())

        AccountHint.setSelectedForTest(null)
        assertNull(AccountHint.resolveInjectionAccount())

        AccountHint.setAutoInjectionSuppressed(false)
        assertEquals("googleone@gmail.com", AccountHint.resolveInjectionAccount())
    }

    @Test
    fun extractsKnownDeviceAccountFromOneGoogleDiscDescription() {
        val known = listOf("First@gmail.com", "second.user@gmail.com")
        assertEquals(
            "second.user@gmail.com",
            AccountHint.extractKnownAccount(
                "Signed in as Mehran Second.User@gmail.com. Account and settings.",
                known,
            ),
        )
        assertNull(
            AccountHint.extractKnownAccount(
                "Signed in as Guest other@example.com",
                known,
            ),
        )
        assertEquals(
            "fallback@gmail.com",
            AccountHint.extractKnownAccount(
                "Google Account: Name (fallback@gmail.com)",
                emptyList(),
            ),
        )
        assertNull(AccountHint.extractKnownAccount("Account and settings.", known))
    }

    @Test
    fun usesSingleAccountFallbackOnlyWhenExactlyOneGoogleAccountExists() {
        assertNull(AccountHint.singleAccountFallback(emptyList()))
        assertNull(AccountHint.singleAccountFallback(listOf("", "not-an-email")))
        assertEquals("only@gmail.com", AccountHint.singleAccountFallback(listOf(" only@gmail.com ")))
        assertEquals(
            "Only@gmail.com",
            AccountHint.singleAccountFallback(listOf("Only@gmail.com", "only@gmail.com")),
        )
        assertNull(AccountHint.singleAccountFallback(listOf("first@gmail.com", "second@gmail.com")))
    }

    @Test
    fun extractsKnownGoogleAccountFromHostSharedPrefsXml() {
        val known = listOf("first@gmail.com", "active.india@gmail.com")
        val xml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <string name="other_key">not-an-account</string>
                <string name="selected_account_name">Active.India@gmail.com</string>
            </map>
        """.trimIndent()
        assertEquals("active.india@gmail.com", AccountHint.extractAccountFromPrefsXml(xml, known))
        assertNull(AccountHint.extractAccountFromPrefsXml("<map><string name=\"account_name\">unknown@example.com</string></map>", known))
    }
}
