package com.healthcare.appointment.migration

import com.healthcare.appointment.DisposablePostgres
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.util.HexFormat
import java.util.zip.CRC32
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.callback.Callback
import org.flywaydb.core.api.callback.Context
import org.flywaydb.core.api.callback.Event
import org.flywaydb.core.internal.database.postgresql.PostgreSQLConfigurationExtension
import org.springframework.jdbc.datasource.AbstractDataSource

private const val V1 = "db/migration/V1__appointments.sql"
private const val V2 = "had02-rehearsal/V2__appointment_integrity.sql"
private const val V1_HASH = "bd06a67ef06170acef98c9fa13c9ca35c57d5f553426d0439f728854dc5e654a"

private fun resource(path: String) =
    LegacyEvidence::class.java.classLoader.getResources(path).toList().single().openStream().use { it.readBytes() }

private fun reviewed(path: String): ByteArray {
    val bytes = resource(path)
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    val expected = if (path == V1) V1_HASH else resource(V2.removeSuffix(".sql") + ".sha256").decodeToString().trim()
    check(digest == expected) { "Unexpected migration bytes" }
    return bytes
}

private fun checksum(path: String): Int = CRC32().apply {
    reviewed(path).decodeToString().lineSequence().forEach { update(it.toByteArray()) }
}.value.toInt()

internal fun verifyResources() {
    reviewed(V1)
    reviewed(V2)
    println("Rehearsal classpath V1 SHA256=$V1_HASH V2 SHA256=" +
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(reviewed(V2))))
}

private fun flyway(db: DisposablePostgres, callback: Callback? = null, v1Only: Boolean = false): Flyway {
    reviewed(V1)
    if (!v1Only) reviewed(V2)
    val source = object : AbstractDataSource() {
        override fun getConnection() = db.migrator()
        override fun getConnection(username: String, password: String): Connection = throw SQLException("Login override")
    }
    val config = Flyway.configure().dataSource(source).defaultSchema("public").createSchemas(false)
        .cleanDisabled(true).baselineOnMigrate(false).baselineVersion("1").validateOnMigrate(true)
        .lockRetryCount(3).executeInTransaction(true).skipDefaultCallbacks(true).placeholderReplacement(false)
        .loggers(*emptyArray()).locations("classpath:db/migration")
    if (!v1Only) config.locations("classpath:db/migration", "classpath:had02-rehearsal")
    if (callback != null) config.callbacks(callback)
    config.pluginRegister.getPlugin(PostgreSQLConfigurationExtension::class.java).isTransactionalLock = false
    return config.load()
}

internal fun applyV1(db: DisposablePostgres) {
    val runner = flyway(db, v1Only = true)
    check(runner.migrate().migrationsExecuted == 1)
    runner.validate()
    db.migrator().use {
        it.inspectLegacySchema(LegacyHistory.V1)
        it.prove("NOT EXISTS (SELECT FROM appointments)")
    }
}

private fun preflight(db: DisposablePostgres, history: LegacyHistory, zones: Map<String, String>) =
    db.migrator().use { c ->
        c.isReadOnly = true
        c.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        c.autoCommit = false
        c.prove("current_setting('transaction_read_only')='on'")
        inspectLegacy(c, zones, history).also { c.rollback() }
    }

internal fun baselineRestored(copy: LegacySnapshot.RestoredCopy) {
    val db = copy.claim()
    val initial = preflight(db, LegacyHistory.NONE, fixtureZones)
    check(initial.instants.size == 5)
    flyway(db).baseline()
    check(preflight(db, LegacyHistory.BASELINE, fixtureZones) == initial)
    println("Historyless peer passed read-only preflight, explicit baseline 1, checksum absent")
}

private fun Connection.transactionProof(): String {
    prove(
        """EXISTS (SELECT FROM pg_locks WHERE pid=pg_backend_pid() AND granted AND locktype='advisory')
           AND EXISTS (SELECT FROM pg_locks WHERE pid=pg_backend_pid() AND granted
                AND relation='public.appointments'::regclass AND mode='AccessExclusiveLock')
           AND EXISTS (SELECT FROM pg_locks WHERE pid=pg_backend_pid() AND granted
                AND relation='public.appointments_id_seq'::regclass AND mode IN ('ShareRowExclusiveLock','AccessExclusiveLock'))"""
    )
    return strings("SELECT pg_backend_pid() || '/' || pg_current_xact_id()::text").single()
}

// Flyway's before/after-each callbacks bracket the actual resource in the migration transaction.
// Deliberate negative probes can only change the evidence inside this locked test transaction.
internal class LockedPass(
    private val initial: LegacyEvidence,
    private val history: LegacyHistory,
    private val zones: Map<String, String>,
    private val probe: (Connection) -> Unit = {}
) : Callback {
    private var identity: String? = null
    private var conversionZone: String? = null
    var converted = false
        private set

    override fun supports(event: Event, context: Context?) =
        event == Event.BEFORE_EACH_MIGRATE || event == Event.AFTER_EACH_MIGRATE

    override fun canHandleInTransaction(event: Event, context: Context?) = true
    override fun getCallbackName() = "verified-rehearsal"

    override fun handle(event: Event, context: Context) {
        check(context.migrationInfo.version.toString() == "2" && !context.connection.autoCommit)
        val c = context.connection
        if (event == Event.BEFORE_EACH_MIGRATE) {
            lockLegacy(c)
            identity = c.transactionProof()
            val current = inspectLegacy(c, zones, history)
            if (current != initial) throw LegacyRefusal("changed-input")
            if (current.instants.isNotEmpty()) current.bind(c)
            c.prove("current_setting('TimeZone')='UTC'")
            probe(c)
            check(c.transactionProof() == identity)
            conversionZone = c.strings("SHOW TimeZone").single()
            println("V2 before SQL pid/xid=$identity default=UTC TimeZone=$conversionZone")
        } else {
            check(c.transactionProof() == identity)
            check(c.strings("SHOW TimeZone").single() == conversionZone)
            println("V2 after SQL pid/xid=$identity TimeZone=$conversionZone")
            c.prove(
                """(SELECT count(*)=2 AND bool_and(xmin=pg_current_xact_id()::xid)
                   FROM pg_constraint WHERE conrelid='appointments'::regclass AND contype='x')
                   AND NOT EXISTS (SELECT FROM flyway_schema_history WHERE version='2')"""
            )
            converted = true
        }
    }

    fun proveCommit(db: DisposablePostgres) {
        check(converted)
        db.migrator().use { c ->
            c.prove(
                """(SELECT count(*)=1 AND bool_and(success AND xmin::text='${checkNotNull(identity).substringAfter('/')}')
                    FROM flyway_schema_history WHERE version='2')"""
            )
        }
        println("V2 same backend/xid, advisory + table + sequence locks through DDL, matching committed history xmin")
    }
}

