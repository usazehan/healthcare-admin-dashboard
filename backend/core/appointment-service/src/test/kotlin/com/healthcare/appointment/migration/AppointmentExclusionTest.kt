package com.healthcare.appointment.migration

import com.healthcare.appointment.DisposablePostgres
import com.healthcare.appointment.withPostgres
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException

class AppointmentExclusionTest {
    private val patient = "appointments_active_patient_excl"
    private val provider = "appointments_active_provider_excl"

    @Test
    fun immediatePartialGistMetadata() = converted { _, runtime ->
        val expected = mutableMapOf(patient to "patient_id", provider to "provider_id")
        val query = """
            SELECT c.conname, a.attname, pg_get_expr(i.indexprs, i.indrelid), pg_get_expr(i.indpred, i.indrelid),
                   c.convalidated AND NOT c.condeferrable AND NOT c.condeferred
                   AND cardinality(c.conexclop) = 2 AND c.conexclop[1] = '=(text,text)'::regoperator
                   AND c.conexclop[2] = '&&(anyrange,anyrange)'::regoperator
                   AND i.indisvalid AND i.indisready AND i.indislive AND i.indisexclusion AND i.indimmediate
                   AND i.indnkeyatts = 2 AND i.indnatts = 2 AND i.indkey[1] = 0 AND am.amname = 'gist'
              FROM pg_constraint c
              JOIN pg_index i ON i.indexrelid = c.conindid AND i.indrelid = c.conrelid
              JOIN pg_class idx ON idx.oid = i.indexrelid
              JOIN pg_am am ON am.oid = idx.relam
              JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
             WHERE c.conrelid = 'appointments'::regclass AND c.contype = 'x'
        """
        runtime.createStatement().use { statement ->
            statement.executeQuery(query).use { result ->
                while (result.next()) {
                    check(expected.remove(result.getString(1)) == result.getString(2)) { "Wrong exclusion key" }
                    check(result.getString(3) == "tstzrange(start_time, end_time, '[)'::text)") { "Wrong range" }
                    check(result.getString(4) == "(status = ANY (ARRAY['SCHEDULED'::text, 'CONFIRMED'::text]))") {
                        "Wrong active predicate"
                    }
                    check(result.getBoolean(5)) { "Invalid exclusion operators, timing or index" }
                }
            }
        }
        check(expected.isEmpty())
        println("V2 exclusions verified separately: immediate validated GiST, = and &&, [), exactly two active states")
    }

