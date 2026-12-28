# Healthcare Admin Dashboard · Codex implementation specs

**First usable release** — A scheduler can open the clinic’s day, book a visit, resolve a conflict, and confirm or cancel the visit. A provider can see their own schedule and record outcomes. A prediction outage never stops these workflows.

[Repository](https://github.com/usazehan/healthcare-admin-dashboard) · [Reviewed revision](https://github.com/usazehan/healthcare-admin-dashboard/tree/88c272942c7e53e9ef15af4cc97cc80a072c6221) · [What already exists](00-audit.md)

## Start with one task

Extract the package at the root of the repository so this folder is at `docs/specs/`. Use this prompt in that checkout. For the next task, replace the ID and file name together.

```text
Read docs/specs/README.md, docs/specs/00-audit.md and docs/specs/01-local-stack.md.
Implement HAD-01 only. Check the current repository against the audited revision.
Read the linked prerequisites and relevant contract sections. If a prerequisite
is missing, identify the specific gap before starting dependent work.
Preserve unrelated changes. Reproduce the first gap with a failing check.
Make the smallest necessary change and run the acceptance checks.
Report changed files, evidence for each acceptance criterion and any blocked checks.
Stop after the specified task. Do not push, deploy, or use real patient data.
```

| ID and file | User-visible result | Requires |
| --- | --- | --- |
| [HAD-01 · Local stack](01-local-stack.md) | A clean checkout starts the appointment service without ML | — |
| [HAD-02 · Appointment writes](02-appointments.md) | A saved visit keeps its actual time, reason and status | 01 |
| [HAD-03 · Schedule queries](03-schedule.md) | Filters, counts and patient history agree | 02 |
| [HAD-04 · Staff access](04-access.md) | Staff sign in and see only permitted visits | 03 |
| [HAD-05 · Browser API](05-http.md) | Spring exposes the same scheduling rules to a browser | 04 |
| [HAD-06 · Daily dashboard](06-dashboard.md) | Staff browse the schedule and inspect a visit | 05 |
| [HAD-07 · Booking and outcomes](07-workflows.md) | Staff complete the scheduling workflow in the UI | 06 |
| [HAD-08 · No-show preview](08-no-show.md) | Staff can request a clearly labeled simulated score | 07 |
| [HAD-09 · Prediction events](09-events.md) | Optional local analytics accepts deduplicated score events | 08 |
| [HAD-10 · Model evaluation](10-model.md) | Optional offline experiment checks a candidate against a baseline | 08 |

**Release boundaries.** Stop at 07 for the scheduling MVP. Add 08 for a demonstrable prediction path. 09 and 10 can proceed independently. No score is required for a booking or a status change.

## Decisions for this version

These are proposed defaults where the repository is silent. The audit describes the code as found. The numbered specs describe the target. If a newer checkout already satisfies a criterion, verify it and skip redundant work.

- Run locally with synthetic records for one clinic. Use `America/Chicago` as the configurable clinic zone. Use an injectable server clock for transitions and audit times. The browser gets the clinic zone from the session. No patient portal, external messages, billing, EHR sync or clinical recommendations.
- Keep Kotlin/Spring Boot, PostgreSQL, the existing versioned protobufs and Python prediction service. Add a thin Spring HTTP adapter over the same application service and a React/TypeScript dashboard. The browser communicates with Spring only.
- Treat patient and provider IDs as existing opaque references. No demographic records or external directory are required. Use synthetic ID choices in demo fixtures.
- Use manual refresh and refresh after successful writes for the MVP. Live push notifications, a model registry rollout and automatic retraining remain separate work. No production, compliance or model-performance claims.

## How to verify a task

Record the actual commit and relevant differences from the reviewed revision. Work in the selected checkout without resetting it. Check the selected task’s prerequisites in the working tree. Keep existing tests passing as each new layer is added. For example, once HAD-04 lands, earlier integration tests must authenticate instead of bypassing security.

Use the checklist IDs in the result. For each one give a pass, fail or blocked result, the command or test name and the observed value. Include changed paths, any migration or compatibility impact and remaining gaps. Only application tests can establish runtime behavior.

## Shared files and conventions

- [Browser contract](contracts/openapi.yaml) defines the proposed HTTP shapes and error responses. [Synthetic day](examples/clinic-day.json) provides repeatable test data. [Example check](check_examples.py) verifies expected results using Python 3.9+ with timezone data. Run `python3 docs/specs/check_examples.py` from the repository root. This checks the examples only.
- Follow the proto field numbers and service names already checked in. Add fields compatibly. For HTTP use the contract, for internal behavior use each task’s rules. If they conflict, reconcile them with a failing test and document the resolution before widening scope.
- Paths are relative to the repository root. **Kotlin** below means `backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/`. **Protos** means `backend/shared/protos/`. Edit source, never `bin/` or generated stubs.
- All commands below are acceptance targets for the relevant task. Some depend on files that task creates. Keep tests local and deterministic. Use dedicated disposable test databases and avoid destructive volume cleanup or inherited live credentials.
- Update root and service setup instructions when behavior changes. Keep incomplete features labeled as such. Do not expose a test clock, test account seed or fixture loader as a public route.
