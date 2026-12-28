# HAD-02 · Book and update a visit without corrupting it

**Requires** HAD-01. **Outcome** — A staff member can trust the time and status shown after a save, including when another person edits the same slot.

**Change surface** — Kotlin `model/Appointment.kt`, `validation/AppointmentValidator.kt`, `service/AppointmentService.kt`, `repository/AppointmentRepository.kt`, `grpc/AppointmentGrpcService.kt`, `grpc/AppointmentMappers.kt` and Protos `appointment/v1/appointment.proto`. Add versioned PostgreSQL migrations and module tests.

## Rules shared by gRPC and HTTP

- Move reads for mutation, validation and persistence into one application-service transaction. Remove the handler’s read/copy/create update path. Create assigns a positive ID, `SCHEDULED`, server audit timestamps and version 1. Treat the ID as a decimal string on the wire. Trim patient and provider IDs in the UI. Both transports require case-sensitive references matching `^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$` for this demo, so patient history has a single safe path segment. They are immutable after booking.
- Accept `CONSULTATION`, `FOLLOW_UP`, `CHECK_UP`, `EMERGENCY` and `SPECIALIST` using the existing proto mappings. Reject unknown or unspecified values. A nonempty `resource_id` is unsupported and gets a field error.
- Require timestamps with `Z` or an explicit offset. Parse to instants without dropping the offset. Use PostgreSQL `timestamptz` for visit and audit times, emit UTC with `Z`, and sample one injected clock per operation. Start must be strictly after server time for creation and rescheduling. End must be strictly after start. Preserve the actual duration and visit reason. No implicit 30-minute adjustment.
- Limit reason to 500 and notes to 1,000 Unicode code points. Count all text limits this way. Normalize missing optional text to empty strings. A full edit replaces start, end, type, reason and notes. HTTP requires both text keys on edit, with empty strings to clear. In proto3 an omitted plain string also clears that field. Preserve ID, patient, provider, status and creation time.
- Validate appointment IDs as positive signed 64-bit decimal values without leading zeros. A well-formed ID absent from storage yields `NOT_FOUND`. Malformed input yields `INVALID_ARGUMENT`. Never echo a raw exception.
- Use half-open intervals `[start,end)`. Treat `SCHEDULED` and `CONFIRMED` as active. Reject overlapping active visits for the same patient **or** provider, including concurrent writes, with `ALREADY_EXISTS`. Enforce this in PostgreSQL, for example with `btree_gist` and separate partial exclusion constraints for patient and provider on `tstzrange(start_time,end_time,'[)')`. Map only these named conflicts to the slot error. An edit excludes its own row. Cancelled slots can be reused.

## State changes

| From | Action | Allowed when | Result |
| --- | --- | --- | --- |
| Scheduled | Confirm | Before start | Confirmed |
| Scheduled or confirmed | Edit | Before original start, new start in future | Previous status |
| Scheduled or confirmed | Cancel | Before start, 1–500 characters as submitted, nonblank after trimming | Cancelled |
| Scheduled or confirmed | Record outcome | At or after end | Completed or no-show |
| Cancelled, completed or no-show | Any write | Never | Reject |

Use the dedicated cancel operation and store the trimmed `cancellation_reason` separately. Generic status change accepts only `CONFIRMED`, `COMPLETED` and `NO_SHOW` as request targets. All other targets are `INVALID_ARGUMENT`. A supported target blocked by the current state or time is `FAILED_PRECONDITION`, including a repeat. Lock writes from the exact start until the end, exclusive.

## Concurrency and migration

Keep all existing field numbers. Add these fields to `appointment/v1/appointment.proto` after verifying the tags are still free. Regenerate stubs. Update callers and document the new required version on writes.

| Message | Field and tag |
| --- | --- |
| `Appointment` | `int64 version = 13`, `string cancellation_reason = 14` |
| `UpdateAppointmentRequest` | `int64 expected_version = 7` |
| `ChangeAppointmentStatusRequest`, `CancelAppointmentRequest` | `int64 expected_version = 3` in each |

Validate versions in `1..9007199254740991`, including on gRPC. An omitted or zero expected version fails validation. For a valid scoped request, check existence, then version, then the state and slot rules. Atomically compare and increment once per accepted mutation and update `updated_at`. Return the new version after flushing. A lost race or stale version returns `ABORTED`, even if the winning writer cancelled. Roll back every failed write.

Replace implicit schema updates with versioned migrations and schema validation. Inspect the actual legacy schema before baselining. For ordinal columns, use the existing Kotlin zero-based order, never the protobuf numbers.

| Ordinal | 0 | 1 | 2 | 3 | 4 |
| --- | --- | --- | --- | --- | --- |
| Status | SCHEDULED | CONFIRMED | COMPLETED | CANCELLED | NO_SHOW |
| Type, without the Kotlin prefix | CONSULTATION | FOLLOW_UP | CHECK_UP | EMERGENCY | SPECIALIST |

Persist stable strings. Preserve IDs, sequence position, text and audit dates. Initialize old rows at version 1. Leave absent cancellation explanations empty. Require an explicit source zone for offset-free times, including audit fields. Stop before modification on unknown ordinals, nonexistent or ambiguous times, inconsistent intervals, active overlaps or data incompatible with the new constraints. Give operators a private diagnostic and a retry procedure. Never infer missing explanations, truncate or drop rows.

## Acceptance

- [ ] **02a** In an empty database, fix the clock at `2030-01-15T16:00:00Z`. Create `11:00–11:20` at `-06:00` with a reason. Read back `17:00–17:20Z` and the same reason. Confirm and reschedule it. Exactly one row remains, confirmed at version 3.
- [ ] **02b** Test blank IDs, malformed dates, offset-free input, past/equal boundaries, bad enums, unsupported resource, text at each limit and one over. Failed writes leave the row and version intact.
- [ ] **02c** Exercise each row of the table and its forbidden alternatives. A cancellation keeps both explanations. A stale edit returns `ABORTED`. A fresh edit against that same cancelled version returns `FAILED_PRECONDITION`. Test the exact start boundary. At the exact end an outcome succeeds.
- [ ] **02d** Race two overlapping bookings per provider and per patient in real PostgreSQL. Exactly one succeeds in each race. Adjacent visits and two distinct patient/provider pairs succeed. Race two edits at the same version and assert one winner.
- [ ] **02e** Test an empty database and a legacy copy spanning all ordinals, null text and nonconsecutive IDs. Verify the next generated ID is unused, restart is safe and an ambiguous timestamp stops conversion without altering the source data.

Run `./gradlew :backend:core:appointment-service:test` with PostgreSQL integration coverage. Exercise the generated gRPC client as well as the application service.
