package com.healthcare.appointment.migration

import com.healthcare.appointment.DisposablePostgres
import com.healthcare.appointment.withPostgres
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException

class AppointmentMigrationTest {
    @Test
    fun reviewedRehearsalIsAvailable() = verifyResources()

    @Test
    fun preservesInstantsInTokyoSession() = rehearsal {
        withReadyCopy { db ->
            migrateChecked(db, LegacyHistory.BASELINE, fixtureZones) { c ->
                // January offsets for this fixture are -06 for visits, +00 for audits and +09 here.
                c.executeSql("SET LOCAL TIME ZONE 'Asia/Tokyo'")
                c.prove("current_setting('TimeZone')='Asia/Tokyo'")
            }
            checkStoredInstants(db)
            verifyFixtureRows(db)
        }
    }

    // Fixed UTC expectations for the isolated winter visit. No resolver or session-zone formatting.
    private fun checkStoredInstants(db: DisposablePostgres) {
        db.runtime().use { c ->
            c.prove("current_setting('TimeZone')='UTC'")
            c.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT start_time, end_time, created_at, updated_at FROM appointments WHERE id=2"
                ).use { row ->
                    check(row.next())
                    fun instant(index: Int) = row.getObject(index, OffsetDateTime::class.java).toInstant()
                    val start = instant(1)
                    val end = instant(2)
                    val created = instant(3)
                    val updated = instant(4)
                    val elapsed = Duration.between(start, end)
                    check(!row.next())
                    check(start == Instant.parse("2030-01-15T17:00:00Z")) { "Stored start instant differs" }
                    check(end == Instant.parse("2030-01-15T17:20:00.000001Z")) { "Stored end instant differs" }
                    check(created == Instant.parse("2029-12-01T10:00:00.123456Z")) { "Stored creation instant differs" }
                    check(updated == Instant.parse("2029-12-01T10:00:00.123457Z")) { "Stored update instant differs" }
                    check(elapsed == Duration.ofSeconds(1200, 1000)) { "Stored duration differs" }
                    println("V2 synthetic instants verified start=$start end=$end created=$created updated=$updated elapsed=$elapsed")
                }
            }
        }
    }

    @Test
    fun rejectsMismatchedResolvedTimes() = rehearsal {
        withPostgres { source ->
            val snapshot = LegacySnapshot.create(source)
            snapshot.restore { control ->
                control.baseline()
                convertCopy(control.db)
                checkStoredInstants(control.db)
                println("V2 unchanged proof succeeded on equivalent control")
            }
            snapshot.restore { working ->
                working.baseline()
                val db = working.db
                val before = state(db)
                var injected = false
                try {
                    // Do not check converted row values here. The SQL itself must reject the proof.
                    migrateChecked(db, LegacyHistory.BASELINE, fixtureZones) { c ->
                        changeStartZoneOnly(c)
                        injected = true
                    }
                    error("V2 committed inconsistent proof without expected P2002")
                } catch (failure: FlywayException) {
                    val server = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<PSQLException>().firstOrNull()
                    check(injected && server?.sqlState == "P2002" &&
                        server.serverErrorMessage?.message == "Conversion evidence mismatch") {
                        "Expected resolved-time mismatch from V2 SQL"
                    }
                }
                db.migrator().use { c ->
                    c.prove(
                        """NOT EXISTS (SELECT FROM pg_locks WHERE pid IS DISTINCT FROM pg_backend_pid()
                              AND database=(SELECT oid FROM pg_database WHERE datname=current_database())
                              AND (locktype='advisory' OR relation IN ('appointments'::regclass,
                                  'appointments_id_seq'::regclass, 'flyway_schema_history'::regclass)))"""
                    )
                    check(state(c) == before && before.history?.size == 1)
                }
                println("V2 SQL P2002 Conversion evidence mismatch, exact baseline state restored and locks released")
                convertCopy(db)
                checkStoredInstants(db)
            }
            // Both restores compare the original with the captured state again on exit.
            println("V2 valid proof retry succeeded, synthetic source unchanged")
        }
    }

    private fun changeStartZoneOnly(c: Connection) {
        c.prove(
            """(WITH original AS MATERIALIZED (SELECT current_setting('had02.evidence')::jsonb AS p),
                     changed AS MATERIALIZED (
                         SELECT p, set_config('had02.evidence',
                             jsonb_set(p,'{start_time}',to_jsonb('UTC'::text),false)::text,true)::jsonb AS q
                         FROM original)
                SELECT p->>'start_time'='America/Chicago' AND q->>'start_time'='UTC'
                   AND p-'start_time'=q-'start_time' FROM changed)"""
        )
        // Read the live proof again. Only the newly resolved instants can fail the final SQL comparison.
        c.prove(
            """(WITH proof AS (SELECT current_setting('had02.evidence')::jsonb AS q)
                SELECT q->>'pid'=pg_backend_pid()::text AND q->>'tx'=pg_current_xact_id()::text
                   AND q->'last'=to_jsonb(last_value) AND q->'called'=to_jsonb(is_called)
                   AND q->>'start_time'='UTC' AND q->>'end_time'='America/Chicago'
                   AND q->>'created_at'='UTC' AND q->>'updated_at'='UTC'
                   AND q->>'rows'=(SELECT encode(sha256(convert_to(jsonb_agg(a ORDER BY id)::text,'UTF8')),'hex')
                                    FROM appointments a)
                   AND q->>'resolved'<>(SELECT encode(sha256(convert_to(string_agg(concat_ws(':', id,
                           (extract(epoch FROM start_time AT TIME ZONE 'UTC')*1000000)::bigint,
                           (extract(epoch FROM end_time AT TIME ZONE 'America/Chicago')*1000000)::bigint,
                           (extract(epoch FROM created_at AT TIME ZONE 'UTC')*1000000)::bigint,
                           (extract(epoch FROM updated_at AT TIME ZONE 'UTC')*1000000)::bigint
                       ), ',' ORDER BY id),'UTF8')),'hex') FROM appointments)
                   AND (SELECT start_time AT TIME ZONE 'UTC'=timestamptz '2030-01-15 11:00Z'
                            AND start_time AT TIME ZONE 'America/Chicago'=timestamptz '2030-01-15 17:00Z'
                            AND end_time AT TIME ZONE 'America/Chicago'>start_time AT TIME ZONE 'UTC'
                        FROM appointments WHERE id=2)
                FROM proof, appointments_id_seq)"""
        )
        println("V2 only start_time changed Chicago to UTC, row hash and sequence match, resolved digest disagrees")
    }

    @Test
    fun refusesUnownedAndMismatchedTargetsBeforeHistory() = rehearsal {
        withPostgres { db ->
            for ((invalid, state) in listOf(db.withoutOwnershipProof() to "08004", db.withWrongTarget() to "3D000")) {
                expectState(state) { applyV1(invalid) }
                db.migrator().use { c ->
                    c.prove("NOT EXISTS (SELECT FROM pg_class WHERE relnamespace='public'::regnamespace)")
                }
            }
            println("Refused missing live ownership before JDBC and wrong physical target before any history")
        }
    }

    @Test
    fun emptyV1AndRestoredLegacyConvergeAcrossRestarts() = rehearsal {
        withPostgres(restartable = true) { fresh ->
            applyV1(fresh)
            applyV2(fresh)
            fresh.migrator().use { check(it.inspectSequence() == LegacySequence(1, false, null)) }
            insertGenerated(fresh, 1)
            restart(fresh, LegacyHistory.V1)
            val freshSchema = state(fresh).schema
            withReadyCopy { db ->
                convertCopy(db)
                check(state(db).schema == freshSchema) { "Different converted schema or privileges" }
                restart(db, LegacyHistory.BASELINE)
                verifyFixtureRows(db)
                insertGenerated(db, 94)
                println("Fresh and restored schemas, constraints, indexes, owners and grants match")
            }
        }
    }

    @Test
    fun populatedV1RejectsMissingProvenance() = rehearsal {
        withPostgres { db ->
            applyV1(db)
            db.migrator().use(::populateLegacy)
            val before = state(db)
            val missing = runCatching { applyV2(db) }.exceptionOrNull()
            check(missing is LegacyRefusal && missing.category == "zone-missing")
            check(state(db) == before)
            // Even bypassing the time inspector cannot convert these rows without evidence.
            expectState("P2002") { attemptWithoutEvidence(db) }
            check(state(db) == before)
        }
    }

    @Test
    fun rejectsIncompleteAndStaleProofThenRestoresToAnotherPeer() = rehearsal {
        withPostgres { source ->
            val snapshot = LegacySnapshot.create(source)
            snapshot.restore { copy ->
                copy.baseline()
                val before = state(copy.db)
                val faults = mapOf(
                    "missing" to "SELECT set_config('had02.evidence','',true)",
                    "incomplete" to """SELECT set_config('had02.evidence',
                        (current_setting('had02.evidence')::jsonb - 'updated_at')::text,true)""",
                    "stale-row" to "UPDATE appointments SET reason='changed' WHERE id=2",
                    "stale-sequence" to "ALTER SEQUENCE appointments_id_seq RESTART WITH 112",
                    "different-transaction" to """SELECT set_config('had02.evidence',
                        (current_setting('had02.evidence')::jsonb || '{"tx":"0"}'::jsonb)::text,true)"""
                )
                for ((name, sql) in faults) {
                    expectState("P2002") {
                        migrateChecked(copy.db, LegacyHistory.BASELINE, fixtureZones) { it.executeSql(sql) }
                    }
                    check(state(copy.db) == before)
                    println("V2 SQL refused $name evidence, exact baseline and sequence retained")
                }
                snapshot.restore { recovery ->
                    check(recovery.db.properties["db.target.id"] != copy.db.properties["db.target.id"])
                    recovery.baseline()
                    convertCopy(recovery.db)
                    restart(recovery.db, LegacyHistory.BASELINE)
                    verifyFixtureRows(recovery.db)
                    insertGenerated(recovery.db, 94)
                }
                check(state(copy.db) == before)
                println("Independent restore and retry verified, original and failed peer unchanged")
            }
        }
    }

    @Test
    fun detectsChangedInputDuringLockedRecheck() = rehearsal {
        withReadyCopy { db ->
            var changed: DbState? = null
            val failure = runCatching {
                migrateChecked(db, LegacyHistory.BASELINE, fixtureZones, betweenPasses = {
                    db.runtime().use { it.executeSql("UPDATE appointments SET notes='synthetic change' WHERE id=2") }
                    changed = state(db)
                })
            }.exceptionOrNull()
            check(generateSequence(failure) { it.cause }.filterIsInstance<LegacyRefusal>()
                .any { it.category == "changed-input" })
            check(changed != null && state(db) == changed)
            println("Concurrent committed text change detected under lock, working state and baseline unchanged")
        }
    }

    @Test
    fun verifiedRowsStayLockedAgainstCompetingInsert() = rehearsal {
        withReadyCopy { db ->
            db.runtime().use { writer ->
                val pid = writer.strings("SELECT pg_backend_pid()").single().toInt()
                writer.executeSql("SET lock_timeout = '1500ms'")
                migrateChecked(db, LegacyHistory.BASELINE, fixtureZones) { holder ->
                    demonstrateBlocking(holder, writer, pid)
                }
            }
            verifyFixtureRows(db)
        }
    }

    private fun demonstrateBlocking(holder: Connection, writer: Connection, pid: Int) {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val write = pool.submit<String> {
                try {
                    writer.executeSql(
                        """INSERT INTO appointments SELECT 117,patient_id,provider_id,start_time,end_time,
                                   3,type,notes,reason,created_at,updated_at FROM appointments WHERE id=2"""
                    )
                    "inserted"
                } catch (failure: SQLException) {
                    failure.sqlState
                }
            }
            val deadline = System.nanoTime() + SECONDS.toNanos(3)
            val queued = """SELECT EXISTS (SELECT FROM pg_locks WHERE pid=$pid AND NOT granted
                AND mode='RowExclusiveLock' AND relation='appointments'::regclass
                AND pg_backend_pid()=ANY(pg_blocking_pids($pid)))"""
            while (holder.strings(queued).single() != "t") {
                check(!write.isDone && System.nanoTime() < deadline) { "No observed lock contention" }
                Thread.sleep(10)
            }
            check(write.get(4, SECONDS) == "55P03")
            println("Concurrent runtime INSERT observed waiting on migration backend, 55P03, no unverified row")
        } finally {
            pool.shutdownNow()
            check(pool.awaitTermination(5, SECONDS))
        }
    }

    private fun restart(db: DisposablePostgres, history: LegacyHistory) {
        fun server() = db.migrator().use {
            it.strings("SELECT pg_postmaster_start_time()::text UNION ALL SELECT target_id FROM bootstrap.target")
        }
        val before = state(db)
        val old = server()
        db.restartServer()
        val new = server()
        check(old[0] != new[0] && old[1] == new[1] && before == state(db))
        verifyConverted(db, history)
        println("Postmaster start changed ${old[0]} -> ${new[0]}, same target, exact rows, schema, sequence and history")
        checkRerun(db)
    }

    private fun insertGenerated(db: DisposablePostgres, expected: Long) {
        db.runtime().use { c ->
            val id = c.strings(
                """INSERT INTO appointments (patient_id, provider_id, start_time, end_time, status, type, created_at, updated_at)
                   VALUES ('Fresh','Independent','2031-01-01 10:00Z','2031-01-01 10:30Z','SCHEDULED','CHECK_UP',
                           '2030-01-01 10:00Z','2030-01-01 10:00Z') RETURNING id"""
            ).single().toLong()
            check(id == expected)
        }
        db.migrator().use { check(it.inspectSequence() == LegacySequence(expected, true, expected)) }
        println("Generated unused ID $expected, checked sequence separately")
    }

    private fun expectState(expected: String, attempt: () -> Unit) {
        val failure = runCatching(attempt).exceptionOrNull()
        check(generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().any { it.sqlState == expected }) {
            "Expected verified failure SQLSTATE=$expected"
        }
        println("Rehearsal rejected SQLSTATE=$expected")
    }

    private fun rehearsal(test: () -> Unit) {
        try {
            test()
        } catch (failure: SQLException) {
            error("Rehearsal failed SQLSTATE=${failure.sqlState}")
        } catch (_: FlywayException) {
            error("Rehearsal migration failed")
        }
    }
}
