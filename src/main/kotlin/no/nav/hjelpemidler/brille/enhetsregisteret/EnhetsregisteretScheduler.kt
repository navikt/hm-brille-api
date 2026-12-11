package no.nav.hjelpemidler.brille.enhetsregisteret

import io.github.oshai.kotlinlogging.KotlinLogging
import no.nav.hjelpemidler.brille.internal.MetricsConfig
import no.nav.hjelpemidler.brille.scheduler.LeaderElection
import no.nav.hjelpemidler.brille.scheduler.SimpleScheduler
import no.nav.hjelpemidler.brille.slack.Slack
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private val log = KotlinLogging.logger {}

class EnhetsregisteretScheduler(
    private val enhetsregisteretService: EnhetsregisteretService,
    leaderElection: LeaderElection,
    metricsConfig: MetricsConfig,
    delay: Duration = 30.minutes,
    onlyWorkHours: Boolean = false,
) : SimpleScheduler(leaderElection, delay, metricsConfig, onlyWorkHours) {
    override suspend fun action() {
        // Prøv en til to ganger per natt, merk: Filen produseres hver natt, cirka klokken 05:00.
        val now = LocalDateTime.now(ZoneId.of("Europe/Oslo"))
        val (from, to) = Pair(now.withHour(6).withMinute(30), now.withHour(9).withMinute(0))
        if (now.isBefore(from) || now.isAfter(to)) return

        try {
            enhetsregisteretService.oppdaterMirrorHvisUtdatert()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val uid = UUID.randomUUID()
            log.error(e) { "Feil under oppdatering av vår kopi av enhetsregisteret ($uid)" }
            Slack.post("Feil under oppdatering av vår kopi av enhetsregisteret (søk grafana: $uid)")
        }
    }
}
