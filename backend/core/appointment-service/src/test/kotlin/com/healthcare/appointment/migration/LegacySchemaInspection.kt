package com.healthcare.appointment.migration

import java.sql.Connection

internal class LegacyRefusal(val category: String) : IllegalStateException("Legacy preflight refused ($category)")

internal enum class LegacyHistory { NONE, V1, BASELINE }

internal data class LegacySequence(val last: Long, val called: Boolean, val maximumId: Long?) {
    val next: Long
        get() = if (called) Math.addExact(last, 1) else last
}

private fun Connection.requireCatalog(category: String, query: String) {
    createStatement().use { statement ->
        statement.executeQuery(query).use { rows ->
            if (!rows.next() || !rows.getBoolean(1) || rows.next()) throw LegacyRefusal(category)
        }
    }
}

private fun Connection.inspectHistory(history: LegacyHistory) {
    requireCatalog(
        "history",
        """SELECT NOT EXISTS (SELECT FROM pg_class WHERE relname='flyway_schema_history'
              AND relnamespace<>'public'::regnamespace)"""
    )
    if (history == LegacyHistory.NONE) {
        requireCatalog("history", "SELECT to_regclass('public.flyway_schema_history') IS NULL")
        return
    }
    requireCatalog(
        "history",
        """SELECT array_agg(attname::text ORDER BY attnum) = ARRAY['installed_rank','version','description',
                     'type','script','checksum','installed_by','installed_on','execution_time','success']
              AND array_agg(format_type(atttypid, atttypmod) ORDER BY attnum) =
                  ARRAY['integer','character varying(50)','character varying(200)','character varying(20)',
                        'character varying(1000)','integer','character varying(100)','timestamp without time zone',
                        'integer','boolean']
              AND bool_and(attnotnull = (attname NOT IN ('version','checksum')) AND attacl IS NULL
                           AND atthasdef = (attname='installed_on') AND attidentity='' AND NOT attisdropped)
           FROM pg_attribute WHERE attrelid=to_regclass('public.flyway_schema_history') AND attnum>0"""
    )
    requireCatalog(
        "history",
        """SELECT relkind='r' AND relowner=current_user::regrole AND relacl IS NULL
              AND NOT (relrowsecurity OR relhasrules OR relhastriggers)
              AND (SELECT count(*)=2 AND bool_and(indisvalid AND indisready AND
                        ((indisprimary AND indkey::text='1' AND indexrelid=to_regclass('public.flyway_schema_history_pk'))
                          OR (NOT indisunique AND indkey::text='10'
                              AND indexrelid=to_regclass('public.flyway_schema_history_s_idx'))))
                   FROM pg_index WHERE indrelid=c.oid)
              AND NOT has_table_privilege(runtime_user, c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER,REFERENCES')
           FROM pg_class c CROSS JOIN bootstrap.target WHERE c.oid='public.flyway_schema_history'::regclass"""
    )
    // The fixed V1 Flyway checksum is CRC32 over the lines, distinct from the raw resource SHA-256.
    val origin = when (history) {
        LegacyHistory.V1 -> "type='SQL' AND script='V1__appointments.sql' AND description='appointments' AND checksum=1311275011"
        LegacyHistory.BASELINE -> "type='BASELINE' AND description='<< Flyway Baseline >>' AND script=description AND checksum IS NULL"
        LegacyHistory.NONE -> error("Unexpected history")
    }
    requireCatalog(
        "history",
        """SELECT count(*)=1 AND bool_and(installed_rank=1 AND version='1' AND success AND
                   installed_by=current_user AND ($origin)) FROM public.flyway_schema_history"""
    )
}

