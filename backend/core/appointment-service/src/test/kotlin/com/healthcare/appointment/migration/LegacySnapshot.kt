package com.healthcare.appointment.migration

import com.healthcare.appointment.DisposablePostgres
import com.healthcare.appointment.withPostgres
import java.io.ByteArrayOutputStream
import java.sql.Connection
import org.postgresql.PGConnection

internal val fixtureZones = mapOf(
    "start_time" to "America/Chicago", "end_time" to "America/Chicago",
    "created_at" to "UTC", "updated_at" to "UTC"
)

internal fun Connection.executeSql(sql: String) = createStatement().use { it.execute(sql) }

internal fun Connection.strings(sql: String): List<String> = createStatement().use { query ->
    query.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
}

internal fun Connection.prove(condition: String) = check(strings("SELECT ($condition)::text") == listOf("true")) {
    "Unexpected rehearsal state"
}

internal data class DbState(
    val schema: List<String>,
    val rows: List<String>,
    val position: String,
    val history: List<String>?
) {
    override fun toString() = "Private comparison of ${rows.size} rows"
}

internal fun state(db: DisposablePostgres) = db.migrator().use { it.isReadOnly = true; state(it) }

// Compare catalog definitions and role semantics across installations, not database-local OIDs.
// Keep the complete history (including installation time and principal) for same-target checks.
internal fun state(connection: Connection): DbState = with(connection) {
    val roles = strings("SELECT migration_user FROM bootstrap.target UNION ALL SELECT runtime_user FROM bootstrap.target")
    val schema = strings(
        """WITH objects AS (
               SELECT * FROM pg_class WHERE relnamespace='public'::regnamespace
           ), details AS (
               SELECT relname, relkind::text, relowner::regrole::text AS owner, relacl::text,
                      relpersistence::text, relrowsecurity::text FROM objects
               UNION ALL
               SELECT relname, attname, format_type(atttypid,atttypmod), attnum::text,
                      concat(attidentity,attgenerated,attnotnull,attisdropped,attacl),
                      pg_get_expr(adbin,adrelid)
                 FROM objects o JOIN pg_attribute ON attrelid=o.oid
                 LEFT JOIN pg_attrdef ON adrelid=o.oid AND adnum=attnum WHERE attnum>0
               UNION ALL
               SELECT relname, conname, pg_get_constraintdef(c.oid), convalidated::text,
                      condeferrable::text, condeferred::text
                 FROM objects o JOIN pg_constraint c ON conrelid=o.oid
               UNION ALL
               SELECT relname, pg_get_indexdef(o.oid), indisvalid::text, indisready::text,
                      indimmediate::text, indisunique::text FROM objects o JOIN pg_index ON indexrelid=o.oid
               UNION ALL
               SELECT relname, pg_get_triggerdef(t.oid), tgenabled::text, null, null, null
                 FROM objects o JOIN pg_trigger t ON tgrelid=o.oid
               UNION ALL
               SELECT relname, seqtypid::regtype::text, seqstart::text, seqincrement::text,
                      concat_ws('/',seqmin,seqmax,seqcache,seqcycle), pg_get_serial_sequence('public.appointments','id')
                 FROM objects o JOIN pg_sequence ON seqrelid=o.oid
           ) SELECT row_to_json(d)::text FROM details d"""
    ).map { it.replace(roles[0], "MIGRATOR").replace(roles[1], "RUNTIME") }.sorted()
    val rows = strings("SELECT row_to_json(a)::text FROM appointments a ORDER BY id")
    val position = strings("SELECT concat(last_value, '/', is_called) FROM appointments_id_seq").single()
    val history = if (strings("SELECT to_regclass('public.flyway_schema_history') IS NOT NULL").single() == "t") {
        strings("SELECT row_to_json(h)::text FROM flyway_schema_history h ORDER BY 1")
    } else null
    DbState(schema, rows, position, history)
}

private fun fixture(name: String) = checkNotNull(
    DbState::class.java.getResource("/had02-fixtures/legacy-$name.sql")
).readText()

internal fun populateLegacy(connection: Connection) {
    connection.executeSql(fixture("appointments"))
}

// This is a typed, in-memory logical backup of one verified synthetic shape. No role,
// bootstrap object, history or caller-supplied SQL crosses between targets.
internal class LegacySnapshot private constructor(
    private val original: DisposablePostgres,
    private val schemaSql: String,
    private val binary: ByteArray,
    private val sequence: LegacySequence,
    private val recorded: DbState
) {
    companion object {
        fun create(source: DisposablePostgres): LegacySnapshot = source.migrator().use { c ->
            val schema = fixture("schema")
            c.executeSql(schema)
            populateLegacy(c)
            c.autoCommit = false
            c.executeSql("LOCK TABLE public.appointments IN SHARE MODE")
            c.prove("NOT EXISTS (SELECT FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid())")
            val inspected = inspectLegacy(c, fixtureZones, LegacyHistory.NONE)
            val recorded = state(c)
            val payload = ByteArrayOutputStream()
            val copied = c.unwrap(PGConnection::class.java).copyAPI.copyOut(
                "COPY (SELECT * FROM public.appointments ORDER BY id) TO STDOUT (FORMAT binary)", payload
            )
            check(copied == 5L && copied == recorded.rows.size.toLong() && recorded.history == null)
            c.commit()
            LegacySnapshot(source, schema, payload.toByteArray(), inspected.sequence, recorded)
        }
    }

    fun restore(test: (RestoredCopy) -> Unit) {
        withPostgres(restartable = true) { target ->
            check(original.properties["db.target.id"] != target.properties["db.target.id"])
            target.migrator().use { c ->
                c.autoCommit = false
                c.prove("NOT EXISTS (SELECT FROM pg_class WHERE relnamespace='public'::regnamespace)")
                c.executeSql(schemaSql)
                val copied = c.unwrap(PGConnection::class.java).copyAPI.copyIn(
                    "COPY public.appointments FROM STDIN (FORMAT binary)", binary.inputStream()
                )
                check(copied == recorded.rows.size.toLong())
                c.prepareStatement("SELECT setval('public.appointments_id_seq', ?, ?)").use {
                    it.setLong(1, sequence.last)
                    it.setBoolean(2, sequence.called)
                    it.execute()
                }
                c.commit()
            }
            check(state(target) == recorded)
            check(state(original) == recorded)
            println("Restored binary snapshot to verified empty peer, 5 rows, exact schema, ACLs, sequence and no history")
            test(RestoredCopy(target, capability))
            check(state(original) == recorded)
        }
    }

    private val capability = Any()

    inner class RestoredCopy internal constructor(val db: DisposablePostgres, private val proof: Any) {
        private var used = false

        fun claim(): DisposablePostgres {
            check(proof === capability && !used && db !== original)
            check(state(db) == recorded && state(original) == recorded)
            used = true
            return db
        }

        fun baseline() {
            baselineRestored(this)
        }
    }
}

internal fun withLegacyCopy(test: (DisposablePostgres, DisposablePostgres) -> Unit) = withPostgres { source ->
    LegacySnapshot.create(source).restore { test(source, it.db) }
}

internal fun withReadyCopy(test: (DisposablePostgres) -> Unit) = withPostgres { source ->
    LegacySnapshot.create(source).restore {
        it.baseline()
        test(it.db)
    }
}
