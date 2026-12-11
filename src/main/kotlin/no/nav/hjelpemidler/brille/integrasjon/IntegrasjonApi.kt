package no.nav.hjelpemidler.brille.integrasjon

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import no.nav.hjelpemidler.brille.admin.AdminService
import no.nav.hjelpemidler.brille.audit.AuditService
import no.nav.hjelpemidler.brille.avtale.AvtaleService
import no.nav.hjelpemidler.brille.db.DatabaseContext
import no.nav.hjelpemidler.brille.db.transaction
import no.nav.hjelpemidler.brille.enhetsregisteret.EnhetsregisteretService
import no.nav.hjelpemidler.brille.enhetsregisteret.Organisasjonsenhet
import no.nav.hjelpemidler.brille.kafka.KafkaService
import no.nav.hjelpemidler.brille.pdl.HentPersonExtensions.navn
import no.nav.hjelpemidler.brille.pdl.PdlClientException
import no.nav.hjelpemidler.brille.pdl.PdlHarAdressebeskyttelseException
import no.nav.hjelpemidler.brille.pdl.PdlNotFoundException
import no.nav.hjelpemidler.brille.pdl.PdlService
import no.nav.hjelpemidler.brille.sats.Brilleseddel
import no.nav.hjelpemidler.brille.sats.SatsKalkulator
import no.nav.hjelpemidler.brille.sats.SatsType
import no.nav.hjelpemidler.brille.syfohelsenettproxy.SyfohelsenettproxyClient
import no.nav.hjelpemidler.brille.tilgang.withTilgangContext
import no.nav.hjelpemidler.brille.utbetaling.UtbetalingService
import no.nav.hjelpemidler.brille.vedtak.Behandlingsresultat
import no.nav.hjelpemidler.brille.vedtak.KravDto
import no.nav.hjelpemidler.brille.vedtak.KravKilde
import no.nav.hjelpemidler.brille.vedtak.SlettVedtakConflictException
import no.nav.hjelpemidler.brille.vedtak.SlettVedtakInternalServerErrorException
import no.nav.hjelpemidler.brille.vedtak.SlettVedtakService
import no.nav.hjelpemidler.brille.vedtak.SlettetAvType
import no.nav.hjelpemidler.brille.vedtak.VedtakService
import no.nav.hjelpemidler.brille.vedtak.toDto
import no.nav.hjelpemidler.brille.vilkarsvurdering.VilkårsgrunnlagDto
import no.nav.hjelpemidler.brille.vilkarsvurdering.VilkårsgrunnlagExtrasDto
import no.nav.hjelpemidler.brille.vilkarsvurdering.VilkårsvurderingService
import no.nav.hjelpemidler.brille.virksomhet.OrganisasjonMedBruksvilkår
import no.nav.hjelpemidler.brille.virksomhet.enhetTilAdresseFor
import no.nav.hjelpemidler.logging.teamInfo
import no.nav.hjelpemidler.nare.regel.Regelutfall
import no.nav.hjelpemidler.time.toLocalDate
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.coroutines.cancellation.CancellationException

private val log = KotlinLogging.logger {}