internal fun Connection.inspectLegacySchema(history: LegacyHistory) {
    inspectHistory(history)
    val extraRelations = if (history == LegacyHistory.NONE) "" else
        ",'flyway_schema_history','flyway_schema_history_pk','flyway_schema_history_s_idx'"
    requireCatalog(
        "shape",
        """SELECT to_regclass('public.appointments') IS NOT NULL
              AND NOT EXISTS (SELECT FROM pg_class WHERE relnamespace='public'::regnamespace AND
                    (relname NOT IN ('appointments','appointments_pkey','appointments_id_seq'$extraRelations)
                     OR relowner<>current_user::regrole OR relpersistence<>'p'))
              AND NOT EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace)
              AND NOT EXISTS (SELECT FROM pg_type WHERE typnamespace='public'::regnamespace
                     AND typname NOT IN ('appointments','_appointments','flyway_schema_history','_flyway_schema_history'))"""
    )
    requireCatalog(
        "shape",
        """SELECT array_agg(attname::text ORDER BY attnum) = ARRAY['id','patient_id','provider_id','start_time',
                        'end_time','status','type','notes','reason','created_at','updated_at']
              AND array_agg(format_type(atttypid, atttypmod) ORDER BY attnum) =
                   ARRAY['bigint','character varying(255)','character varying(255)','timestamp(6) without time zone',
                         'timestamp(6) without time zone','smallint','smallint','text','text',
                         'timestamp(6) without time zone','timestamp(6) without time zone']
              AND bool_and(attnotnull=(attname NOT IN ('notes','reason')) AND attgenerated='' AND NOT atthasdef
                       AND NOT attisdropped AND attcollation=(SELECT typcollation FROM pg_type WHERE oid=atttypid))
           FROM pg_attribute WHERE attrelid='public.appointments'::regclass AND attnum>0"""
    )
    requireCatalog(
        "identity",
        """SELECT pg_get_serial_sequence('public.appointments','id')='public.appointments_id_seq'
              AND (SELECT bool_and(CASE WHEN attname='id' THEN attidentity='d' ELSE attidentity='' END)
                   FROM pg_attribute WHERE attrelid='public.appointments'::regclass AND attnum>0)
              AND EXISTS (SELECT FROM pg_depend WHERE classid='pg_class'::regclass
                    AND objid=to_regclass('public.appointments_id_seq') AND refclassid='pg_class'::regclass
                    AND refobjid='public.appointments'::regclass AND refobjsubid=1 AND deptype='i')"""
    )
    requireCatalog(
        "shape",
        """SELECT relkind='r' AND NOT (relispartition OR relhassubclass OR relrowsecurity OR relforcerowsecurity)
              AND NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid=c.oid)
              AND NOT EXISTS (SELECT FROM pg_rewrite WHERE ev_class=c.oid)
              AND NOT EXISTS (SELECT FROM pg_inherits WHERE inhrelid=c.oid)
              AND (SELECT count(*)=1 AND bool_and(contype='p' AND conname='appointments_pkey' AND convalidated
                       AND NOT condeferrable AND conkey=ARRAY[1]::smallint[] AND conindid=to_regclass('public.appointments_pkey'))
                   FROM pg_constraint WHERE conrelid=c.oid OR confrelid=c.oid)
              AND (SELECT count(*)=1 AND bool_and(indisvalid AND indisready AND indisprimary AND indimmediate
                       AND indkey::text='1' AND indpred IS NULL AND indexprs IS NULL
                       AND pg_get_indexdef(indexrelid)='CREATE UNIQUE INDEX appointments_pkey ON public.appointments USING btree (id)')
                   FROM pg_index WHERE indrelid=c.oid)
              AND NOT EXISTS (
                  SELECT FROM pg_depend d WHERE d.refclassid='pg_class'::regclass AND d.refobjid=c.oid
                    AND NOT ((d.classid='pg_type'::regclass AND d.objid=c.reltype)
                       OR (d.classid='pg_class'::regclass AND d.objid IN
                             (c.reltoastrelid,'public.appointments_id_seq'::regclass,'public.appointments_pkey'::regclass))
                       OR (d.classid='pg_constraint'::regclass AND d.objid IN
                             (SELECT oid FROM pg_constraint WHERE conrelid=c.oid AND contype='p'))))
              AND NOT EXISTS (SELECT FROM pg_depend WHERE refclassid='pg_class'::regclass
                           AND refobjid='public.appointments_id_seq'::regclass)
           FROM pg_class c WHERE c.oid='public.appointments'::regclass"""
    )
    requireCatalog(
        "grants",
        """SELECT migration_user=current_user AND current_user=session_user
              AND EXISTS (SELECT FROM pg_extension WHERE extname='btree_gist' AND extnamespace='bootstrap'::regnamespace)
              AND (SELECT count(*)=2 AND bool_and(rolcanlogin AND NOT (rolsuper OR rolcreaterole OR rolcreatedb
                        OR rolreplication OR rolbypassrls OR has_database_privilege(oid,current_database(),'CREATE,TEMP')
                        OR EXISTS (SELECT FROM pg_auth_members WHERE member=pg_roles.oid))
                        AND has_schema_privilege(oid,'public','CREATE')=(rolname=migration_user))
                   FROM pg_roles WHERE rolname IN (runtime_user,migration_user))
              AND NOT has_schema_privilege(runtime_user,'bootstrap','USAGE,CREATE')
              AND NOT has_schema_privilege(migration_user,'bootstrap','CREATE')
              AND has_table_privilege(runtime_user,'public.appointments','SELECT')
              AND has_table_privilege(runtime_user,'public.appointments','INSERT')
              AND has_table_privilege(runtime_user,'public.appointments','UPDATE')
              AND NOT has_table_privilege(runtime_user,'public.appointments','DELETE,TRUNCATE,TRIGGER,REFERENCES')
              AND has_sequence_privilege(runtime_user,'public.appointments_id_seq','USAGE')
              AND NOT has_sequence_privilege(runtime_user,'public.appointments_id_seq','SELECT,UPDATE')
              AND NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid='public.appointments'::regclass AND attacl IS NOT NULL)
              AND NOT EXISTS (SELECT FROM pg_class c, aclexplode(c.relacl) a
                   WHERE c.oid IN ('public.appointments'::regclass,'public.appointments_id_seq'::regclass)
                     AND (a.grantee NOT IN (c.relowner, runtime_user::regrole) OR a.is_grantable))
           FROM bootstrap.target"""
    )
    verifySequenceConfig()
}

