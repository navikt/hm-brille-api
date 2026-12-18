package no.nav.hjelpemidler.brille.innbygger

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.call.body
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import no.nav.hjelpemidler.brille.audit.AuditService
import no.nav.hjelpemidler.brille.pdl.PdlService
import no.nav.hjelpemidler.brille.pdl.generated.hentperson.Foedselsdato
import no.nav.hjelpemidler.brille.pdl.generated.hentperson.Navn
import no.nav.hjelpemidler.brille.pdl.generated.hentperson.Person
import no.nav.hjelpemidler.brille.redis.RedisClient
import no.nav.hjelpemidler.brille.test.TestRouting
import java.time.LocalDate
import kotlin.test.Test

class InnbyggerApiTest {
    private val pdlService = mockk<PdlService>()
    private val auditService = mockk<AuditService>(relaxed = true)
    private val redisClient = mockk<RedisClient> {
        every { registrerPersonoppslag(any()) } returns 1
        every { skalVarsleOmPersonoppslagGrense() } returns true
    }
    private val varsler = mutableListOf<String>()
    private val routing = TestRouting {
        authenticate("test") {
            innbyggerApi(pdlService, auditService, redisClient) { varsler.add(it) }
        }
    }

    private val fnr = "12345678910"

    private fun mockPerson(fødselsdato: LocalDate) {
        coEvery { pdlService.hentPerson(fnr) } returns Person(
            navn = listOf(Navn(fornavn = "Test", etternavn = "Person")),
            foedselsdato = listOf(Foedselsdato(foedselsdato = fødselsdato)),
            adressebeskyttelse = emptyList(),
        )
    }

    @Test
    fun `returnerer navn og alder når personen er 18 år`() = routing.test {
        mockPerson(LocalDate.now().minusYears(19).plusDays(1))

        val response = client.post("/innbyggere/sok") { setBody(mapOf("fnr" to fnr)) }

        response.status shouldBe HttpStatusCode.OK
        val body = response.body<Map<String, Any?>>()
        body["navn"] shouldBe "Test Person"
        body["alder"] shouldBe 18
        body["forGammel"] shouldBe false
    }

    @Test
    fun `skjuler navn og alder når personen er 19 år eller eldre`() = routing.test {
        mockPerson(LocalDate.now().minusYears(19))

        val response = client.post("/innbyggere/sok") { setBody(mapOf("fnr" to fnr)) }

        response.status shouldBe HttpStatusCode.OK
        val body = response.body<Map<String, Any?>>()
        body["navn"] shouldBe ""
        body["alder"] shouldBe null
        body["forGammel"] shouldBe true
    }

    @Test
    fun `avviser oppslag over grensen uten å kalle PDL`() = routing.test {
        every { redisClient.registrerPersonoppslag(any()) } returns MAKS_PERSONOPPSLAG_PER_DØGN + 1L

        val response = client.post("/innbyggere/sok") { setBody(mapOf("fnr" to fnr)) }

        response.status shouldBe HttpStatusCode.TooManyRequests
        coVerify(exactly = 0) { pdlService.hentPerson(any()) }
        varsler.size shouldBe 1
        varsler.single() shouldNotContain fnr
    }

    @Test
    fun `varsler ikke når det allerede er varslet i intervallet`() = routing.test {
        every { redisClient.registrerPersonoppslag(any()) } returns MAKS_PERSONOPPSLAG_PER_DØGN + 1L
        every { redisClient.skalVarsleOmPersonoppslagGrense() } returns false

        val response = client.post("/innbyggere/sok") { setBody(mapOf("fnr" to fnr)) }

        response.status shouldBe HttpStatusCode.TooManyRequests
        varsler.size shouldBe 0
    }

    @Test
    fun `tillater oppslag på grensen`() = routing.test {
        every { redisClient.registrerPersonoppslag(any()) } returns MAKS_PERSONOPPSLAG_PER_DØGN.toLong()
        mockPerson(LocalDate.now().minusYears(10))

        val response = client.post("/innbyggere/sok") { setBody(mapOf("fnr" to fnr)) }

        response.status shouldBe HttpStatusCode.OK
    }

    @Test
    fun `slipper gjennom oppslag når Valkey feiler`() = routing.test {
        every { redisClient.registrerPersonoppslag(any()) } throws RuntimeException("Valkey er nede")
        mockPerson(LocalDate.now().minusYears(10))

        val response = client.post("/innbyggere/sok") { setBody(mapOf("fnr" to fnr)) }

        response.status shouldBe HttpStatusCode.OK
    }
}
