package io.github.sheikhmehraann.onepeek

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfferRankingTest {
    private fun phase(
        amountMicros: Long,
        period: String,
        cycles: Int = 1,
        price: String = "INR",
    ) = OfferPhase(
        amountMicros = amountMicros,
        formattedPrice = price,
        billingPeriod = period,
        billingCycles = cycles,
    )

    @Test
    fun oneYearTrialEndsOnTheSameDayNextYear() {
        val phases = listOf(phase(0L, "P1Y"), phase(1_950_000_000L, "P1M", price = "INR1,950.00"))
        assertEquals(LocalDate.of(2027, 12, 8), OfferRanking.firstChargeDate(LocalDate.of(2026, 12, 8), phases))
    }

    @Test
    fun sixMonthsIsCalendarAccurateNotOneHundredEightyDays() {
        val phases = listOf(phase(0L, "P6M"), phase(399_000_000L, "P1M"))
        assertEquals(LocalDate.of(2027, 6, 8), OfferRanking.firstChargeDate(LocalDate.of(2026, 12, 8), phases))
    }

    @Test
    fun leapDayClampsToFebruaryTwentyEighth() {
        val phases = listOf(phase(0L, "P1Y"), phase(1_950_000_000L, "P1M"))
        assertEquals(LocalDate.of(2029, 2, 28), OfferRanking.firstChargeDate(LocalDate.of(2028, 2, 29), phases))
    }

    @Test
    fun cyclesMultiplyThePeriod() {
        val phases = listOf(phase(0L, "P1M", cycles = 3), phase(399_000_000L, "P1M"))
        assertEquals(LocalDate.of(2027, 3, 8), OfferRanking.firstChargeDate(LocalDate.of(2026, 12, 8), phases))
    }

    @Test
    fun paidOnlyHasNoFirstChargeDate() {
        val phases = listOf(phase(19_500_000_000L, "P1M"))
        assertNull(OfferRanking.firstChargeDate(LocalDate.of(2026, 12, 8), phases))
    }

    @Test
    fun renewalIsTheFirstPaidPhase() {
        val phases = listOf(phase(0L, "P1Y"), phase(1_950_000_000L, "P1M"))
        assertEquals(1_950_000_000L, OfferRanking.renewalMicros(phases))
        assertEquals("INR", OfferRanking.renewalLabel(phases))
    }

    @Test
    fun cheaperRenewalWinsWhenTrialLengthTies() {
        val facts = listOf(
            OfferRanking.FreeOfferFacts(365, 1_950_000_000L, "g1.2tb.ai.subs_variant", "12months-eft"),
            OfferRanking.FreeOfferFacts(365, 399_000_000L, "g1.play.helium", "eft-12mo"),
        )
        val ranked = facts.sortedWith(OfferRanking.freeOfferComparator())
        assertEquals("g1.play.helium", ranked.first().productId)
    }

    @Test
    fun longerTrialBeatsCheaperRenewal() {
        val facts = listOf(
            OfferRanking.FreeOfferFacts(30, 399_000_000L, "g1.play.helium", "eft-1mo"),
            OfferRanking.FreeOfferFacts(365, 1_950_000_000L, "g1.2tb.ai.subs_variant", "12months-eft"),
        )
        val ranked = facts.sortedWith(OfferRanking.freeOfferComparator())
        assertEquals("12months-eft", ranked.first().offerId)
    }
}