internal fun Connection.verifySequenceConfig() {
    requireCatalog(
        "sequence-config",
        """SELECT seqtypid='bigint'::regtype AND seqstart=1 AND seqincrement=1 AND seqmin=1
                    AND seqmax=9223372036854775807 AND seqcache=1 AND NOT seqcycle
           FROM pg_sequence WHERE seqrelid=to_regclass('public.appointments_id_seq')"""
    )
}

internal fun Connection.inspectSequence(): LegacySequence = createStatement().use { statement ->
    statement.executeQuery(
        "SELECT last_value,is_called,(SELECT max(id) FROM public.appointments) FROM public.appointments_id_seq"
    ).use { result ->
        check(result.next())
        val state = LegacySequence(result.getLong(1), result.getBoolean(2), result.getObject(3) as Long?)
        if (state.called && state.last == Long.MAX_VALUE) throw LegacyRefusal("sequence-exhausted")
        // Increment one eventually hits every ID at or above next, even if next itself is a gap.
        if (state.next <= (state.maximumId ?: 0)) throw LegacyRefusal("sequence-collision")
        state
    }
}

internal fun lockLegacy(connection: Connection) {
    check(!connection.autoCommit && !connection.isReadOnly)
    connection.createStatement().use { statement ->
        statement.execute("LOCK TABLE public.appointments IN ACCESS EXCLUSIVE MODE")
        connection.verifySequenceConfig()
        // LOCK TABLE cannot target sequences. Reassert the verified cache without consuming or
        // resetting a value. PostgreSQL holds ShareRowExclusiveLock against nextval until commit.
        statement.execute("ALTER SEQUENCE public.appointments_id_seq CACHE 1")
    }
}
