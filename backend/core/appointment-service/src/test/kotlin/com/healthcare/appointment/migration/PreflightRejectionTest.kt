package com.healthcare.appointment.migration

import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PreflightRejectionTest {
    @Test
    fun rejectsFoldAtTheResolver() {
        val refusal = assertThrows(LegacyRefusal::class.java) {
            resolveLegacyTime(LocalDateTime.of(2030, 11, 3, 1, 30), "America/Chicago")
        }
        assertEquals("time-fold", refusal.category)
    }

    @Test
    fun refusesUnsafeValuesAndIntervals() = withVariants {
        for (id in listOf(0, -1)) reject("id", change("id = $id"))
        for (column in listOf("patient_id", "provider_id")) {
            for (value in listOf("''", "'_A'", "'A '", "'a/b'", "'é'", "repeat('a', 129)")) {
                reject(column, change("$column = $value"))
            }
        }
        for (column in listOf("status", "type")) {
            for (ordinal in listOf(-1, 5)) reject(column, change("$column = $ordinal"))
        }
        reject("reason", change("reason = repeat('🌱', 501)"))
        reject("notes", change("notes = repeat('🌱', 1001)"))
        reject("interval", change("end_time = start_time"))
        reject("interval", change("end_time = start_time - interval '1 microsecond'"))
        // Locally increasing visit times can still be reversed in UTC.
        reject("interval", zones = fixtureZones + ("end_time" to "UTC"))
        reject("patient-overlap", change("patient_id = 'PatientB'"))
        reject("provider-overlap", change("provider_id = 'ProviderB'"))
    }

    @Test
    fun refusesMissingOrAmbiguousTimeEvidence() = withVariants {
        for (column in listOf("start_time", "end_time", "created_at", "updated_at")) {
            val chicago = fixtureZones + (column to "America/Chicago")
            reject("zone-missing", zones = fixtureZones - column, field = column)
            reject("zone-unknown", zones = fixtureZones + (column to "Unknown/Zone"), field = column)
            reject("time-gap", change("$column = '2030-03-10 02:30'"), chicago, column)
            reject("time-fold", change("$column = '2030-11-03 01:30'"), chicago, column)
            reject("time-range", change("$column = 'infinity'"), field = column)
            reject("time-range", change("$column = '-infinity'"), field = column)
            reject("time-range", change("$column = '10000-01-01'"), field = column)
        }
        reject("time-range", change("end_time = '9999-12-31 23:59:59.999999'"), field = "end_time")
        // PostgreSQL interprets a textual POSIX offset with the opposite sign from java.time.
        reject("time-conflict", zones = fixtureZones + ("updated_at" to "+02:00"), field = "updated_at")
    }

    @Test
    fun refusesSchemaHistoryAndGrantDrift() = withVariants(checkDisplacedHistory = true) {
        reject("history", "CREATE TABLE flyway_schema_history (partial integer)")
        reject("history", "CREATE TABLE flyway_schema_history AS SELECT '2' AS version, false AS success")
        reject("identity", "ALTER TABLE appointments ALTER id SET GENERATED ALWAYS")
        reject("grants", "REVOKE INSERT ON appointments FROM $runtime")
        reject("grants", "GRANT SELECT ON SEQUENCE appointments_id_seq TO $runtime")
        for (alteration in listOf(
            "ALTER status TYPE text USING status::text",
            "ALTER type TYPE text USING type::text",
            "ALTER start_time TYPE timestamp(3)",
            "ALTER provider_id DROP NOT NULL",
            "ALTER notes SET DEFAULT ''",
            "ADD COLUMN version bigint",
            "ADD CHECK (status BETWEEN 0 AND 4)",
            "ADD CHECK (type BETWEEN 0 AND 4)"
        )) {
            reject("shape", "ALTER TABLE appointments $alteration")
        }
        reject("shape", "CREATE INDEX unexpected ON appointments (patient_id)")
        reject("shape", "CREATE VIEW dependent AS SELECT start_time FROM appointments")
        reject("shape", "CREATE TRIGGER unexpected BEFORE UPDATE ON appointments " +
            "FOR EACH ROW EXECUTE FUNCTION pg_catalog.suppress_redundant_updates_trigger()")
    }

    @Test
    fun checksIdentityProgressionWithoutAdvancing() = withVariants {
        val alter = "ALTER SEQUENCE appointments_id_seq"
        accept("", last = 93, called = true, maximumId = 41, next = 94)
        accept(change("id = 93"), last = 93, called = true, maximumId = 93, next = 94)
        accept("$alter RESTART WITH 42", last = 42, called = false, maximumId = 41, next = 42)
        reject("sequence-collision", "$alter RESTART WITH 41")
        reject("sequence-collision", "$alter RESTART WITH 40") // Next is free, the following value collides.
        reject("sequence-collision", change("id = 95"))
        // RESTART creates transactional storage. Inject the exhausted position there only.
        // An ordinary setval on the original sequence would survive rollback.
        reject("sequence-exhausted", "$alter RESTART WITH ${Long.MAX_VALUE}; " +
            "SELECT setval('appointments_id_seq', ${Long.MAX_VALUE}, true)")
        for (option in listOf("INCREMENT 2", "CACHE 2", "CYCLE", "MINVALUE 0", "MAXVALUE 1000")) {
            reject("sequence-config", "$alter $option")
        }
    }

    private fun change(assignment: String) = "UPDATE appointments SET $assignment WHERE id = 2"

    private fun withVariants(checkDisplacedHistory: Boolean = false, test: Variants.() -> Unit) = withLegacyCopy { source, working ->
        val original = state(source)
        val restored = state(working)
        val counts = working.migrator().use { connection ->
            connection.autoCommit = false
            val variants = Variants(connection, working.properties.getValue("spring.datasource.username")).apply(test)
            if (checkDisplacedHistory) {
                working.admin().use { admin ->
                    admin.executeSql("CREATE TABLE bootstrap.flyway_schema_history AS SELECT '1' AS version")
                    variants.reject("history", field = "displaced")
                    admin.prove("(SELECT count(*)=1 AND bool_and(version='1') FROM bootstrap.flyway_schema_history)")
                }
            }
            variants.counts
        }
        check(state(working) == restored && state(source) == original) { "Preflight changed a fixture" }
        println("Legacy refusals $counts, source, working copy and history unchanged")
    }

    private class Variants(private val connection: Connection, val runtime: String) {
        private val restored = state(connection)
        val counts = mutableMapOf<String, Int>()

        fun reject(
            category: String,
            setup: String = "",
            zones: Map<String, String> = fixtureZones,
            field: String = ""
        ) {
            inspectVariant(setup) {
                try {
                    inspectLegacy(connection, zones, LegacyHistory.NONE)
                    error("Expected legacy refusal $category")
                } catch (refusal: LegacyRefusal) {
                    assertEquals(category, refusal.category)
                }
            }
            counts.merge("$category $field".trimEnd(), 1, Int::plus)
        }

        fun accept(setup: String, last: Long, called: Boolean, maximumId: Long, next: Long) {
            inspectVariant(setup) {
                val sequence = inspectLegacy(connection, fixtureZones, LegacyHistory.NONE).sequence
                check(sequence.last == last && sequence.called == called)
                check(sequence.maximumId == maximumId && sequence.next == next)
            }
            println("Preserved sequence called=$called aligned=${last == maximumId} next=$next")
        }

        // Each deliberately malformed fixture exists only inside its own transaction.
        // Enforce read-only inspection, compare even the malformed state, then undo setup.
        private fun inspectVariant(setup: String, inspect: () -> Unit) {
            try {
                connection.createStatement().use { statement ->
                    if (setup.isNotEmpty()) statement.execute(setup)
                    statement.execute("SET LOCAL transaction_read_only = on")
                    statement.executeQuery("SHOW transaction_read_only").use { check(it.next() && it.getString(1) == "on") }
                }
                val before = state(connection)
                inspect()
                check(state(connection) == before) { "Inspection changed its input" }
            } catch (failure: SQLException) {
                error("Fixture inspection failed with SQLSTATE ${failure.sqlState}")
            } finally {
                connection.rollback()
            }
            check(state(connection) == restored) { "Fixture setup survived rollback" }
        }
    }
}
