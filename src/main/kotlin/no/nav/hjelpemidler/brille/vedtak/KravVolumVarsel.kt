package no.nav.hjelpemidler.brille.vedtak

import java.time.Duration

/**
 * Varsling når en virksomhet sender inn mange krav i et flytende 24-timersvindu. Krav stoppes ikke.
 *
 * Eksponentiell backoff: nivå k nås når antall krav overstiger `GRENSE + STEG * (2^k - 1)`,
 * dvs. ved krav nr. 101, 111, 131, 171, 251, 411, ... Det varsles når et krav løfter antallet til et nytt nivå.
 */
object KravVolumVarsel {
    const val GRENSE = 100
    const val STEG = 10
    val VINDU: Duration = Duration.ofHours(24)

    fun varselnivå(antall: Int): Int? {
        if (antall <= GRENSE) return null
        var nivå = 0
        while (antall > GRENSE + STEG * ((1L shl (nivå + 1)) - 1)) nivå++
        return nivå
    }

    /** [antall] inkluderer kravet som nettopp ble lagt til. */
    fun skalVarsle(antall: Int): Boolean {
        val nivå = varselnivå(antall) ?: return false
        return nivå != varselnivå(antall - 1)
    }

    fun melding(orgnr: String, antall: Int): String =
        "Virksomhet orgnr=$orgnr har sendt inn $antall krav siste 24 timer (grense: $GRENSE)."
}
