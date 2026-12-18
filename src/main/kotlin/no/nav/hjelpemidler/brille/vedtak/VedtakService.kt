package no.nav.hjelpemidler.brille.vedtak

import io.github.oshai.kotlinlogging.KotlinLogging
import no.nav.hjelpemidler.brille.db.DatabaseContext
import no.nav.hjelpemidler.brille.db.transaction
import no.nav.hjelpemidler.brille.kafka.KafkaService
import no.nav.hjelpemidler.brille.medlemskap.MedlemskapResultatResultat
import no.nav.hjelpemidler.brille.sats.SatsKalkulator
import no.nav.hjelpemidler.brille.slack.Slack
import no.nav.hjelpemidler.brille.vilkarsvurdering.Vilkårsgrunnlag
import no.nav.hjelpemidler.brille.vilkarsvurdering.VilkårsvurderingException
import no.nav.hjelpemidler.brille.vilkarsvurdering.VilkårsvurderingService
import no.nav.hjelpemidler.configuration.Environment
import no.nav.hjelpemidler.logging.teamInfo
import no.nav.hjelpemidler.nare.regel.Regelutfall
import java.math.RoundingMode
import java.time.LocalDateTime

private val log = KotlinLogging.logger {}

class VedtakService(
    val databaseContext: DatabaseContext,
    private val vilkårsvurderingService: VilkårsvurderingService,
    private val kafkaService: KafkaService,
    private val varsle: suspend (String) -> Unit = { Slack.post(it) },
) {
    suspend fun lagVedtak(
        fnrInnsender: String,
        navnInnsender: String,
        navnBarn: String,
        krav: KravDto,
        kilde: KravKilde,
        avsendersystemOrgNr: String? = null,
    ): Vedtak<Vilkårsgrunnlag> {
        val vilkårsgrunnlag = krav.vilkårsgrunnlag
        val vilkårsvurdering = vilkårsvurderingService.vurderVilkår(
            vilkårsgrunnlag.fnrBarn,
            vilkårsgrunnlag.brilleseddel,
            vilkårsgrunnlag.bestillingsdato,
        )

        if (vilkårsvurdering.utfall != Regelutfall.JA) {
            log.teamInfo {
                "Vilkårsvurderingen ga uventet resultat:\n${vilkårsvurdering.toJson()}"
            }
            if (Environment.current.isProd) {
                throw VilkårsvurderingException("Vilkårsvurderingen ga uventet resultat")
            }
        }
        val sats = SatsKalkulator(vilkårsgrunnlag.brilleseddel).kalkuler()
        val satsBeløp = sats.beløp(vilkårsgrunnlag.bestillingsdato)

        // Rund av BigDecimal verdier til nærmeste hele øre
        val brillepris = vilkårsgrunnlag.brillepris.setScale(2, RoundingMode.HALF_UP)
        val beløp = minOf(satsBeløp.toBigDecimal().setScale(2, RoundingMode.HALF_UP), brillepris)

        val (vedtak, antallKravIVindu) = transaction(databaseContext) { ctx ->
            val vedtak = ctx.vedtakStore.lagreVedtak(
                Vedtak(
                    fnrBarn = vilkårsgrunnlag.fnrBarn,
                    fnrInnsender = fnrInnsender,
                    navnInnsender = navnInnsender,
                    orgnr = vilkårsgrunnlag.orgnr,
                    butikkId = vilkårsgrunnlag.butikkId,
                    bestillingsdato = vilkårsgrunnlag.bestillingsdato,
                    brillepris = brillepris,
                    bestillingsreferanse = krav.bestillingsreferanse,
                    vilkårsvurdering = vilkårsvurdering,
                    behandlingsresultat = Behandlingsresultat.INNVILGET,
                    sats = sats,
                    satsBeløp = satsBeløp,
                    satsBeskrivelse = sats.beskrivelse,
                    beløp = beløp,
                    kilde = kilde,
                    avsendersystemOrgNr = avsendersystemOrgNr,
                ),
            )
            ctx.vedtakStore.lagreVedtakIKø(vedtak.id, vedtak.opprettet)
            kafkaService.vedtakFattet(krav = krav, vedtak = vedtak, navnBarn = navnBarn)
            // Låsen holdes til commit, så samtidige krav for samme orgnr telles i rekkefølge og ingen nivåer hoppes over.
            ctx.kravVolumStore.låsForOrgnr(vedtak.orgnr)
            val antallKravIVindu = ctx.kravVolumStore.tellKravSiden(
                vedtak.orgnr,
                vedtak.opprettet.minus(KravVolumVarsel.VINDU),
            )
            vedtak to antallKravIVindu
        }

        kotlin.runCatching {
            if (vilkårsvurdering.grunnlag.medlemskapResultat.resultat == MedlemskapResultatResultat.JA) {
                kafkaService.medlemskapFolketrygdenBevist(vilkårsgrunnlag.fnrBarn, vedtak.id)
            } else if (vilkårsvurdering.grunnlag.medlemskapResultat.resultat == MedlemskapResultatResultat.UAVKLART) {
                kafkaService.medlemskapFolketrygdenAntatt(vilkårsgrunnlag.fnrBarn, vedtak.id)
            }
        }.getOrElse { cause ->
            // Statistikk, ikke viktig nok til å kaste akkurat her siden vedtaket er opprettet
            log.error(cause) { "Kunne ikke opprette statistikk, kafka kastet exception" }
        }

        if (KravVolumVarsel.skalVarsle(antallKravIVindu)) {
            log.info { "Virksomhet orgnr=${vedtak.orgnr} har sendt inn $antallKravIVindu krav siste 24 timer, varsler" }
            varsle(KravVolumVarsel.melding(vedtak.orgnr, antallKravIVindu))
        }

        return vedtak
    }

    suspend fun hentVedtakForUtbetaling(opprettet: LocalDateTime): List<Vedtak<Vilkårsgrunnlag>> {
        return transaction(databaseContext) { ctx ->
            ctx.vedtakStore.hentVedtakForUtbetaling(opprettet)
        }
    }

    suspend fun hentVedtak(vedtakId: Long): Vedtak<Vilkårsgrunnlag>? {
        return transaction(databaseContext) { ctx ->
            ctx.vedtakStore.hentVedtak(vedtakId)
        }
    }

    suspend fun hentVedtakForBruker(fnr: String) = transaction(databaseContext) { ctx ->
        ctx.vedtakStore.hentVedtakForBarn(fnr)
    }

    suspend fun fjernFraVedTakKø(vedtakList: List<Vedtak<*>>) {
        return transaction(databaseContext) { ctx ->
            vedtakList.forEach {
                ctx.vedtakStore.fjernFraVedTakKø(it.id)
            }
        }
    }

    suspend fun fjernFraVedTakKø(vedtak: Vedtak<*>) {
        return transaction(databaseContext) { ctx ->
            ctx.vedtakStore.fjernFraVedTakKø(vedtak.id)
        }
    }

    suspend fun hentAntallVedtakIKø(): Int {
        return transaction(databaseContext) { ctx ->
            ctx.vedtakStore.hentAntallVedtakIKø()
        }
    }
}
