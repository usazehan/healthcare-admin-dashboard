package com.healthcare.appointment.migration

import com.healthcare.appointment.DisposablePostgres

// Independent UTC expectations, including a summer offset and two adjacent audit microseconds.
internal fun verifyFixtureRows(db: DisposablePostgres) {
    db.runtime().use { c ->
        c.prove(
            """(WITH expected(id, patient_id, provider_id, start_time, end_time, status, type, notes, reason,
                             created_at, updated_at) AS (VALUES
                (2, 'PatientA','ProviderA', timestamptz '2030-01-15 17:00Z','2030-01-15 17:20:00.000001Z'::timestamptz,
                 'SCHEDULED','EMERGENCY',NULL,'','2029-12-01 10:00:00.123456Z'::timestamptz,'2029-12-01 10:00:00.123457Z'::timestamptz),
                (7, 'PatientB','ProviderB','2030-01-15 17:00Z','2030-01-15 17:20:00.000001Z',
                 'CONFIRMED','SPECIALIST','',NULL,'2029-12-02 10:01Z','2029-12-02 10:02Z'),
                (11,'PatientC','ProviderC','2029-07-15 17:00Z','2029-07-15 17:00:00.000001Z',
                 'COMPLETED','CONSULTATION','  ',' 例 🌱 ','2029-06-01 09:00Z','2029-07-15 18:00Z'),
                (19,'PatientD','ProviderD','2029-07-15 18:00Z','2029-07-15 18:10Z',
                 'CANCELLED','FOLLOW_UP',E'line\nbreak','retained','2029-06-02 09:00Z','2029-07-14 18:00Z'),
                (41,'PatientE','ProviderE','2029-07-15 19:00Z','2029-07-15 19:40Z',
                 'NO_SHOW','CHECK_UP','Δ','  ','2029-06-03 09:00Z','2029-07-15 20:00Z'))
              SELECT (SELECT count(*)=5 FROM appointments) AND NOT EXISTS
                (SELECT *, ''::text, 1::bigint FROM expected EXCEPT ALL SELECT * FROM appointments))"""
        )
    }
    println("All five legacy rows matched independent UTC and ordinal expectations, exact text, IDs, audits and versions")
}
