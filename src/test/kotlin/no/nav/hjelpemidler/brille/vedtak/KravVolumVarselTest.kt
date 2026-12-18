package no.nav.hjelpemidler.brille.vedtak

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import no.nav.hjelpemidler.brille.sats.SatsType
import no.nav.hjelpemidler.brille.test.AbstractStoreTest
import no.nav.hjelpemidler.brille.vilkarsvurdering.Vilkårsvurdering
import no.nav.hjelpemidler.brille.virksomhet.Virksomhet
import no.nav.hjelpemidler.nare.regel.Regelevaluering
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.LocalDate
import java.time.LocalDateTime

class KravVolumVarselTest : AbstractStoreTest() {
    @ParameterizedTest
    @CsvSource(
        "1, false",
        "100, false",
        "101, true",
        "102, false",
        "110, false",
        "111, true",
        "130, false",
        "131, true",
        "171, true",
        "251, true",
        "252, false",
    )
    fun `varsler når antall krav krysser et nytt backoff-nivå`(antall: Int, forventet: Boolean) {
        KravVolumVarsel.skalVarsle(antall) shouldBe forventet
    }

    @Test
    fun `teller bare krav for virksomheten innenfor vinduet`() = runTest {
        val nå = LocalDateTime.now()
        val orgnr = "912345671"
        lagreVirksomhet(orgnr)
        lagreVedtak(orgnr, nå.minusHours(1))
        lagreVedtak(orgnr, nå.minusHours(23))
        lagreVedtak(orgnr, nå.minusHours(25))

        transaction {
            kravVolumStore.låsForOrgnr(orgnr)
            kravVolumStore.tellKravSiden(orgnr, nå.minus(KravVolumVarsel.VINDU))
        } shouldBe 2
    }

    private suspend fun lagreVirksomhet(orgnr: String) = transaction {
        virksomhetStore.lagreVirksomhet(
            Virksomhet(
                orgnr = orgnr,
                kontonr = "55718628081",
                epost = "test@test",
                fnrInnsender = "27121346261",
                navnInnsender = "",
                aktiv = true,
            ),
        )
    }

    private suspend fun lagreVedtak(orgnr: String, opprettet: LocalDateTime) = transaction {
        val sats = SatsType.SATS_1
        val dato = LocalDate.now()
        vedtakStore.lagreVedtak(
            Vedtak(
                fnrBarn = "12345678910",
                fnrInnsender = "27121346261",
                navnInnsender = "Test",
                orgnr = orgnr,
                butikkId = null,
                bestillingsdato = dato,
                brillepris = sats.beløp(dato).toBigDecimal(),
                bestillingsreferanse = "test",
                vilkårsvurdering = Vilkårsvurdering("test", Regelevaluering.ja("test")),
                behandlingsresultat = Behandlingsresultat.INNVILGET,
                sats = sats,
                satsBeløp = sats.beløp(dato),
                satsBeskrivelse = sats.beskrivelse,
                beløp = sats.beløp(dato).toBigDecimal(),
                kilde = KravKilde.KRAV_APP,
                avsendersystemOrgNr = null,
                opprettet = opprettet,
            ),
        )
    }
}
