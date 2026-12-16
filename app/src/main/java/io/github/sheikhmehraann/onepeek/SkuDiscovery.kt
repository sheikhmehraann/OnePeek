package io.github.sheikhmehraann.onepeek

/**
 * Generated Google One SKU candidates ported from MaiHoku GoogleOneSkuDiscovery.
 * Names are guesses built from observed naming patterns; Play decides which exist.
 */
internal object SkuDiscovery {
    enum class Family { AI_PRO_DEEP_HUNT, AI_PRO_OEM_POOLS, ADDON_TRIALS_HUNT, ARCHIVE_SWEEP, ULTRA_PROMO_MATRIX, FREE_TRIAL, INTRO_PRICE }

    private val addonTrialBases = listOf(
        "g1.youtube_premium_individual_add_on",
        "g1.ytp_individual_add_on",
        "g1.youtube_premium_family_add_on",
        "g1.youtube_premium_lite_add_on",
        "g1.workspace_addon",
        "g1.home_premium",
        "g1.home_premium_advanced",
        "g1.health_premium",
        "g1.play.home",
        "g1.play.health",
        "g1.nest_aware",
        "g1.nest_aware_plus",
        "g1.fitbit_premium",
        "g1.play_pass",
        "g1.play.pass",
    )
    private val addonTrialPeriods = listOf("1month", "2months", "3months", "6months", "12months")

    private val aiProHuntBases = listOf(
        "g1.2tb.ai",
        "g1.2tb.ai.annual",
        "g1.5tb.ai",
        "g1.ai.2tb",
        "g1.play.2tb.ai",
        "g1.helium",
        "g1.helium.annual",
        "g1.play.helium",
    )
    private val aiProHuntPeriods = listOf("1month", "2months", "3months", "4months", "6months", "9months", "12months")
    private val aiProHuntDiscounts = listOf(95, 90, 85, 80, 75, 70, 60, 50)

    private val sweepSizes = listOf("30gb", "100gb", "200gb", "2tb", "5tb", "10tb", "20tb", "30tb", "helium")
    private val sweepSuffixes = listOf(
        "", ".annual", ".v2", ".ai", ".ai.annual", ".ai.subs_variant", ".subs_variant",
        ".1month_eft", ".3months_eft", ".6months_eft", ".12months_eft",
        ".1month_eft.wb", ".3months_ip_90p", ".3months_ip_85p", ".3months_ip_80p",
        ".3months_ip_75p", ".3months_ip_90p.acq", ".3months_ip_85p.acq", ".3months_ip_83p.acq",
        ".3months_ip_75p.acq",
    )
    private val ultraMatrixBases = listOf(
        "g1.20tb", "g1.20tb.v2", "g1.30tb", "g1.play.20tb", "g1.ai.pro",
        "g1.play.ai.pro", "g1.30tb.ai", "g1.20tb.ai", "g1.ai.ultra", "g1.play.ai.ultra",
    )
    private val ultraMatrixDiscounts = listOf(
        "40p", "45p", "50p", "55p", "60p", "65p", "70p", "75p", "80p", "83p", "85p", "88p", "90p", "95p", "97p", "100p",
    )

    private val tiers = listOf(
        "2tb.ai", "play.2tb.ai", "2tb.ai.subs_variant", "5tb.ai", "ai.pro",
        "20tb", "20tb.ai", "20tb.ai.subs_variant", "20tb.v2",
        "30tb", "30tb.ai", "30tb.ai.subs_variant", "30tb.v2",
        "ai.ultra", "ai.ultra.subs_variant", "ultra", "ultra.subs_variant",
        "play.20tb", "play.30tb", "play.ai.ultra", "play.ai.pro",
        "30gb", "100gb", "200gb", "helium", "play.helium", "2tb", "5tb", "10tb",
        "30gb.annual", "100gb.annual", "200gb.annual", "2tb.annual", "helium.annual",
    )
    private val periods = listOf(
        "1month", "2months", "3months", "4months", "6months", "9months",
        "12months", "15months", "18months", "24months",
        "1mo", "3mo", "6mo", "12mo", "1year",
        "30days", "90days", "180days", "365days", "540days", "730days",
    )
    private val discountPeriods = listOf("1month", "2months", "3months", "6months", "9months", "12months", "18months", "24months")
    private val discounts = listOf(40, 50, 55, 60, 65, 70, 75, 80, 83, 85, 88, 90, 92, 95, 97, 98, 99)
    private val paidSuffixes = listOf("", ".acq", ".wb", ".sep")
    private val fixedPriceTiers = listOf("100gb", "200gb", "2tb", "30gb")
    private val fixedPrices = listOf("0.49", "0.99", "1.49", "2.49", "4.99")
    private val priorityTiers = listOf("ai.ultra", "ai.pro", "play.20tb", "play.ai.pro", "20tb", "30tb")
    private val priorityDiscounts = listOf(75, 80, 85, 90)