    @Test
    fun boundaryWritesRequireChecksAndNonNulls() = converted { _, runtime ->
        runtime.write(
            """INSERT INTO appointments (id, patient_id, provider_id, start_time, end_time, created_at, updated_at,
                                         status, type, reason, notes, cancellation_reason, version)
               VALUES (9223372036854775807, '0' || repeat('-',127), 'Z' || repeat('_',127),
                       '2030-01-01 00:00:00.123456+00', '2030-01-01 00:00:00.123457+00',
                       '2029-01-01 00:00:00.000001+00', '2029-01-01 00:00:00.000002+00',
                       'CANCELLED', 'SPECIALIST', repeat('🌱',500), repeat('🌱',1000), repeat('🌱',500), 9007199254740991)"""
        )
        runtime.write(insert(1, "A", "9", "SCHEDULED"))
        runtime.write(
            """UPDATE appointments SET created_at = '0001-01-01 00:00:00+00 BC',
                   updated_at = '9999-12-31 23:59:59.999999+00' WHERE id = 1"""
        )
        check(runtime.truth(
            """SELECT count(*) = 2 AND bool_and(CASE WHEN id = 1 THEN
                  version = 1 AND reason IS NULL AND notes IS NULL AND cancellation_reason = ''
                  AND created_at = '0001-01-01 00:00:00+00 BC' AND updated_at = '9999-12-31 23:59:59.999999+00'
               ELSE id = 9223372036854775807 AND version = 9007199254740991
                  AND start_time = '2030-01-01 00:00:00.123456+00' AND end_time - start_time = interval '1 microsecond'
                  AND updated_at - created_at = interval '1 microsecond'
                  AND reason IS NOT NULL AND notes IS NOT NULL
                  AND reason = repeat('🌱',500) AND notes = repeat('🌱',1000) AND cancellation_reason = repeat('🌱',500)
               END) FROM appointments"""
        ))
        val invalid = mapOf(
            "id" to listOf("0", "-1"),
            "patient_id" to listOf("''", "'_a'", "'a/b'", "repeat('a',129)", "E'a\\n'"),
            "provider_id" to listOf("'-a'", "' z'", "'é'", "repeat('b',129)"),
            "start_time" to listOf("'-infinity'"),
            "end_time" to listOf("'infinity'"),
            "created_at" to listOf("'infinity'", "created_at - interval '1 microsecond'"),
            "updated_at" to listOf("'-infinity'", "updated_at + interval '1 microsecond'"),
            "status" to listOf("'scheduled'", "'1'"),
            "type" to listOf("'APPOINTMENT_TYPE_SPECIALIST'", "'0'"),
            "reason" to listOf("repeat('🌱',501)"),
            "notes" to listOf("repeat('🌱',1001)"),
            "cancellation_reason" to listOf("repeat('🌱',501)"),
            "version" to listOf("0", "9007199254740992")
        )
        for ((column, values) in invalid) {
            for (value in values) {
                runtime.reject("UPDATE appointments SET $column = $value WHERE id = 1", "23514", "appointments_${column}_check")
            }
            if (column !in setOf("reason", "notes")) {
                runtime.reject("UPDATE appointments SET $column = NULL WHERE id = 1", "23502", column)
            }
        }
        for (end in listOf("start_time", "start_time - interval '1 microsecond'")) {
            runtime.reject("UPDATE appointments SET end_time = $end WHERE id = 1", "23514", "appointments_interval_check")
        }
        println("V2 raw writes: ${invalid.values.sumOf { it.size } + 2} CHECK and ${invalid.size - 2} NOT NULL failures, rows unchanged")
    }

    @Test
    fun activeMatrixAndTerminalReuse() = converted { _, runtime ->
        var id = 0
        val active = listOf("SCHEDULED", "CONFIRMED")
        for (first in active) for (second in active) {
            val p = "Patient$id"
            val r = "Provider$id"
            runtime.write(insert(++id, p, r, first))
            for ((start, end) in listOf(10 to 30, 20 to 40, 15 to 25)) {
                runtime.reject(insert(++id, p, "other", second, start, end), "23P01", patient)
                runtime.reject(insert(++id, "other", r, second, start, end), "23P01", provider)
            }
            runtime.write(insert(++id, p, r, second, 0, 10))
            runtime.write(insert(++id, p, r, second, 30, 40))
            runtime.write(insert(++id, p.lowercase(), r.lowercase(), second))
            runtime.write(insert(++id, "A$id", "B$id", second))
        }
        val original = ++id
        runtime.write(insert(original, "self", "self", "CONFIRMED"))
        runtime.write("UPDATE appointments SET start_time = ${minute(11)} WHERE id = $original")
        runtime.write("UPDATE appointments SET status = 'CANCELLED', cancellation_reason = 'changed' WHERE id = $original")
        runtime.write(insert(++id, "self", "self", "SCHEDULED"))
        for (terminal in listOf("CANCELLED", "COMPLETED", "NO_SHOW")) {
            repeat(2) { runtime.write(insert(++id, "self", "self", terminal)) }
        }
        runtime.noActiveOverlap()
        println("V2 matrix: 24 named 23P01 rejections across both parties, four status pairs and three interval shapes")
    }