internal fun migrateChecked(
    db: DisposablePostgres,
    history: LegacyHistory,
    zones: Map<String, String>,
    betweenPasses: () -> Unit = {},
    probe: (Connection) -> Unit = {}
) {
    val initial = preflight(db, history, zones)
    betweenPasses()
    val callback = LockedPass(initial, history, zones, probe)
    val runner = flyway(db, callback)
    check(runner.migrate().migrationsExecuted == 1)
    callback.proveCommit(db)
    runner.validate()
    verifyConverted(db, history)
    db.migrator().use { check(it.inspectSequence() == initial.sequence) }
}

internal fun applyV2(db: DisposablePostgres) = migrateChecked(db, LegacyHistory.V1, emptyMap())

internal fun convertCopy(db: DisposablePostgres) {
    migrateChecked(db, LegacyHistory.BASELINE, fixtureZones)
    verifyFixtureRows(db)
}

internal fun checkRerun(db: DisposablePostgres) {
    val unchanged = state(db)
    val runner = flyway(db)
    runner.validate()
    check(runner.migrate().migrationsExecuted == 0 && state(db) == unchanged)
    println("Flyway revalidated, 0 additional migrations, exact state unchanged")
}

internal fun verifyConverted(db: DisposablePostgres, history: LegacyHistory) {
    db.migrator().use { c ->
        c.verifySequenceConfig()
        val first = when (history) {
            LegacyHistory.BASELINE -> "type='BASELINE' AND checksum IS NULL AND script='<< Flyway Baseline >>'"
            LegacyHistory.V1 -> "type='SQL' AND script='V1__appointments.sql' AND checksum=${checksum(V1)}"
            LegacyHistory.NONE -> error("Missing history")
        }
        c.prove(
            """(SELECT count(*)=2 AND bool_and(success AND installed_by=current_user)
                      AND count(*) FILTER (WHERE installed_rank=1 AND version='1' AND $first)=1
                      AND count(*) FILTER (WHERE installed_rank=2 AND version='2' AND type='SQL'
                          AND script='V2__appointment_integrity.sql' AND checksum=${checksum(V2)})=1
               FROM flyway_schema_history)"""
        )
        c.prove(
            """(SELECT array_agg(format_type(atttypid,atttypmod) ORDER BY attnum) =
                    ARRAY['bigint','character varying(255)','character varying(255)','timestamp(6) with time zone',
                          'timestamp(6) with time zone','text','text','text','text','timestamp(6) with time zone',
                          'timestamp(6) with time zone','text','bigint']
                      AND bool_and(attnotnull=(attname NOT IN ('reason','notes')) AND (attname='id')=(attidentity='d'))
                FROM pg_attribute WHERE attrelid='appointments'::regclass AND attnum>0 AND NOT attisdropped)
               AND (SELECT count(*)=17 AND bool_and(convalidated AND NOT condeferrable)
                    FROM pg_constraint WHERE conrelid='appointments'::regclass)
               AND pg_get_serial_sequence('public.appointments','id')='public.appointments_id_seq'"""
        )
        c.prove(
            """(SELECT has_table_privilege(runtime_user,'appointments','SELECT')
                  AND has_table_privilege(runtime_user,'appointments','INSERT')
                  AND has_table_privilege(runtime_user,'appointments','UPDATE')
                  AND NOT has_table_privilege(runtime_user,'appointments','DELETE,TRUNCATE,TRIGGER,REFERENCES')
                  AND has_sequence_privilege(runtime_user,'appointments_id_seq','USAGE')
                  AND NOT has_sequence_privilege(runtime_user,'appointments_id_seq','SELECT,UPDATE')
                  AND NOT has_table_privilege(runtime_user,'flyway_schema_history','SELECT,INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER,REFERENCES')
                  AND NOT has_any_column_privilege(runtime_user,'flyway_schema_history','SELECT,INSERT,UPDATE,REFERENCES')
                  AND NOT EXISTS (SELECT FROM pg_class WHERE relnamespace='public'::regnamespace AND relowner<>current_user::regrole)
                FROM bootstrap.target)"""
        )
        println("PostgreSQL ${c.strings("SHOW server_version").single().substringBefore(' ')} verified restricted roles, " +
            "bootstrap.btree_gist, history 1=$history 2=SQL, Flyway V2 CRC32=${checksum(V2)}")
    }
}

// Negative control on a populated, genuine V1 stand-in only.
internal fun attemptWithoutEvidence(db: DisposablePostgres) {
    db.migrator().use {
        it.inspectLegacySchema(LegacyHistory.V1)
        it.prove("EXISTS (SELECT FROM appointments)")
    }
    flyway(db).migrate()
}