    private fun priorityFree() = sequence {
        for (tier in priorityTiers) {
            val root = "g1.$tier"
            yield(root)
            yield("$root.annual")
            yield("$root.1month_eft")
            yield("$root.1month_eft.acq")
            yield("$root.12months_eft")
        }
    }

    private fun priorityPaid() = sequence {
        for (tier in priorityTiers) {
            for (discount in priorityDiscounts) yield("g1.$tier.3months_ip_${discount}p.acq")
        }
    }

    private fun free() = sequence {
        for (tier in tiers) {
            for (period in periods) {
                val root = "g1.$tier."
                yield(root + period + "_eft")
                yield(root + period + "_eft.acq")
                yield(root + period + "_trial")
                yield(root + period + "_free")
                yield(root + period + "_intro")
                yield(root + period + "_promo")
                yield(root + period)
                yield(root + period + ".acq")
                yield(root + period + ".wb")
                yield(root + "eft_" + period)
                yield(root + "trial_" + period)
            }
        }
    }

    private fun paid() = sequence {
        for (tier in tiers) {
            for (period in discountPeriods) {
                for (discount in discounts) {
                    val root = "g1.$tier.${period}_ip_${discount}p"
                    for (suffix in paidSuffixes) yield(root + suffix)
                }
            }
        }
        for (tier in fixedPriceTiers) {
            for (period in listOf("1month", "3months", "6months", "12months")) {
                for (price in fixedPrices) yield("g1.$tier.${period}_ip.$price")
            }
        }
    }

    private fun aiProDeepHunt() = sequence {
        for (base in aiProHuntBases) {
            for (period in aiProHuntPeriods) {
                for (pct in aiProHuntDiscounts) {
                    val root = "$base.${period}_ip_${pct}p"
                    yield(root)
                    yield("$root.acq")
                    yield("$root.wb")
                }
                val eft = "$base.${period}_eft"
                yield(eft)
                yield("$eft.acq")
                yield("$eft.wb")
                for (n in 1..5) yield("$eft.$n")
            }
        }
    }

    private fun aiProOemPools() = sequence {
        for (n in 1..20) yield("g1.2tb.ai.12months_eft.$n")
        for (n in 1..26) yield("g1.2tb.ai.6months_eft.$n")
        for (n in 1..30) yield("g1.2tb.ai.3months_eft.$n")
        for (n in 1..10) yield("g1.2tb.ai.4months_eft.$n")
        for (n in 1..10) yield("g1.2tb.ai.2months_eft.$n")
        for (n in 1..10) yield("g1.2tb.ai.1month_eft.$n")
    }

    private fun addonTrialsHunt() = sequence {
        for (base in addonTrialBases) {
            yield(base)
            for (period in addonTrialPeriods) {
                val eft = "$base.${period}_eft"
                yield(eft)
                yield("$eft.acq")
                yield("$eft.wb")
            }
        }
    }

    private fun archiveSweep() = sequence {
        for (size in sweepSizes) {
            for (suffix in sweepSuffixes) yield("g1.$size$suffix")
        }
        for (size in listOf("2tb", "5tb", "10tb", "20tb", "30tb")) {
            for (period in listOf("1month", "3month", "6month", "12month")) yield("g1.play.$size.$period")
        }
    }

    private fun ultraPromoMatrix() = sequence {
        for (base in ultraMatrixBases) {
            for (discount in ultraMatrixDiscounts) {
                yield("$base.3months_ip_$discount.acq")
                yield("$base.3months_ip_$discount")
            }
        }
    }

    /** Generated names not already in [known], priority patterns first. */
    fun candidates(family: Family, known: Collection<String>): List<String> {
        val knownSet = known.toHashSet()
        val generated = when (family) {
            Family.AI_PRO_DEEP_HUNT -> aiProDeepHunt()
            Family.AI_PRO_OEM_POOLS -> aiProOemPools()
            Family.ADDON_TRIALS_HUNT -> addonTrialsHunt()
            Family.ARCHIVE_SWEEP -> archiveSweep()
            Family.ULTRA_PROMO_MATRIX -> ultraPromoMatrix()
            Family.FREE_TRIAL -> priorityFree() + free()
            Family.INTRO_PRICE -> priorityPaid() + paid()
        }
        return generated.filter { it !in knownSet }.distinct().toList()
    }
}