fun Route.integrasjonApi(
    vilkårsvurderingService: VilkårsvurderingService,
    vedtakService: VedtakService,
    auditService: AuditService,
    enhetsregisteretService: EnhetsregisteretService,
    pdlService: PdlService,
    databaseContext: DatabaseContext,
    syfohelsenettproxyClient: SyfohelsenettproxyClient,
    utbetalingService: UtbetalingService,
    slettVedtakService: SlettVedtakService,
    avtaleService: AvtaleService,
    adminService: AdminService,
    kafkaService: KafkaService,
) {
    route("/integrasjon") {
        post("/sjekk-optiker") {
            data class Request(
                val fnrInnsender: String,
            )

            data class Response(
                val erOptiker: Boolean,
            )

            val request = call.receive<Request>()

            val behandler = syfohelsenettproxyClient.hentBehandler(request.fnrInnsender)
            val erOptiker = behandler?.godkjenninger?.any {
                it.helsepersonellkategori?.aktiv == true && it.helsepersonellkategori.verdi == "OP"
            } ?: false

            val response = Response(erOptiker = erOptiker)
            call.respond(response)
        }

        post("/kliniske-data-statistikk") {
            data class Request(
                val organisasjonsnummer: String,
            )

            val request = call.receive<Request>()

            kafkaService.kliniskDataOpprettet(
                request.organisasjonsnummer,
            )

            call.respond(
                HttpStatusCode.OK,
                "{}",
            )
        }

        get("/virksomhet/{orgnr}") {
            val orgnr =
                call.parameters["orgnr"] ?: error("Mangler orgnr i url")

            val virksomhet =
                transaction(databaseContext) { ctx -> ctx.virksomhetStore.hentVirksomhetForOrganisasjon(orgnr) }
            val harAktivNavAvtale = virksomhet?.aktiv ?: false
            val harSignertBruksvilkår = virksomhet?.bruksvilkår ?: false
            log.info { "Søker etter $orgnr har aktiv NavAvtale: $harAktivNavAvtale" }
            val enhet = enhetsregisteretService.hentOrganisasjonsenhet(orgnr)
                ?: return@get call.respond(HttpStatusCode.NotFound, "Fant ikke organisasjonsenhet for orgnr: $orgnr")

            // Fjerner eventuelle avtaler og bruksvilkår for slettet virksomhet
            if (enhet.slettedato != null && enhet.slettedato.isBefore(LocalDate.now())) {
                avtaleService.deaktiverVirksomhet(orgnr)
            }

            val response = OrganisasjonMedBruksvilkår(
                orgnr = enhet.orgnr,
                navn = enhet.navn,
                aktiv = harAktivNavAvtale,
                adresse = enhetTilAdresseFor(enhet),
                bruksvilkår = harSignertBruksvilkår,
            )

            call.respond(response)
        }

        post("/valider-barn") {
            data class Request(val fnrBarn: String)
            data class Response(val barnValidert: Boolean)

            val fnr = call.receive<Request>().fnrBarn
            val emptyResponse = Response(false)

            val response: Response = try {
                pdlService.hentPerson(fnr)?.let {
                    Response(true)
                } ?: emptyResponse
            } catch (e: PdlClientException) {
                when (e) {
                    is PdlNotFoundException -> emptyResponse
                    is PdlHarAdressebeskyttelseException -> emptyResponse
                    else -> throw e
                }
            }

            call.respond(response)
        }

        post("/vilkarsvurdering") {
            data class Request(
                val fnrBarn: String,
                val brilleseddel: Brilleseddel,
                val bestillingsdato: LocalDate,
            )

            data class Response(
                val resultat: Regelutfall,
                val sats: SatsType,
                val satsBeløp: BigDecimal,
            )

            try {
                val vilkårsgrunnlagInput = call.receive<Request>()
                val vilkarsvurdering = withTilgangContext(call) {
                    vilkårsvurderingService.vurderVilkår(
                        vilkårsgrunnlagInput.fnrBarn,
                        vilkårsgrunnlagInput.brilleseddel,
                        vilkårsgrunnlagInput.bestillingsdato,
                    )
                }

                val sats = SatsKalkulator(vilkårsgrunnlagInput.brilleseddel).kalkuler()
                call.respond(
                    Response(
                        resultat = vilkarsvurdering.utfall,
                        sats = sats,
                        satsBeløp = sats.beløp(vilkårsgrunnlagInput.bestillingsdato).toBigDecimal(),
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(e) { "Feil i vilkårsvurdering" }
                call.respond(HttpStatusCode.InternalServerError, "Feil i vilkårsvurdering")
            }
        }

        post("/krav") {
            data class Request(
                val fnrBarn: String,
                val brilleseddel: Brilleseddel,
                val brillepris: BigDecimal,
                val bestillingsdato: LocalDate,
                val bestillingsreferanse: String,
                val virksomhetOrgnr: String,
                val butikkId: String? = null,
                val ansvarligOptikersFnr: String,
                val avsendersystemOrgNr: String,
            )

            data class Response(
                val resultat: Regelutfall,
                val sats: SatsType,
                val satsBeløp: BigDecimal,
                val navReferanse: Long? = null,
            )

            try {
                val req = call.receive<Request>()

                val optikerPdl = pdlService.hentPerson(req.ansvarligOptikersFnr)
                val navnInnsender = optikerPdl?.navn() ?: "<Ukjent>"

                require(req.bestillingsreferanse.count() <= 100) { "Bestillingsreferansen kan ikke være over 100 karakterer lang" }

                // Slå opp orgnavn/-adresse fra enhetsregisteret
                val enhet: Organisasjonsenhet = enhetsregisteretService.hentOrganisasjonsenhet(req.virksomhetOrgnr)
                    ?: return@post call.respond(
                        HttpStatusCode.InternalServerError,
                        "Fant ikke organisasjonsenhet for orgnr: ${req.virksomhetOrgnr}",
                    )

                // Slå opp barnets navn i PDL
                val barnPdl = pdlService.hentPerson(req.fnrBarn)
                    ?: return@post call.respond(
                        HttpStatusCode.InternalServerError,
                        "Fant ikke barnet i pdl",
                    )

                // Audit logging
                auditService.lagreOppslag(
                    fnrInnlogget = req.ansvarligOptikersFnr,
                    fnrOppslag = req.fnrBarn,
                    oppslagBeskrivelse = "[POST] /krav - Innsending av krav",
                )

                // Kjør vilkårsvurdering og opprett vedtak

                val krav = KravDto(
                    vilkårsgrunnlag = VilkårsgrunnlagDto(
                        orgnr = req.virksomhetOrgnr,
                        butikkId = req.butikkId,
                        fnrBarn = req.fnrBarn,
                        brilleseddel = req.brilleseddel,
                        bestillingsdato = req.bestillingsdato,
                        brillepris = req.brillepris,
                        extras = VilkårsgrunnlagExtrasDto(
                            orgNavn = enhet.navn,
                            bestillingsreferanse = req.bestillingsreferanse,
                        ),
                    ),
                    bestillingsreferanse = req.bestillingsreferanse,
                    orgAdresse = enhetTilAdresseFor(enhet),
                    orgNavn = enhet.navn,
                )

                val vilkårsgrunnlag = krav.vilkårsgrunnlag
                val vilkårsvurdering = vilkårsvurderingService.vurderVilkår(
                    vilkårsgrunnlag.fnrBarn,
                    vilkårsgrunnlag.brilleseddel,
                    vilkårsgrunnlag.bestillingsdato,
                )

                if (vilkårsvurdering.utfall != Regelutfall.JA) {
                    log.teamInfo {
                        "Vilkårsvurderingen ga negativt resultat:\n${vilkårsvurdering.toJson()}"
                    }

                    kafkaService.vilkårIkkeOppfylt(vilkårsgrunnlag, vilkårsvurdering)

                    val årsaker = vilkårsvurdering.evaluering.barn
                        .filter { vilkar -> vilkar.resultat != Regelutfall.JA }
                        .map { vilkar -> vilkar.begrunnelse }

                    val haddeAvvisningsbrevFraFør = adminService.harAvvisningDeSiste7DageneFor(
                        vilkårsgrunnlag.fnrBarn,
                        vilkårsgrunnlag.orgnr,
                    )

                    // Lagre avvisningsårsaker, hvem og hvorfor. Brukes i brille-admin.
                    adminService.lagreAvvisning(
                        vilkårsgrunnlag.fnrBarn,
                        req.ansvarligOptikersFnr,
                        vilkårsgrunnlag.orgnr,
                        vilkårsgrunnlag.butikkId,
                        årsaker,
                    )

                    // Journalfør avvisningsbrev i joark
                    if (haddeAvvisningsbrevFraFør) {
                        log.info { "Avviser vilkårsvurdering men sender ikke avvisningsbrev pga. tidligere brev sendt de siste 7 dagene" }
                        kafkaService.sendteIkkeAvvisningsbrevPgaTidligereBrev7Dager("integrasjon")
                    } else {
                        val årsakerIdentifikator = vilkårsvurdering.evaluering.barn
                            .filter { vilkar -> vilkar.resultat != Regelutfall.JA }
                            .map { vilkar -> vilkar.id }

                        val eksisterendeVedtakDato =
                            vilkårsvurdering.grunnlag.senesteVedtak()?.vedtaksdato?.toLocalDate()

                        kafkaService.journalførAvvisning(
                            vilkårsgrunnlag.fnrBarn,
                            vilkårsvurdering.grunnlag.pdlOppslagBarn.data!!.navn(),
                            vilkårsgrunnlag.orgnr,
                            vilkårsgrunnlag.extras.orgNavn,
                            vilkårsgrunnlag.brilleseddel,
                            vilkårsgrunnlag.bestillingsdato,
                            eksisterendeVedtakDato,
                            årsakerIdentifikator,
                        )
                    }

                    // Svar ut spørringen
                    call.respond(
                        Response(
                            resultat = Regelutfall.NEI,
                            sats = SatsType.INGEN,
                            satsBeløp = BigDecimal.ZERO,
                        ),
                    )
                } else {
                    val vedtak = vedtakService.lagVedtak(
                        req.ansvarligOptikersFnr,
                        navnInnsender,
                        navnBarn = barnPdl.navn(),
                        krav,
                        KravKilde.INTEGRASJON,
                        req.avsendersystemOrgNr,
                    )
                    val vedtakDto = vedtak.toDto()
                    // Svar ut spørringen
                    call.respond(
                        Response(
                            resultat = if (vedtakDto.behandlingsresultat == Behandlingsresultat.INNVILGET) {
                                Regelutfall.JA
                            } else {
                                Regelutfall.NEI
                            },
                            sats = vedtakDto.sats,
                            satsBeløp = vedtakDto.beløp,
                            navReferanse = vedtakDto.id,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(e) { "Feil i krav oppretting" }
                call.respond(HttpStatusCode.InternalServerError, "Feil i krav oppretting")
            }
        }

        delete("/krav/{id}") {
            data class Request(
                val fnrInnsender: String,
            )

            val vedtakId = call.parameters["id"]!!.toLong()
            val vedtak = vedtakService.hentVedtak(vedtakId)
                ?: return@delete call.respond(HttpStatusCode.NotFound, """{"error": "Fant ikke krav"}""")

            val req = call.receive<Request>()

            if (req.fnrInnsender != vedtak.fnrInnsender) {
                return@delete call.respond(HttpStatusCode.Unauthorized, """{"error": "Krav kan ikke slettes av deg"}""")
            }

            val utbetaling = utbetalingService.hentUtbetalingForVedtak(vedtakId)
            if (utbetaling != null) {
                return@delete call.respond(
                    HttpStatusCode.Unauthorized,
                    """{"error": "Krav kan ikke slettes fordi utbetaling er påstartet"}""",
                )
            }

            auditService.lagreOppslag(
                fnrInnlogget = req.fnrInnsender,
                fnrOppslag = vedtak.fnrBarn,
                oppslagBeskrivelse = "[DELETE] /krav - Sletting av krav $vedtakId",
            )

            try {
                slettVedtakService.slettVedtak(vedtak.id, req.fnrInnsender, SlettetAvType.INNSENDER)
                call.respond(HttpStatusCode.OK, "{}")
            } catch (e: SlettVedtakConflictException) {
                call.respond(HttpStatusCode.Conflict, e.message!!)
            } catch (e: SlettVedtakInternalServerErrorException) {
                call.respond(HttpStatusCode.InternalServerError, e.message!!)
            }
        }
    }
}
