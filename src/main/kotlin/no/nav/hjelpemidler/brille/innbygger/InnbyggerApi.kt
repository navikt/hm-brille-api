package no.nav.hjelpemidler.brille.innbygger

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

internal const val ALDERSGRENSE_PERSONOPPSLAG = 19

fun Route.innbyggerApi(pdlService: PdlService, auditService: AuditService) {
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
