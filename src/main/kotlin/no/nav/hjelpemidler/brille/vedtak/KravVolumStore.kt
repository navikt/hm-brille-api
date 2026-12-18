package no.nav.hjelpemidler.brille.vedtak

import no.nav.hjelpemidler.database.JdbcOperations
import no.nav.hjelpemidler.database.Repository
import org.intellij.lang.annotations.Language
import java.time.LocalDateTime

interface KravVolumStore : Repository {
    /**
     * Tar en transaksjonslås per orgnr, slik at samtidige krav for samme virksomhet telles i rekkefølge.
     * Låsen slippes automatisk ved commit/rollback.
     */
    fun låsForOrgnr(orgnr: String)

    fun tellKravSiden(orgnr: String, fra: LocalDateTime): Int
}

class KravVolumStorePostgres(private val tx: JdbcOperations) : KravVolumStore {
    override fun låsForOrgnr(orgnr: String) {
        @Language("PostgreSQL")
        val sql = "SELECT pg_advisory_xact_lock(:navnerom, hashtext(:orgnr))"
        tx.execute(sql, mapOf("navnerom" to LÅS_NAVNEROM, "orgnr" to orgnr))
    }

    override fun tellKravSiden(orgnr: String, fra: LocalDateTime): Int {
        @Language("PostgreSQL")
        val sql = """
            SELECT COUNT(*) AS antall
            FROM vedtak_v1
            WHERE orgnr = :orgnr AND opprettet > :fra
        """.trimIndent()
        return tx.single(sql, mapOf("orgnr" to orgnr, "fra" to fra)) { row -> row.int("antall") }
    }

    private companion object {
        // Skiller disse låsene fra eventuelle andre advisory locks i databasen.
        const val LÅS_NAVNEROM = 1_001
    }
}
