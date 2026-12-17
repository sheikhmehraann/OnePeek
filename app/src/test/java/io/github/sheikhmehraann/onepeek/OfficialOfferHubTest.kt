package io.github.sheikhmehraann.onepeek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialOfferHubTest {
    @Test
    fun catalogEntriesAreUniqueAndHaveValidHttpsUrls() {
        val offers = OfficialOfferHub.offers
        assertEquals(36, offers.size)
        assertEquals(offers.size, offers.map { it.id }.distinct().size)
        for (offer in offers) {
            assertTrue("blank title for ${offer.id}", offer.title.isNotBlank())
            assertTrue("blank partner for ${offer.id}", offer.partner.isNotBlank())
            assertTrue("invalid sourceUrl for ${offer.id}", offer.sourceUrl.startsWith("https://"))
            offer.redeemUrl?.let { url ->
                assertTrue("invalid redeemUrl for ${offer.id}", url.startsWith("https://"))
            }
            assertTrue("blank notes for ${offer.id}", offer.notes.isNotBlank())
        }
    }

    @Test
    fun studentFilterExposesOneGoogleAiStudentPortalAndPlaySkus() {
        val studentOffers = OfficialOfferHub.filterOffers(OfferHubFilter.STUDENT, "IN")
        assertEquals(4, studentOffers.size)
        assertTrue(studentOffers.all { it.redeemUrl == OfficialOfferHub.STUDENT_OFFER_URL })
        assertTrue(studentOffers.all { it.relatedPlaySkus.isNotEmpty() })
        assertEquals("students-plus", studentOffers.first().id)

        val usStudentOffers = OfficialOfferHub.filterOffers(OfferHubFilter.STUDENT, "US")
        assertEquals("students", usStudentOffers.first().id)
        assertTrue("g1.play.2tb.ai.student" in OfficialOfferHub.studentPlaySkus)
        assertTrue("g1.play.helium.student" in OfficialOfferHub.studentPlaySkus)
    }

    @Test
    fun filtersByCountryAndAiProFreeCorrectly() {
        val indiaIds = OfficialOfferHub.filterOffers(OfferHubFilter.MY_COUNTRY, "IN").map { it.id }.toSet()
        assertTrue("students-plus" in indiaIds)
        assertTrue("internshala-india-2026" in indiaIds)
        assertTrue("pixel11pro" in indiaIds)
        assertTrue("samsung" in indiaIds)
        assertTrue("xiaomi" in indiaIds)
        assertTrue("oneplus" in indiaIds)
        assertTrue("vivo" in indiaIds)
        assertTrue("asus" in indiaIds)
        assertTrue("chromebook-plus" in indiaIds)
        assertTrue("lennys" in indiaIds)
        assertTrue("google-one-targeted-trial" in indiaIds)
        assertFalse("students" in indiaIds)
        assertFalse("tmobile-tmix-pro-us" in indiaIds)
        assertFalse("verizon" in indiaIds)

        val usIds = OfficialOfferHub.filterOffers(OfferHubFilter.MY_COUNTRY, "US").map { it.id }.toSet()
        assertTrue("students" in usIds)
        assertTrue("tmobile-tmix-pro-us" in usIds)
        assertTrue("verizon" in usIds)
        assertTrue("galaxy-tab-s12-us" in usIds)
        assertFalse("students-plus" in usIds)
        assertFalse("internshala-india-2026" in usIds)

        // Canada is excluded from the global non-US student promo.
        val caIds = OfficialOfferHub.filterOffers(OfferHubFilter.MY_COUNTRY, "CA").map { it.id }.toSet()
        assertFalse("students-plus" in caIds)
        assertFalse("students" in caIds)

        val aiProFree = OfficialOfferHub.filterOffers(OfferHubFilter.AI_PRO_FREE, "IN")
        assertTrue(aiProFree.isNotEmpty())
        assertTrue(aiProFree.all { it.isAiPro && it.freeOffer && it.status == OfferHubStatus.ACTIVE })
    }
}
