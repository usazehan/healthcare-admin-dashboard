-- Test-only candidate. The empty V1 path needs no zone, callback or session defaults.
LOCK TABLE public.appointments IN ACCESS EXCLUSIVE MODE;

-- Populated copies require the locked pass over this exact input. Bind the Java ZoneRules
-- results as a digest of ordered id:start:end:created:updated tuples in epoch microseconds.
-- Independently reproduce them here, including every audit value. No TEMP privilege required.
DO $evidence$
DECLARE
    proof jsonb := nullif(current_setting('had02.evidence', true), '')::jsonb;
    source_hash text;
    resolved_hash text;
BEGIN
    IF NOT EXISTS (SELECT FROM public.appointments) AND proof IS NULL THEN
        RETURN;
    END IF;
    IF proof IS NULL
       OR proof->>'tx' IS DISTINCT FROM pg_current_xact_id()::text
       OR proof->>'pid' IS DISTINCT FROM pg_backend_pid()::text
       OR nullif(proof->>'start_time', '') IS NULL OR nullif(proof->>'end_time', '') IS NULL
       OR nullif(proof->>'created_at', '') IS NULL OR nullif(proof->>'updated_at', '') IS NULL
       OR NOT EXISTS (SELECT FROM pg_locks WHERE pid=pg_backend_pid() AND granted
                      AND relation='public.appointments_id_seq'::regclass
                      AND mode IN ('ShareRowExclusiveLock','AccessExclusiveLock'))
       OR NOT EXISTS (SELECT FROM public.appointments_id_seq
                      WHERE proof->'last'=to_jsonb(last_value) AND proof->'called'=to_jsonb(is_called))
    THEN
        RAISE EXCEPTION USING ERRCODE='P2002', MESSAGE='Missing or stale conversion evidence';
    END IF;

    SELECT encode(sha256(convert_to(jsonb_agg(a ORDER BY id)::text, 'UTF8')), 'hex'),
           encode(sha256(convert_to(string_agg(concat_ws(':', id,
               (extract(epoch FROM start_time AT TIME ZONE (proof->>'start_time')) * 1000000)::bigint,
               (extract(epoch FROM end_time AT TIME ZONE (proof->>'end_time')) * 1000000)::bigint,
               (extract(epoch FROM created_at AT TIME ZONE (proof->>'created_at')) * 1000000)::bigint,
               (extract(epoch FROM updated_at AT TIME ZONE (proof->>'updated_at')) * 1000000)::bigint
           ), ',' ORDER BY id), 'UTF8')), 'hex')
    INTO source_hash, resolved_hash FROM public.appointments a;
    IF source_hash IS NULL OR source_hash IS DISTINCT FROM proof->>'rows'
       OR resolved_hash IS DISTINCT FROM proof->>'resolved' THEN
        RAISE EXCEPTION USING ERRCODE='P2002', MESSAGE='Conversion evidence mismatch';
    END IF;
END
$evidence$;

ALTER TABLE public.appointments
    ALTER COLUMN start_time TYPE timestamptz(6)
        USING start_time AT TIME ZONE (current_setting('had02.evidence', true)::jsonb->>'start_time'),
    ALTER COLUMN end_time TYPE timestamptz(6)
        USING end_time AT TIME ZONE (current_setting('had02.evidence', true)::jsonb->>'end_time'),
    ALTER COLUMN created_at TYPE timestamptz(6)
        USING created_at AT TIME ZONE (current_setting('had02.evidence', true)::jsonb->>'created_at'),
    ALTER COLUMN updated_at TYPE timestamptz(6)
        USING updated_at AT TIME ZONE (current_setting('had02.evidence', true)::jsonb->>'updated_at');

-- Explicit zero-based legacy ordinals. An unmapped ordinal cannot satisfy NOT NULL.
ALTER TABLE public.appointments
    ALTER COLUMN status TYPE text USING CASE status
        WHEN 0 THEN 'SCHEDULED' WHEN 1 THEN 'CONFIRMED' WHEN 2 THEN 'COMPLETED'
        WHEN 3 THEN 'CANCELLED' WHEN 4 THEN 'NO_SHOW' END,
    ALTER COLUMN type TYPE text USING CASE type
        WHEN 0 THEN 'CONSULTATION' WHEN 1 THEN 'FOLLOW_UP' WHEN 2 THEN 'CHECK_UP'
        WHEN 3 THEN 'EMERGENCY' WHEN 4 THEN 'SPECIALIST' END,
    ADD COLUMN cancellation_reason text NOT NULL DEFAULT '',
    ADD COLUMN version bigint NOT NULL DEFAULT 1;

-- PostgreSQL's 0001 BC corresponds to ISO year 0000. Preserve the four-digit UTC range.
ALTER TABLE public.appointments
    ADD CONSTRAINT appointments_id_check CHECK (id > 0),
    ADD CONSTRAINT appointments_patient_id_check CHECK (patient_id COLLATE "C" ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'),
    ADD CONSTRAINT appointments_provider_id_check CHECK (provider_id COLLATE "C" ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'),
    ADD CONSTRAINT appointments_start_time_check CHECK (isfinite(start_time) AND
        start_time >= '0001-01-01 00:00:00+00 BC' AND start_time < '10000-01-01 00:00:00+00'),
    ADD CONSTRAINT appointments_end_time_check CHECK (isfinite(end_time) AND
        end_time >= '0001-01-01 00:00:00+00 BC' AND end_time < '10000-01-01 00:00:00+00'),
    ADD CONSTRAINT appointments_created_at_check CHECK (isfinite(created_at) AND
        created_at >= '0001-01-01 00:00:00+00 BC' AND created_at < '10000-01-01 00:00:00+00'),
    ADD CONSTRAINT appointments_updated_at_check CHECK (isfinite(updated_at) AND
        updated_at >= '0001-01-01 00:00:00+00 BC' AND updated_at < '10000-01-01 00:00:00+00'),
    ADD CONSTRAINT appointments_interval_check CHECK (end_time > start_time),
    ADD CONSTRAINT appointments_status_check CHECK (status IN ('SCHEDULED','CONFIRMED','COMPLETED','CANCELLED','NO_SHOW')),
    ADD CONSTRAINT appointments_type_check CHECK (type IN ('CONSULTATION','FOLLOW_UP','CHECK_UP','EMERGENCY','SPECIALIST')),
    ADD CONSTRAINT appointments_reason_check CHECK (char_length(reason) <= 500),
    ADD CONSTRAINT appointments_notes_check CHECK (char_length(notes) <= 1000),
    ADD CONSTRAINT appointments_cancellation_reason_check CHECK (char_length(cancellation_reason) <= 500),
    ADD CONSTRAINT appointments_version_check CHECK (version BETWEEN 1 AND 9007199254740991);

ALTER TABLE public.appointments ADD CONSTRAINT appointments_active_patient_excl
    EXCLUDE USING gist (patient_id bootstrap.gist_text_ops WITH =, tstzrange(start_time,end_time,'[)') WITH &&)
    WHERE (status IN ('SCHEDULED','CONFIRMED'));

ALTER TABLE public.appointments ADD CONSTRAINT appointments_active_provider_excl
    EXCLUDE USING gist (provider_id bootstrap.gist_text_ops WITH =, tstzrange(start_time,end_time,'[)') WITH &&)
    WHERE (status IN ('SCHEDULED','CONFIRMED'));
