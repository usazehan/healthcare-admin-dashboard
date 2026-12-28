# Healthcare Admin Dashboard · Engineering guide

Help clinic staff find, book, change and cancel visits and record outcomes. The first release is a **single-clinic scheduling demo using synthetic records only**. Never use real patient data for development, tests, demos, screenshots or fixtures. Make no claims of clinical validity, HIPAA compliance or FHIR conformance.

## Start here

Phase 0 reconciled the local checkout on `main` at `88c27294`. The [plan and progress tracker](IMPLEMENTATION_PLAN.md#progress) records the evidence. No implementation milestone has passed. **HAD-01 awaits explicit authorization.** Spec prompts, checklists and command examples are reference material. Work only on the authorized task.

1. Run from the directory where `pwd` matches `git rev-parse --show-toplevel` and the root Gradle files live. Check HEAD, branch, upstream and origin privately. Inspect `git status --short --branch --untracked-files=all`, `git diff --stat` and `git diff --cached --stat`. Preserve unrelated work, including untracked and ignored files.
2. Read nested instructions, the [spec index](docs/specs/README.md), [baseline audit](docs/specs/00-audit.md), requested spec, its dependencies and [plan](IMPLEMENTATION_PLAN.md#milestones). The original specs define acceptance. The plan adds safety and test cases. Resolve conflicts explicitly before changing a contract.
3. Check actual source, configuration and tests. README claims include planned functionality. Reproduce the gap, make the smallest coherent change, test it and update the tracker. Keep HAD-01 through HAD-07 usable without Python. HAD-08 through HAD-10 are separately authorized extensions.

## Code ownership and stack

| Location | Responsibility |
|---|---|
| [Settings](settings.gradle.kts), [plugins](build.gradle.kts), [wrapper](gradle/wrapper/gradle-wrapper.properties), [module build](backend/core/appointment-service/build.gradle.kts) | One application module. Java 17, Kotlin 1.9.0, Spring Boot 3.2.0, Gradle 8.14, Web and Data JPA. |
| [Kotlin source](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/), [settings](backend/core/appointment-service/src/main/resources/application.yml) | Spring owns scheduling, authorization and transactions. `grpc/` and future MVC adapt requests, `service/` applies rules, `repository/` and `model/` persist, `config/` owns listeners, `client/` handles outbound prediction. Put tests under the module’s `src/test/`. |
| [Shared proto3 contracts](backend/shared/protos/) | Appointment, common, ML, analytics and billing v1. Java gRPC generation is configured. Verify generated imports and resolved versions before changing pins. |
| [Compose](docker-compose.yml), [example](docker-compose.example.yml), [environment template](.env.example), [image](backend/docker/appointment-service/Dockerfile) | Local assembly currently disagrees on build contexts, dependencies and ports. Main specifies PostgreSQL 15. |
| [Prediction](backend/ml/prediction-service/), [analytics](backend/ml/analytics-service/), [model](backend/ml/model-service/) | Intended roles are optional online scoring, event ingestion and offline evaluation. Read service-local contributor guides. Images declare Python 3.9, root README says 3.10. Prediction and analytics pin FastAPI 0.104.1. See [version inventory](IMPLEMENTATION_PLAN.md#source-map-and-declared-versions). |
| Proposed `frontend/` in HAD-06 | React, TypeScript and Vite with pinned Node and lockfile. Browser talks only to Spring. |

Edit authored source. Leave tracked `bin/main/` mirrors, `app.pid`, generated stubs, wrapper binaries, build outputs, local environments, logs and models alone. Some mirrors differ from source.

## Verification and isolation

**Documentation.** Run `python3 docs/specs/check_examples.py` from root with Python 3.9+ and IANA data. It checks [synthetic examples](docs/specs/examples/clinic-day.json) only.

**Future application checks.** Use JDK 17, the committed wrapper and Docker Compose v2 with `--wait`. Verify commands against [the milestone test strategy](IMPLEMENTATION_PLAN.md#quality-strategy) before running. Current startup is unverified.

- Use a fresh Compose project name and private disposable settings. Inspect resolved targets without printing secrets. Build the multi-stage image from root before any host build. Exclude secrets, local outputs and mirrors. Only `db` and `appointment-service` start by default. Wait for DB health. Listen on container interfaces at 8080, publish only `127.0.0.1:8080:8080`. Keep DB, gRPC and optional Python ports private. Require clean shutdown and no unintended runtime calls.
- After HAD-01 fixes, with the isolated project selected, use `docker compose config --quiet`, `docker compose up -d --build --wait`, `docker compose ps` and `curl -fsS http://127.0.0.1:8080/health`. Verify outage, recovery, recreation and listener release. Never discard an existing volume.
- **Fail closed before Spring or Hibernate starts.** The localhost DB fallback plus `ddl-auto: update` can alter another database. Require Testcontainers PostgreSQL or equivalent per-run isolation, explicitly injected URL and fresh credentials, synthetic fixtures, ephemeral listeners and deterministic teardown. Host Gradle uses the test container’s mapped port. Never publish the default Compose DB for tests or inherit a developer datasource. Check test settings are tracked despite ignore rules.
- Run `./gradlew :backend:core:appointment-service:generateProto` and `./gradlew :backend:core:appointment-service:test :backend:core:appointment-service:bootJar`. Verify executed test names and counts. Empty, skipped or `NO-SOURCE` tasks prove nothing.
- In authorized Python work use a dedicated environment per service, reviewed requirements and `python -m pytest` with generated stubs as needed. For the future client run `npm ci`, `npm run test:unit`, `npm run build` and `npm run test:e2e` in `frontend/`.

## Engineering rules

- **Kotlin and Spring.** Use official Kotlin style, constructor injection, typed boundary DTOs and explicit null handling. Keep one shared application policy for REST and gRPC. Keep blocking JPA operations in one transactional service call. Avoid `runBlocking` wrappers and network waits in transactions. Own listener and channel lifetimes explicitly.
- **Persistence.** Use reviewed versioned SQL, schema validation and rehearsed recovery. Verify legacy enum storage and source timezone first. Never infer the source zone from clinic settings. Preserve IDs, sequences and audit times. Use UTC instants, microsecond precision, an injected clock and clinic-zone calendar arithmetic. Enforce separate half-open PostgreSQL overlap exclusions per patient and provider only for `SCHEDULED` and `CONFIRMED`. Compare versions atomically. Increment once on success, never on rejection.
- **Contracts.** Follow [OpenAPI](docs/specs/contracts/openapi.yaml) for `/api/v1`. Validate inputs strictly, preserve decimal string IDs and offset-aware timestamps, return UTC and safe errors with request IDs. Sort numeric ID ties in SQL. Scope before filtering, paging and counting. Keep protobuf packages, RPCs and tag meanings stable. Reserve removed names and tags. Verify field presence, enum handling, regenerated clients and older callers.
- **Security.** Deny by default. Check current staff, session, role and assignment on every transport. Prevent record discovery. Commit one restricted audit record with each successful mutation. Use least privilege, protected transport and runtime secrets. Exclude credentials, identifying paths, text, record data and model inputs from logs, traces and errors. Use `no-store` for staff responses.
- **Browser.** Share a typed client and session coordinator. Keep tokens and records out of persistent browser storage. Coordinate rotation and logout across tabs. On user, role or assignment change, discard pending responses, drafts and all previous data before a fresh authorized read. Never replay uncertain writes. Test keyboard access, focus, responsive layouts and loading, stale, error and recovery states.
- **Python and ML.** Use PEP 8, typed schemas, package imports, request-scoped sessions, deadlines and bounded queues. Avoid startup I/O on import and blocking async handlers. Keep prediction disabled by default. Label explicit simulations **Simulated example**. Missing or invalid models must fail visibly without affecting scheduling. Separate events from outcomes. Share versioned features available at scoring time, prevent leakage, compare with a prevalence baseline and verify artifact provenance and reload parity. No automatic promotion.

## Completion and approval

Report changed paths, tests and outcomes by acceptance ID, skipped checks, compatibility and rollback risks, and the next unresolved item. Require relevant unit, real PostgreSQL race and migration, listener, API parity, privacy, browser or ML tests. Inspect diffs and new files for secrets, unrelated changes and generated output. Update documentation and progress only with evidence.

Get explicit approval before starting another milestone, training models, destructive data or file operations, replacing frameworks, major scope changes, paid or production work, branch changes, staging, committing, publishing, pushing, merging or deploying. When authorized, keep commits scoped and include verification and migration notes in the review.
