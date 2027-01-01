package com.healthcare.appointment.migration

import java.sql.Connection
import java.sql.SQLException
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Test

class MigrationRecoveryTest {
    @Test
    fun rollbackDuringTimeConversion() = rehearse(Fault.TIMES)

    @Test
    fun rollbackDuringExclusionInstallation() = rehearse(Fault.EXCLUSIONS)

    @Test
    fun rollbackWithHistoryPending() = rehearse(Fault.COMMIT)

    private enum class Fault(val code: String) {
        TIMES("P2411"), EXCLUSIONS("P2412"), COMMIT("P2413")
    }

    private fun rehearse(fault: Fault) = withReadyCopy { db ->
        try {
            db.admin().use { it.executeSql(instrumentation(fault)) }
            val before = state(db)
            check(before.history?.size == 1 && before.rows.size == 5)
            val failure = runCatching { convertCopy(db) }.exceptionOrNull()
            val observed = generateSequence(failure) { it.cause }.filterIsInstance<SQLException>()
                .mapNotNull { it.sqlState }.filter { it.matches(Regex("[A-Z0-9]{5}")) }.toSet()
            check(fault.code in observed) { "Missing $fault checkpoint, observed SQLSTATEs $observed" }

            // Each check after Flyway returns uses a new physical connection.
            db.admin().use { admin ->
                admin.prove("(SELECT is_called AND last_value = 1 FROM bootstrap.checkpoint)")
                admin.prove(
                    """(SELECT count(*) = 1 AND bool_and(type = 'BASELINE' AND version = '1' AND success)
                        FROM public.flyway_schema_history)"""
                )
                admin.verifyUnlocked()
                admin.executeSql("ALTER EVENT TRIGGER rehearsal_fault DISABLE")
            }
            check(state(db) == before) { "Rollback changed public schema, grants, rows, sequence or history" }
            convertCopy(db)
            val recovered = state(db)
            check(recovered.history?.size == 2 && recovered.history.contains(checkNotNull(before.history).single()))
            check(recovered.position == before.position && recovered.rows.size == before.rows.size)
            db.admin().use { it.verifyUnlocked() }
            println("V2 $fault SQLSTATE=${fault.code}, migration transaction and locks verified, " +
                "exact rollback to baseline, locks released, retry verified")
        } catch (failure: SQLException) {
            error("Recovery probe SQLSTATE=${failure.sqlState}")
        } catch (_: FlywayException) {
            error("Recovery retry failed")
        }
    }

    private fun Connection.verifyUnlocked() = prove(
        """NOT EXISTS (SELECT FROM pg_locks
              WHERE database = (SELECT oid FROM pg_database WHERE datname = current_database())
                AND pid IS DISTINCT FROM pg_backend_pid()
                AND (locktype = 'advisory' OR relation IN ('public.appointments'::regclass,
                    'public.appointments_id_seq'::regclass, 'public.flyway_schema_history'::regclass)))"""
    )

