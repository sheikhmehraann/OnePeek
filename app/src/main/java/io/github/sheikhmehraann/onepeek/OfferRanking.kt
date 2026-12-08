package io.github.sheikhmehraann.onepeek

import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Ranking and date math for free-trial offers.
 *
 * Play bills P1Y/P6M as calendar periods, so "365 days" and "1 year" land on
 * different dates. Ranking uses day counts for comparison, but the date shown
 * to the user is computed from the calendar periods so it matches the
 * "Starting <date>" line Play prints in the checkout sheet.
 */
internal object OfferRanking {
    private val periodRegex = Regex("^P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)W)?(?:(\\d+)D)?$")
    private val displayFormat = DateTimeFormatter.ofPattern("d MMM yyyy")

    data class FreeOfferFacts(
        val freeDays: Int,
        val renewalMicros: Long,
        val productId: String,
        val offerId: String,
    )

    /** First paid phase amount; MAX_VALUE keeps paid-only or renewal-less offers last. */
    fun renewalMicros(phases: List<OfferPhase>): Long =
        phases.firstOrNull { it.amountMicros > 0L }?.amountMicros ?: Long.MAX_VALUE

    fun renewalLabel(phases: List<OfferPhase>): String =
        phases.firstOrNull { it.amountMicros > 0L }?.formattedPrice.orEmpty()

    /** Date of the first charge, summing the zero-price phases as calendar periods. */
    fun firstChargeDate(start: LocalDate, phases: List<OfferPhase>): LocalDate? {
        var date = start
        var freePhases = 0
        for (phase in phases) {
            if (phase.amountMicros != 0L) break
            val match = periodRegex.matchEntire(phase.billingPeriod.trim()) ?: return null
            val years = match.groupValues[1].toIntOrNull() ?: 0
            val months = match.groupValues[2].toIntOrNull() ?: 0
            val weeks = match.groupValues[3].toIntOrNull() ?: 0
            val days = match.groupValues[4].toIntOrNull() ?: 0
            if (years + months + weeks + days == 0) return null
            val cycles = if (phase.billingCycles > 0) phase.billingCycles else 1
            repeat(cycles) {
                date = date
                    .plusYears(years.toLong())
                    .plusMonths(months.toLong())
                    .plusWeeks(weeks.toLong())
                    .plusDays(days.toLong())
            }
            freePhases++
        }
        return if (freePhases == 0) null else date
    }

    fun firstChargeLabel(start: LocalDate, phases: List<OfferPhase>): String? =
        firstChargeDate(start, phases)?.format(displayFormat)

    /**
     * Longest free window first, then the cheaper renewal, then a stable
     * product/offer order so equal offers never shuffle between scans.
     */
    fun freeOfferComparator(): Comparator<FreeOfferFacts> =
        compareByDescending<FreeOfferFacts> { it.freeDays }
            .thenBy { it.renewalMicros }
            .thenBy { it.productId }
            .thenBy { it.offerId }
}