    @Test
    fun racingInsertsAndEditsReachPostgresTogether() = converted { database, observer ->
        database.runtime().use { left ->
            database.runtime().use { right ->
                val writers = listOf(left, right)
                val pids = writers.map { it.pid() }
                check((pids + observer.pid()).toSet().size == 3)
                val conflicts = linkedMapOf(
                    "patient" to setOf(patient), "provider" to setOf(provider),
                    "both" to setOf(patient, provider), "distinct" to emptySet()
                )
                var id = 0
                for (edit in listOf(false, true)) for ((label, names) in conflicts) {
                    if (edit && names.isEmpty()) continue
                    val ids = listOf(++id, ++id)
                    val sql = ids.mapIndexed { index, key ->
                        val p = "P${if (patient in names) ids.first() else key}"
                        val r = "R${if (provider in names) ids.first() else key}"
                        val status = if (index == 0) "SCHEDULED" else "CONFIRMED"
                        val start = 10 + index * 5
                        if (edit) {
                            val original = 40 + index * 20
                            observer.write(insert(key, p, r, status, original, original + 10))
                            """UPDATE appointments SET start_time = ${minute(start)}, end_time = ${minute(start + 20)},
                                      version = 2, updated_at = updated_at + interval '1 second' WHERE id = $key"""
                        } else {
                            insert(key, p, r, status, start, start + 20)
                        }
                    }
                    val before = observer.rows()
                    val results = race(observer, writers, pids, sql)
                    val winners = results.indices.filter { results[it].state == "commit" }
                    check(winners.size == if (names.isEmpty()) 2 else 1) { "Invalid commit count for $label" }
                    val loser = results.singleOrNull { it.state != "commit" }
                    if (loser != null) {
                        check(loser.state == "40P01" || (loser.state == "23P01" && loser.constraint in names)) {
                            "Unexpected conflict for $label"
                        }
                    }
                    // Compare every column, including the losing edit's original audit values and version.
                    val committed = winners.associate { ids[it].toLong() to checkNotNull(results[it].row) }
                    check(observer.rows() == before + committed) { "Unexpected committed state for $label" }
                    observer.noActiveOverlap()
                    val operation = if (edit) "edit" else "insert"
                    val winner = winners.joinToString("+") { if (it == 0) "left" else "right" }
                    val conflict = loser?.let { it.constraint ?: "deadlock" } ?: "none"
                    println("V2 race $operation $label: barrier=2 queued=2 winner=$winner loser=${loser?.state ?: "none"} $conflict")
                }
            }
        }
    }

    private class Outcome(val state: String, val row: String? = null, val constraint: String? = null)

    private fun race(
        observer: Connection,
        writers: List<Connection>,
        pids: List<Int>,
        sql: List<String>
    ): List<Outcome> {
        val pool = Executors.newFixedThreadPool(2)
        val barrier = CyclicBarrier(2)
        try {
            observer.autoCommit = false
            val futures = try {
                // Keep both actual statements queued until the third session sees both lock requests.
                observer.createStatement().use { it.execute("LOCK TABLE appointments IN SHARE MODE") }
                val pending = writers.mapIndexed { index, connection ->
                    pool.submit<Outcome> {
                        connection.autoCommit = false
                        try {
                            check(connection.truth("SELECT pg_current_xact_id() IS NOT NULL"))
                            barrier.await(5, SECONDS)
                            val row = connection.createStatement().use { statement ->
                                statement.executeQuery(sql[index] + " RETURNING to_jsonb(appointments)::text").use {
                                    check(it.next())
                                    it.getString(1).also { _ -> check(!it.next()) }
                                }
                            }
                            connection.commit() // Each writer commits without waiting for the other.
                            Outcome("commit", row)
                        } catch (failure: PSQLException) {
                            connection.rollback()
                            val server = checkNotNull(failure.serverErrorMessage)
                            when (failure.sqlState) {
                                "23P01" -> Outcome("23P01", constraint = checkNotNull(server.constraint))
                                "40P01" -> {
                                    check(server.message == "deadlock detected" &&
                                        pids.all { server.detail?.contains("Process $it waits") == true })
                                    Outcome("40P01")
                                }
                                else -> error("Unexpected writer SQLSTATE ${failure.sqlState}")
                            }
                        } finally {
                            connection.rollback()
                            connection.autoCommit = true
                        }
                    }
                }
                val deadline = System.nanoTime() + SECONDS.toNanos(5)
                while (!observer.truth(
                        """SELECT count(DISTINCT pid) = 2 FROM pg_locks
                            WHERE pid IN (${pids.joinToString()}) AND relation = 'appointments'::regclass
                              AND mode = 'RowExclusiveLock' AND NOT granted"""
                    )) {
                    check(System.nanoTime() < deadline && pending.none { it.isDone }) { "Missing simultaneous writers" }
                    Thread.sleep(5)
                }
                pending
            } finally {
                observer.rollback()
                observer.autoCommit = true
            }
            return futures.map { it.get(15, SECONDS) }
        } finally {
            pool.shutdownNow()
            check(pool.awaitTermination(15, SECONDS)) { "Writer threads did not terminate" }
        }
    }

