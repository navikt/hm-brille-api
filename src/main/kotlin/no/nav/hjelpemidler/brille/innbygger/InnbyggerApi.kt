package no.nav.hjelpemidler.brille.innbygger

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import no.nav.hjelpemidler.brille.audit.AuditService
import no.nav.hjelpemidler.brille.extractFnr
import no.nav.hjelpemidler.brille.pdl.HentPersonExtensions.alder
import no.nav.hjelpemidler.brille.pdl.HentPersonExtensions.navn
import no.nav.hjelpemidler.brille.pdl.PdlClientException
import no.nav.hjelpemidler.brille.pdl.PdlHarAdressebeskyttelseException
import no.nav.hjelpemidler.brille.pdl.PdlNotFoundException
import no.nav.hjelpemidler.brille.pdl.PdlService
import no.nav.hjelpemidler.brille.redis.RedisClient
import no.nav.hjelpemidler.brille.slack.Slack
import kotlin.coroutines.cancellation.CancellationException

internal const val ALDERSGRENSE_PERSONOPPSLAG = 19
internal const val MAKS_PERSONOPPSLAG_PER_DØGN = 200

private val log = KotlinLogging.logger {}

fun Route.innbyggerApi(
    pdlService: PdlService,
    auditService: AuditService,
    redisClient: RedisClient,
    varsle: suspend (String) -> Unit = { Slack.post(it) },
) {
    route("/innbyggere") {
        post("/sok") {
            data class Request(val fnr: String)
            data class Response(
                val fnr: String,
                val navn: String,
                val alder: Int? = null,
                val forGammel: Boolean = false,
            )

            val fnrInnlogget = call.extractFnr()
            val fnrOppslag = call.receive<Request>().fnr
            if (fnrOppslag.count() != 11) error("Fnr er ikke gyldig (må være 11 siffer)")

            val antallOppslag = try {
                redisClient.registrerPersonoppslag(fnrInnlogget)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Slipp gjennom heller enn å stoppe innsending av krav når Valkey er nede
                log.warn(e) { "Klarte ikke å telle personoppslag, hopper over rate limit" }
                null
            }
            if (antallOppslag != null && antallOppslag > MAKS_PERSONOPPSLAG_PER_DØGN) {
                log.warn { "Rate limit for personoppslag nådd ($antallOppslag oppslag siste døgn)" }
                val skalVarsle = try {
                    redisClient.skalVarsleOmPersonoppslagGrense()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn(e) { "Klarte ikke å sjekke om grensen for personoppslag er varslet" }
                    false
                }
                if (skalVarsle) {
                    varsle(
                        "En optiker har nådd grensen på $MAKS_PERSONOPPSLAG_PER_DØGN personoppslag per døgn i " +
                            "/innbyggere/sok. Se audit-loggen for hvem. Maks ett varsel per time.",
                    )
                }
                return@post call.respond(
                    HttpStatusCode.TooManyRequests,
                    """{"error": "For mange oppslag, prøv igjen senere"}""",
                )
            }

            auditService.lagreOppslag(
                fnrInnlogget = fnrInnlogget,
                fnrOppslag = fnrOppslag,
                "[POST] /innbyggere/sok - personoppslag mot PDL",
            )

            val emptyResponse = Response(fnr = "", navn = "")
            val response = try {
                pdlService.hentPerson(fnrOppslag)?.let {
                    val alder = it.alder()
                    // Ikke returner navn/alder for voksne, slik at endepunktet ikke kan brukes som generelt personoppslag
                    if (alder != null && alder >= ALDERSGRENSE_PERSONOPPSLAG) {
                        Response(fnr = fnrOppslag, navn = "", forGammel = true)
                    } else {
                        Response(
                            fnr = fnrOppslag,
                            navn = it.navn(),
                            alder = alder,
                        )
                    }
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
    }
}
