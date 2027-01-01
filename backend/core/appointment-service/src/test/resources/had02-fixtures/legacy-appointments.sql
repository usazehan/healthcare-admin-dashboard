-- Independent synthetic source. Visit clocks are America/Chicago, both audit clocks UTC.
INSERT INTO appointments
    (id, patient_id, provider_id, start_time, end_time, status, type, notes, reason, created_at, updated_at)
VALUES
    (2, 'PatientA', 'ProviderA', '2030-01-15 11:00', '2030-01-15 11:20:00.000001',
        0, 3, NULL, '', '2029-12-01 10:00:00.123456', '2029-12-01 10:00:00.123457'),
    (7, 'PatientB', 'ProviderB', '2030-01-15 11:00', '2030-01-15 11:20:00.000001',
        1, 4, '', NULL, '2029-12-02 10:01', '2029-12-02 10:02'),
    (11, 'PatientC', 'ProviderC', '2029-07-15 12:00', '2029-07-15 12:00:00.000001',
        2, 0, '  ', ' 例 🌱 ', '2029-06-01 09:00', '2029-07-15 18:00'),
    (19, 'PatientD', 'ProviderD', '2029-07-15 13:00', '2029-07-15 13:10',
        3, 1, E'line\nbreak', 'retained', '2029-06-02 09:00', '2029-07-14 18:00'),
    (41, 'PatientE', 'ProviderE', '2029-07-15 14:00', '2029-07-15 14:40',
        4, 2, 'Δ', '  ', '2029-06-03 09:00', '2029-07-15 20:00');
SELECT setval('public.appointments_id_seq', 93, true);