    // Only the bootstrap sequence remembers the checkpoint across rollback. The event trigger
    // observes the actual V2 DDL without changing the migration text or the preflighted schema.
    private fun instrumentation(fault: Fault): String {
        val checkpoint = when (fault) {
            Fault.TIMES -> """(SELECT count(*) = 2 AND bool_and(atttypid = 'smallint'::regtype)
                FROM pg_attribute WHERE attrelid = 'public.appointments'::regclass AND attname IN ('status','type'))"""
            Fault.EXCLUSIONS -> "patient AND NOT provider"
            Fault.COMMIT -> "patient AND provider"
        }
        val action = if (fault == Fault.COMMIT) {
            """CREATE CONSTRAINT TRIGGER rehearsal_commit AFTER INSERT ON public.flyway_schema_history
                   DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bootstrap.pending_history();"""
        } else {
            "PERFORM bootstrap.abort_attempt();"
        }
        return """
            CREATE SEQUENCE bootstrap.checkpoint;
            CREATE FUNCTION bootstrap.abort_attempt() RETURNS void LANGUAGE plpgsql
                SECURITY DEFINER SET search_path = pg_catalog AS $$
            DECLARE
                proof jsonb := current_setting('had02.evidence', true)::jsonb;
            BEGIN
                IF (session_user = (SELECT migration_user FROM bootstrap.target)
                    AND proof->>'pid' = pg_backend_pid()::text AND proof->>'tx' = pg_current_xact_id()::text
                    AND EXISTS (SELECT FROM pg_locks WHERE pid = pg_backend_pid() AND granted AND locktype = 'advisory')
                    AND EXISTS (SELECT FROM pg_locks WHERE pid = pg_backend_pid() AND granted
                                AND relation = 'public.appointments'::regclass AND mode = 'AccessExclusiveLock')
                    AND EXISTS (SELECT FROM pg_locks WHERE pid = pg_backend_pid() AND granted
                                AND relation = 'public.appointments_id_seq'::regclass
                                AND mode IN ('ShareRowExclusiveLock','AccessExclusiveLock'))
                    AND (SELECT count(*) = 5 AND bool_and(end_time > start_time) FROM public.appointments)
                ) IS NOT TRUE THEN RAISE EXCEPTION 'Missing locked conversion proof'; END IF;
                PERFORM nextval('bootstrap.checkpoint');
                RAISE EXCEPTION USING ERRCODE = '${fault.code}', MESSAGE = 'Controlled rehearsal fault';
            END $$;

            CREATE FUNCTION bootstrap.pending_history() RETURNS trigger LANGUAGE plpgsql
                SECURITY DEFINER SET search_path = pg_catalog AS $$
            BEGIN
                IF NOT EXISTS (SELECT FROM public.flyway_schema_history h
                    WHERE h.installed_rank = NEW.installed_rank AND h.version = '2' AND h.success
                      AND h.type = 'SQL' AND h.script = 'V2__appointment_integrity.sql' AND h.checksum IS NOT NULL
                      AND h.installed_by = session_user AND h.xmin = pg_current_xact_id()::xid)
                THEN RAISE EXCEPTION 'Missing pending V2 history'; END IF;
                PERFORM bootstrap.abort_attempt();
                RETURN NULL;
            END $$;

            CREATE FUNCTION bootstrap.observe_conversion() RETURNS event_trigger LANGUAGE plpgsql
                SECURITY DEFINER SET search_path = pg_catalog AS $$
            DECLARE
                patient boolean;
                provider boolean;
            BEGIN
                IF NOT EXISTS (SELECT FROM pg_event_trigger_ddl_commands()
                               WHERE classid = 'pg_class'::regclass AND objid = 'public.appointments'::regclass)
                THEN RETURN; END IF;
                SELECT count(*) FILTER (WHERE conname = 'appointments_active_patient_excl') = 1,
                       count(*) FILTER (WHERE conname = 'appointments_active_provider_excl') = 1
                  INTO patient, provider
                  FROM pg_constraint WHERE conrelid = 'public.appointments'::regclass
                    AND contype = 'x' AND convalidated AND xmin = pg_current_xact_id()::xid;
                IF (SELECT count(*) = 4 AND bool_and(atttypid = 'timestamptz'::regtype AND atttypmod = 6)
                      FROM pg_attribute WHERE attrelid = 'public.appointments'::regclass
                        AND attname IN ('start_time','end_time','created_at','updated_at'))
                   AND ($checkpoint) THEN
                    $action
                END IF;
            END $$;
            REVOKE EXECUTE ON FUNCTION bootstrap.abort_attempt(), bootstrap.pending_history(),
                bootstrap.observe_conversion() FROM PUBLIC;
            CREATE EVENT TRIGGER rehearsal_fault ON ddl_command_end WHEN TAG IN ('ALTER TABLE')
                EXECUTE FUNCTION bootstrap.observe_conversion();
        """
    }
}
