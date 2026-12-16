package io.github.sheikhmehraann.onepeek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkuDiscoveryTest {
    private val skuPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

    @Test
    fun generatesDistinctValidCandidatesExcludingKnownSkus() {
        val known = SkuCatalog.allSkus()
        for (family in SkuDiscovery.Family.values()) {
            val list = SkuDiscovery.candidates(family, known)
            assertTrue(list.isNotEmpty())
            assertEquals(list.size, list.toSet().size)
            assertTrue(list.all { skuPattern.matches(it) && it.startsWith("g1.") })
            assertFalse(list.any { it in known })
        }
    }

    @Test
    fun putsPriorityPatternsFirst() {
        assertEquals("g1.ai.ultra", SkuDiscovery.candidates(SkuDiscovery.Family.FREE_TRIAL, emptyList()).first())
        assertEquals(
            "g1.ai.ultra.3months_ip_75p.acq",
            SkuDiscovery.candidates(SkuDiscovery.Family.INTRO_PRICE, emptyList()).first(),
        )
        assertTrue(SkuDiscovery.candidates(SkuDiscovery.Family.AI_PRO_DEEP_HUNT, SkuCatalog.allSkus()).isNotEmpty())
        assertTrue(SkuDiscovery.candidates(SkuDiscovery.Family.AI_PRO_OEM_POOLS, SkuCatalog.allSkus()).contains("g1.2tb.ai.12months_eft.20"))
        assertTrue(SkuDiscovery.candidates(SkuDiscovery.Family.ADDON_TRIALS_HUNT, SkuCatalog.allSkus()).contains("g1.youtube_premium_individual_add_on.6months_eft"))
        assertTrue(SkuDiscovery.candidates(SkuDiscovery.Family.ARCHIVE_SWEEP, SkuCatalog.allSkus()).isNotEmpty())
        assertTrue(SkuDiscovery.candidates(SkuDiscovery.Family.ULTRA_PROMO_MATRIX, SkuCatalog.allSkus()).isNotEmpty())
    }
}
