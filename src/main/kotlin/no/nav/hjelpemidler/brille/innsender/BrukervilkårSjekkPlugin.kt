package no.nav.hjelpemidler.brille.innsender

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.auth.AuthenticationChecked
import io.ktor.server.auth.AuthenticationRouteSelector
import io.ktor.server.routing.Route
import no.nav.hjelpemidler.brille.StatusCodeException
import no.nav.hjelpemidler.brille.extractFnr

/**
 * Krever at innlogget optiker har godtatt brukervilkårene for krav-appen (innsender_v1.godtatt),
 * slik at sjekken i frontend ikke kan omgås ved å kalle API-et direkte.
 */
fun Route.krevGodtatteBrukervilkår(
    innsenderService: InnsenderService,
    build: Route.() -> Unit,
): Route {
    val route = createChild(AuthenticationRouteSelector(listOf("sjekkBrukervilkårPlugin")))
    route.install(SjekkBrukervilkårPlugin) {
        this.innsenderService = innsenderService
    }
    route.build()
    return route
}

val SjekkBrukervilkårPlugin = createRouteScopedPlugin(
    name = "SjekkBrukervilkårPlugin",
    createConfiguration = ::SjekkBrukervilkårPluginConfiguration,
) {
    val innsenderService = requireNotNull(pluginConfig.innsenderService) { "innsenderService mangler" }

    on(AuthenticationChecked) { call ->
        val fnrInnsender = call.extractFnr()
        if (!innsenderService.hentInnsender(fnrInnsender).godtatt) {
            throw StatusCodeException(HttpStatusCode.Forbidden, "Innlogget optiker har ikke godtatt brukervilkårene")
        }
    }
}

class SjekkBrukervilkårPluginConfiguration {
    var innsenderService: InnsenderService? = null
}
