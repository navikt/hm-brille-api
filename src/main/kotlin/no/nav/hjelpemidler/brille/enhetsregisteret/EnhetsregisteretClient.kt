package no.nav.hjelpemidler.brille.enhetsregisteret

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.runBlocking
import no.nav.hjelpemidler.brille.Configuration
import no.nav.hjelpemidler.brille.db.DatabaseContext
import no.nav.hjelpemidler.brille.db.transaction
import no.nav.hjelpemidler.http.createHttpClient
import no.nav.hjelpemidler.serialization.jackson.jsonMapper
import tools.jackson.core.JsonToken
import tools.jackson.module.kotlin.readValue
import java.util.zip.GZIPInputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.system.measureTimeMillis

private val log = KotlinLogging.logger { }

class EnhetsregisteretClient(
    private val databaseContext: DatabaseContext,
    engine: HttpClientEngine = CIO.create(),
) {
    private val baseUrl = Configuration.ENHETSREGISTERET_API_URL

    private val httpClient = createHttpClient(engine) {
        expectSuccess = true
        install(HttpTimeout) {
            requestTimeoutMillis = 60 * 60 * 1000
        }
    }

    suspend fun hentEnhet(orgnr: String): Organisasjonsenhet? {
        return try {
            httpClient.get("$baseUrl/enhetsregisteret/api/enheter/$orgnr").body<Organisasjonsenhet>()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            try {
                httpClient.get("$baseUrl/enhetsregisteret/api/underenheter/$orgnr").body<Organisasjonsenhet>()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun oppdaterMirror() {
        var c = 0
        log.info { "Oppdater mirror - Henter hoved-/underenheter:" }
        val elapsed = measureTimeMillis {
            transaction(databaseContext) {
                it.enhetsregisteretStore.oppdaterEnheter { lagre ->
                    // API docs: https://data.brreg.no/enhetsregisteret/api/docs/index.html#enheter-lastned
                    runBlocking {
                        httpClient.prepareGet("$baseUrl/enhetsregisteret/api/enheter/lastned") {
                            header(HttpHeaders.Accept, CONTENT_TYPE_ENHET_GZIP)
                            header(HttpHeaders.AcceptEncoding, "gzip")
                        }.execute { httpResponse ->
                            strømOgBlåsOpp<Organisasjonsenhet>(httpResponse) { enhetChunk ->
                                log.info { "Lagrer batch av ${enhetChunk.count()} enheter" }
                                lagre(EnhetType.HOVEDENHET, enhetChunk)
                                c += enhetChunk.count()
                            }
                        }
                    }

                    // API docs: https://data.brreg.no/enhetsregisteret/api/docs/index.html#underenheter-lastned
                    runBlocking {
                        httpClient.prepareGet("$baseUrl/enhetsregisteret/api/underenheter/lastned") {
                            header(HttpHeaders.Accept, CONTENT_TYPE_UNDERENHET_GZIP)
                            header(HttpHeaders.AcceptEncoding, "gzip")
                        }.execute { httpResponse ->
                            strømOgBlåsOpp<Organisasjonsenhet>(httpResponse) { underenhetChunk ->
                                log.info { "Lagrer batch av ${underenhetChunk.count()} underenheter" }
                                lagre(EnhetType.UNDERENHET, underenhetChunk)
                                c += underenhetChunk.count()
                            }
                        }
                    }
                }
            }
        }
        log.info { "Oppdater mirror - Ferdig med å lagre $c hoved-/underenheter - $elapsed ms brukt" }
    }

    private suspend inline fun <reified T> strømOgBlåsOpp(httpResponse: HttpResponse, block: (enhet: List<T>) -> Unit) {
        val contentLength = (httpResponse.contentLength() ?: -1)
        val contentLengthMB = contentLength / 1024 / 1024
        log.info { "Komprimert filstørrelse: $contentLengthMB MiB ($contentLength bytes)" }

        val gunzipStream = GZIPInputStream(httpResponse.bodyAsChannel().toInputStream())
        jsonMapper.createParser(gunzipStream).use { jsonParser ->
            // Check the first token
            check(jsonParser.nextToken() === JsonToken.START_ARRAY) { "Expected content to be an array" }

            // Iterate over the tokens until the end of the array
            val chunk = mutableListOf<T>()
            while (jsonParser.nextToken() !== JsonToken.END_ARRAY) {
                // Read an Organisasjonsenhet instance using ObjectMapper and do something with it
                val enhet: T = jsonMapper.readValue(jsonParser)
                chunk.add(enhet)
                if (chunk.count() == 10000) {
                    block(chunk)
                    chunk.clear()
                }
            }
            if (chunk.isNotEmpty()) block(chunk)
        }
    }

    companion object {
        val CONTENT_TYPE_ENHET_GZIP =
            ContentType.parse("application/vnd.brreg.enhetsregisteret.enhet.v2+gzip;charset=UTF-8")
        val CONTENT_TYPE_UNDERENHET_GZIP =
            ContentType.parse("application/vnd.brreg.enhetsregisteret.underenhet.v2+gzip;charset=UTF-8")
    }
}
