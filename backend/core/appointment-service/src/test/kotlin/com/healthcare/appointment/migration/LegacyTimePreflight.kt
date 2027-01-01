package com.healthcare.appointment.migration

import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.HexFormat

private val timeColumns = listOf("start_time", "end_time", "created_at", "updated_at")
private val reference = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
private val supported = Instant.parse("0000-01-01T00:00:00Z")..Instant.parse("9999-12-31T23:59:59.999999Z")

internal fun resolveLegacyTime(value: LocalDateTime, zone: String): Instant {
    if (zone.isBlank()) throw LegacyRefusal("zone-missing")
    if (value.year !in 0..9999 || value.nano % 1000 != 0) throw LegacyRefusal("time-range")
    val offsets = try {
        ZoneId.of(zone).rules.getValidOffsets(value)
    } catch (_: DateTimeException) {
        throw LegacyRefusal("zone-unknown")
    }
    if (offsets.size != 1) throw LegacyRefusal(if (offsets.isEmpty()) "time-gap" else "time-fold")
    return value.toInstant(offsets.first()).also { if (it !in supported) throw LegacyRefusal("time-range") }
}

internal class LegacyEvidence(
    connection: Connection,
    val instants: Map<Long, Map<String, Instant>>,
    val sequence: LegacySequence,
    private val zones: Map<String, String>,
    private val rowDigest: String
) {
    // Equality compares the input across passes. Only a locked inspection issues a binding
    // for the transaction that actually inspected those rows, never the read-only preview.
    private val transaction = connection.createStatement().use { statement ->
        statement.executeQuery(
            """SELECT pg_backend_pid(),pg_current_xact_id()::text
               WHERE NOT current_setting('transaction_read_only')::boolean
                 AND EXISTS (SELECT FROM pg_locks WHERE pid=pg_backend_pid() AND granted
                             AND relation='public.appointments'::regclass AND mode='AccessExclusiveLock')
                 AND EXISTS (SELECT FROM pg_locks WHERE pid=pg_backend_pid() AND granted
                             AND relation='public.appointments_id_seq'::regclass
                             AND mode IN ('ShareRowExclusiveLock','AccessExclusiveLock'))"""
        ).use { if (it.next()) it.getInt(1) to it.getString(2) else null }
    }

    override fun equals(other: Any?) = other is LegacyEvidence && instants == other.instants &&
        sequence == other.sequence && zones == other.zones && rowDigest == other.rowDigest

    override fun hashCode() = rowDigest.hashCode()

    override fun toString() = "Reviewed legacy rows: ${instants.size}"

    // Only digests and zone names enter the transaction-local setting. The SQL re-derives both
    // digests and compares every field, including the live sequence position and transaction.
    fun bind(connection: Connection) {
        check(!connection.autoCommit && !connection.isReadOnly && instants.isNotEmpty())
        val (pid, tx) = checkNotNull(transaction) { "Locked inspection required" }
        val resolved = instants.entries.sortedBy { it.key }.joinToString(",") { (id, times) ->
            timeColumns.joinToString(":", prefix = "$id:") { column ->
                val value = times.getValue(column)
                (value.epochSecond * 1_000_000 + value.nano / 1000).toString()
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(resolved.toByteArray())
        connection.prepareStatement(
            """SELECT set_config('had02.evidence', jsonb_build_object(
                   'start_time', ?::text, 'end_time', ?::text, 'created_at', ?::text, 'updated_at', ?::text,
                   'rows', ?::text, 'resolved', ?::text, 'last', ?::bigint, 'called', ?::boolean,
                   'pid', pg_backend_pid(), 'tx', pg_current_xact_id()::text)::text, true)
               WHERE pg_backend_pid()=? AND pg_current_xact_id()::text=?"""
        ).use { statement ->
            timeColumns.forEachIndexed { i, column -> statement.setString(i + 1, zones.getValue(column)) }
            statement.setString(5, rowDigest)
            statement.setString(6, HexFormat.of().formatHex(digest))
            statement.setLong(7, sequence.last)
            statement.setBoolean(8, sequence.called)
            statement.setInt(9, pid)
            statement.setString(10, tx)
            statement.executeQuery().use { check(it.next()) { "Stale inspection transaction" } }
        }
    }
}

private class Period(val party: String, val start: Instant, val end: Instant)

private fun rejectOverlaps(periods: List<Period>, category: String) {
    val ends = mutableMapOf<String, Instant>()
    for (period in periods.sortedBy { it.start }) {
        val previousEnd = ends.put(period.party, period.end)
        if (previousEnd != null && previousEnd > period.start) throw LegacyRefusal(category)
    }
}

/** Read-only on the restored copy, then repeated in full after locking inside the V2 transaction. */
internal fun inspectLegacy(connection: Connection, zones: Map<String, String>, history: LegacyHistory): LegacyEvidence {
    connection.inspectLegacySchema(history)
    val instants = sortedMapOf<Long, Map<String, Instant>>()
    val patients = mutableListOf<Period>()
    val providers = mutableListOf<Period>()
    connection.createStatement().use { statement ->
        statement.executeQuery("SELECT * FROM public.appointments ORDER BY id").use { rows ->
            while (rows.next()) {
                val id = rows.getLong("id")
                if (id <= 0 || id in instants) throw LegacyRefusal("id")
                for (column in listOf("patient_id", "provider_id")) {
                    if (!reference.matches(rows.getString(column))) throw LegacyRefusal(column)
                }
                for (column in listOf("status", "type")) {
                    if (rows.getInt(column) !in 0..4) throw LegacyRefusal(column)
                }
                for ((column, limit) in listOf("reason" to 500, "notes" to 1000)) {
                    val text = rows.getString(column) ?: continue
                    if (text.codePointCount(0, text.length) > limit) throw LegacyRefusal(column)
                }
                val times = timeColumns.associateWith { column ->
                    val zone = zones[column] ?: throw LegacyRefusal("zone-missing")
                    resolveLegacyTime(rows.getObject(column, LocalDateTime::class.java), zone)
                }
                instants[id] = times
                val start = times.getValue("start_time")
                val end = times.getValue("end_time")
                if (end <= start) throw LegacyRefusal("interval")
                if (rows.getInt("status") in 0..1) {
                    patients += Period(rows.getString("patient_id"), start, end)
                    providers += Period(rows.getString("provider_id"), start, end)
                }
            }
        }
    }
    rejectOverlaps(patients, "patient-overlap")
    rejectOverlaps(providers, "provider-overlap")
    if (instants.isNotEmpty()) verifyResolution(connection, zones, instants)
    val sequence = connection.inspectSequence()
    val digest = connection.createStatement().use { statement ->
        statement.executeQuery(
            """SELECT count(*), encode(sha256(convert_to(coalesce(jsonb_agg(a ORDER BY id),'[]')::text,'UTF8')),'hex')
               FROM public.appointments a"""
        ).use { result ->
            check(result.next())
            if (result.getLong(1) != instants.size.toLong()) throw LegacyRefusal("cardinality")
            result.getString(2)
        }
    }
    return LegacyEvidence(connection, instants, sequence, zones.toMap(), digest)
}

// Java and PostgreSQL can have different time zone databases and offset sign conventions.
// Ask PostgreSQL for each actual conversion, independently of the ZoneRules calculation.
private fun verifyResolution(connection: Connection, zones: Map<String, String>, instants: Map<Long, Map<String, Instant>>) {
    val projections = timeColumns.joinToString { "$it AT TIME ZONE ?::text" }
    try {
        connection.prepareStatement("SELECT id, $projections FROM public.appointments ORDER BY id").use { statement ->
            timeColumns.forEachIndexed { i, column -> statement.setString(i + 1, zones.getValue(column)) }
            statement.executeQuery().use { rows ->
                for ((id, times) in instants) {
                    if (!rows.next() || rows.getLong(1) != id) throw LegacyRefusal("cardinality")
                    timeColumns.forEachIndexed { i, column ->
                        val actual = rows.getObject(i + 2, OffsetDateTime::class.java).toInstant()
                        if (actual != times.getValue(column)) throw LegacyRefusal("time-conflict")
                    }
                }
                if (rows.next()) throw LegacyRefusal("cardinality")
            }
        }
    } catch (failure: SQLException) {
        if (failure.sqlState == "22023") throw LegacyRefusal("zone-unknown")
        throw failure
    }
}