    private fun converted(test: (DisposablePostgres, Connection) -> Unit) = withPostgres { database ->
        try {
            applyV1(database)
            applyV2(database)
            database.runtime().use { test(database, it) }
        } catch (failure: SQLException) {
            error("Unexpected constraint probe SQLSTATE ${failure.sqlState}")
        } catch (_: ExecutionException) {
            error("Independent writer failed")
        } catch (_: org.flywaydb.core.api.FlywayException) {
            error("Constraint fixture migration failed")
        }
    }

    private fun minute(offset: Int) = "timestamptz '2030-02-01 12:00+00' + $offset * interval '1 minute'"

    private fun insert(id: Int, p: String, r: String, status: String, start: Int = 10, end: Int = 30) =
        """INSERT INTO appointments (id, patient_id, provider_id, start_time, end_time, status, type, created_at, updated_at)
           VALUES ($id, '$p', '$r', ${minute(start)}, ${minute(end)}, '$status', 'CONSULTATION', ${minute(0)}, ${minute(1)})"""

    private fun Connection.write(sql: String) {
        createStatement().use { check(it.executeUpdate(sql) == 1) }
    }

    private fun Connection.reject(sql: String, state: String, name: String) {
        val before = rows()
        try {
            write(sql)
            error("Expected rejection for $name")
        } catch (failure: PSQLException) {
            val detail = checkNotNull(failure.serverErrorMessage)
            val actual = if (state == "23502") detail.column else detail.constraint
            check(failure.sqlState == state && actual == name) { "Expected $state for $name" }
        }
        check(rows() == before) { "Rejection changed appointment state" }
    }

    private fun Connection.noActiveOverlap() {
        check(truth(
            """SELECT NOT EXISTS (SELECT FROM appointments a JOIN appointments b ON a.id < b.id
                  AND a.status IN ('SCHEDULED','CONFIRMED') AND b.status IN ('SCHEDULED','CONFIRMED')
                  AND (a.patient_id = b.patient_id OR a.provider_id = b.provider_id)
                  AND a.start_time < b.end_time AND a.end_time > b.start_time)"""
        ))
    }

    private fun Connection.pid() = createStatement().use { statement ->
        statement.executeQuery("SELECT pg_backend_pid()").use {
            check(it.next())
            it.getInt(1)
        }
    }

    private fun Connection.truth(query: String) = createStatement().use { statement ->
        statement.executeQuery(query).use { it.next() && it.getBoolean(1) && !it.next() }
    }

    private fun Connection.rows() = createStatement().use { statement ->
        statement.executeQuery("SELECT id, to_jsonb(a)::text FROM appointments a").use { result ->
            buildMap { while (result.next()) put(result.getLong(1), result.getString(2)) }
        }
    }
}
