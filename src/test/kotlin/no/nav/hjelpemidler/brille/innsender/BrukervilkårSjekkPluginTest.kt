package no.nav.hjelpemidler.brille.innsender

import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.mockk.coEvery
import io.mockk.mockk
import no.nav.hjelpemidler.brille.test.TestRouting
import kotlin.test.Test

class BrukervilkårSjekkPluginTest {
    private val innsenderService = mockk<InnsenderService>()
    private var kallNåddeRute = false

    private val routing = TestRouting {
        authenticate("test") {
            krevGodtatteBrukervilkår(innsenderService) {
                get("/beskyttet") {
                    kallNåddeRute = true
                    call.respond(HttpStatusCode.OK)
                }
            }
        }
    }

    private fun mockGodtatt(godtatt: Boolean) {
        coEvery { innsenderService.hentInnsender(routing.principal.fnr) } returns
            Innsender(fnrInnsender = routing.principal.fnr, godtatt = godtatt)
    }

    @Test
    fun `avviser kall når brukervilkår ikke er godtatt`() = routing.test {
        mockGodtatt(false)

        client.get("/beskyttet").status shouldBe HttpStatusCode.Forbidden
        kallNåddeRute shouldBe false
    }

    @Test
    fun `slipper gjennom kall når brukervilkår er godtatt`() = routing.test {
        mockGodtatt(true)

        client.get("/beskyttet").status shouldBe HttpStatusCode.OK
        kallNåddeRute shouldBe true
    }
}
