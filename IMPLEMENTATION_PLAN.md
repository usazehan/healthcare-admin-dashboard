# Healthcare Admin Dashboard · Architecture review and implementation plan

**Cloud review baseline** · [GitHub main at 88c272942c7e53e9ef15af4cc97cc80a072c6221](https://github.com/usazehan/healthcare-admin-dashboard/tree/88c272942c7e53e9ef15af4cc97cc80a072c6221) · 27 December 2026 · Static review and specification checks only.

**Local verification · 28 December 2026** · Phase 0 documentation reconciled on `main` at the same commit. **HAD-01 passed local verification on the feature branch based on `9a3669a`.** Later milestones remain unauthorized. [Review the evidence](#local-validation) or [resume from the tracker](#progress).

[Current state](#current-state) · [Findings](#findings) · [Healthcare and privacy](#healthcare-and-privacy) · [ML review](#ml-review) · [Diagrams](#diagrams) · [Traceability](#traceability) · [Roadmap](#roadmap) · [Milestones](#milestones) · [Decisions](#decisions) · [Quality strategy](#quality-strategy) · [Risk register](#risk-register) · [Open questions](#open-questions) · [Progress](#progress)

## Executive summary

The following architecture review, diagrams, source line references and risk assessments describe the historical Phase 0 checkout. See [HAD-01 review remediation](#had-01-review-remediation) for the current verification and [README](README.md) for current commands.

The Mac checkout matches the reviewed source. All 17 delivery files are in the Git root or its `docs/specs/` subtree. Only this plan and the [engineering guide](AGENTS.md) were revised. No tracked code or configuration changed. The local build directory contains two candidate JARs, and Spring can fall back to automatic schema updates against localhost. These findings make a clean image build and database isolation the first engineering checks.

Kotlin provides a scheduling foundation. **End-to-end booking remains unverified.** Seven of eight appointment RPCs have overrides. Editing a visit resets its status to scheduled, the response mapper adds 30 minutes to its end time, and the list ignores provider and patient filters. The repository lacks evidence of database protection against overlapping bookings and concurrent edits. The documented staff APIs, authentication, dashboard and model performance are unverified or absent. Do not use this baseline for real appointments.

Keep one Spring application responsible for scheduling and staff access. Keep PostgreSQL as the authority for writes. Stabilize a two-service local start, prove data integrity under races, get scoped reads right, then add authentication, a thin browser adapter and the UI. **HAD-01 through HAD-07 are sufficient for a synthetic scheduling MVP** if the gates below pass with Python stopped. Schedulers should be able to sign in, find a visit, book or amend it, recover from conflicts and cancel. Providers should be able to review their own schedules and record outcomes. The day summary comes from recorded outcomes. Real patient onboarding, notifications, EHR exchange, prediction and deployment are outside that release.

The recommended first implementation milestone at Phase 0 was **HAD-01**, then pending approval. Begin with isolated, independent image and Gradle checks. Record the first reproducible failure before changing dependencies. Avoid changes to model packaging, appointment semantics or dependency versions until the corresponding failure is understood. Treat HAD-08 as an opt-in simulation. HAD-09 and HAD-10 can follow independently.

## Current state

### Evidence boundary and handoff

**Historical review, 27 December.** The Cloud reviewer had read-only access to the GitHub tree at the pinned revision, without the local checkout. They inventoried 81 tracked files and six commits, compared README claims with the implementation, reviewed the [supplied audit](docs/specs/00-audit.md) and prepared two guidance documents and 15 specification assets outside Git. The tip was authored on 17 June 2025. Historical tool results are recorded [separately](#historical-validation).

**Local baseline, 28 December.** On Darwin, `pwd` matched `git rev-parse --show-toplevel` in the nested checkout containing [README.md](README.md), [settings.gradle.kts](settings.gradle.kts) and [build.gradle.kts](build.gradle.kts). The enclosing workspace is outside Git. Fetch and push coordinates both matched [usazehan/healthcare-admin-dashboard](https://github.com/usazehan/healthcare-admin-dashboard). `main`, its locally recorded upstream `origin/main` and the reviewed SHA all equal `88c272942c7e53e9ef15af4cc97cc80a072c6221`. No fetch or live upstream comparison was performed. The first five commits were `88c2729`, `dfc6541`, `b3330cb`, `7d3cad0` and `b857893`. The sixth was `acc97c9`. Initial status showed only `## main...origin/main`. Both diff stats were empty, with no untracked files.

**Reconciliation.** No implementation delta or additional local capability was found. The root README and all three service READMEs, contribution and conduct guides were present. There was no existing agent guide, nested instruction file, root contributor guide, plan or spec conflict. Local `docs/api/`, `docs/architecture/` and `docs/ml/` were empty. The archive contained exactly the 17 allowed repository-relative regular files. Path, type, duplicate and integrity checks passed before extraction into a private temporary directory. Every destination was absent. All 17 files were copied without overwriting anything. The 15 [original specification assets](docs/specs/README.md) remain byte-identical. Their example prompts are for later approval.

**Scope of evidence.** Source links below are repository-relative and line numbers refer to the baseline commit. Declarations show intended configuration. Local review did not resolve dependencies, build images, start listeners, inspect live schema or records, run migrations, train models or run application tests. No in-tree CI/CD workflow was found. External systems remain unverified. Recheck status, HEAD, ignored configuration and relevant source before each authorized task.

### Source map and declared versions

| Key | Repository path | Responsibility |
|---|---|---|
| B | `backend/core/appointment-service/` | Spring module, resources and build |
| K | `backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/` | Kotlin code under review |
| S | `backend/shared/protos/` | Shared proto3 inputs, one v1 directory per package |
| P | `backend/ml/prediction-service/` | Intended online scoring |
| A | `backend/ml/analytics-service/` | Intended prediction events and analytics |
| M | `backend/ml/model-service/` | Training experiments and a second scoring implementation |
| Local assembly | [Compose](docker-compose.yml), [example](docker-compose.example.yml), [image](backend/docker/appointment-service/Dockerfile), [environment template](.env.example) | Compare actual service contexts and listeners before using any setup instructions. |
| Acceptance | [Index](docs/specs/README.md), [contract](docs/specs/contracts/openapi.yaml), [fixture](docs/specs/examples/clinic-day.json), [checker](docs/specs/check_examples.py) | Ten milestone specs plus the audit and supporting files. The proposed `frontend/` and module `src/test/` suites are absent at baseline. |

| Evidence | Declared stack and implications |
|---|---|
| [settings.gradle.kts:1–3](settings.gradle.kts#L1-L3), [build.gradle.kts:1–13](build.gradle.kts#L1-L13), [gradle/wrapper/gradle-wrapper.properties:3](gradle/wrapper/gradle-wrapper.properties#L3), [gradle.properties:2–3](gradle.properties#L2-L3) | One included application module, `:backend:core:appointment-service`. Gradle 8.14 wrapper, Boot 3.2.0, dependency management 1.1.4, Kotlin JVM/Spring 1.9.0, protobuf plugin 0.9.5, Maven Central. Official Kotlin style, 2 GiB Gradle heap. |
| [B/build.gradle.kts:16–58](backend/core/appointment-service/build.gradle.kts#L16-L58) | Java and Kotlin target 17. Spring Web, Data JPA, Jackson Kotlin, Kotlin reflection/stdlib, PostgreSQL driver and starter-test with JUnit Platform. gRPC Java Netty shaded/protobuf/stub 1.59.0, Kotlin stub 1.4.0, protobuf-kotlin 3.23.4, net.devh server starter 2.14.0.RELEASE, coroutines core/reactor 1.7.3. Verify transitive versions from the resolved graph. |
| [B/protobuf tasks:61–106](backend/core/appointment-service/build.gradle.kts#L61-L106) | protoc 3.24.0, gRPC Java generator 1.58.0. `compileKotlin` depends on `generateProto` for the whole shared tree. Java and grpc are configured. Extra Kotlin source directories do not enable a Kotlin generator. Resource duplication is allowed. Check actual output before deduplicating. |
| [docker-compose.yml:1–46](docker-compose.yml#L1-L46), [docker-compose.example.yml:1–38](docker-compose.example.yml#L1-L38), [backend/docker/appointment-service/Dockerfile:2–5](backend/docker/appointment-service/Dockerfile#L2-L5) | Both Compose files declare format 3.8. Main uses PostgreSQL 15, example 14. Core runtime image specifies OpenJDK 17 slim. README lists Docker 20.10+, Compose 2.0+ and JDK 17. Verify a Compose v2 with the required `--wait` capability. |
| [P/requirements.txt:1–10](backend/ml/prediction-service/requirements.txt#L1-L10), [M/requirements.txt:1–8](backend/ml/model-service/requirements.txt#L1-L8), [A/requirements.txt:1–16](backend/ml/analytics-service/requirements.txt#L1-L16) | All three pin grpcio and grpcio-tools 1.60.0, protobuf 4.25.1, TensorFlow 2.15.0 (`tf.keras`, no separate Keras pin), scikit-learn 1.3.2, pandas 2.1.4, NumPy 1.24.3 and MLflow 2.8.1. P and A add FastAPI 0.104.1 and Uvicorn 0.24.0. A adds DVC 3.30.1, python-dotenv 1.0.0, Pydantic 2.5.2, SQLAlchemy 2.0.23, psycopg2-binary 2.9.9 and influxdb-client 1.36.1. |
| [P/Dockerfile:1–28](backend/ml/prediction-service/Dockerfile#L1-L28), [A/Dockerfile:1–28](backend/ml/analytics-service/Dockerfile#L1-L28), [M/Dockerfile:1–28](backend/ml/model-service/Dockerfile#L1-L28), [root prerequisites:32–38](README.md#L32-L38) | All Python images use 3.9-slim. Root guidance says 3.10. No resolved locks, supported-runtime matrix or tested reproducibility established. Check interpreter support, platform wheels and pins before widening use. No existing React/TypeScript or Node build to preserve. |

### Components and interfaces

| Component | Current code, configuration and data | Limits and reuse |
|---|---|---|
| Appointment | [K/AppointmentServiceApplication.kt:7–13](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/AppointmentServiceApplication.kt#L7-L13), [K/config/GrpcServerConfig.kt:20–43](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/config/GrpcServerConfig.kt#L20-L43), [K/grpc/AppointmentGrpcService.kt:24–90](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L24-L90). Boot enables JPA auditing. A manual server registers the Spring gRPC handler. Create, get, list, update, cancel, change status and preview are coded. | Keep service/repository injection, generated Java interfaces, lookup and enum conversions. Enforce invariants once in the application layer. History has no override. No Spring MVC endpoints, security chain, auth interceptor or scheduler health route found. |
| Persistence | [K/model/Appointment.kt:9–80](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/model/Appointment.kt#L9-L80), [K/repository/AppointmentRepository.kt:10–18](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/repository/AppointmentRepository.kt#L10-L18), [B/src/main/resources/application.yml:1–29](backend/core/appointment-service/src/main/resources/application.yml#L1-L29). `appointments` uses a generated Long identity, required patient/provider strings, local start/end, status/type, nullable reason/notes and created/updated audit columns. `JpaRepository` adds one paged range method. | No patient/provider entities, relationship tables, visit version, cancellation column, migration history or explicit overlap/index definitions in source. Default ordinal storage is a migration risk. Actual DDL and stored times are unknown. |
| Shared contracts | [S/appointment/v1/appointment.proto:11–35](backend/shared/protos/appointment/v1/appointment.proto#L11-L35), [S/common/v1/common.proto:9–45](backend/shared/protos/common/v1/common.proto#L9-L45), [S/ml/v1/ml_service.proto:9–48](backend/shared/protos/ml/v1/ml_service.proto#L9-L48), [S/analytics/v1/analytics.proto:11–21](backend/shared/protos/analytics/v1/analytics.proto#L11-L21), [S/billing/v1/billing.proto:9–18](backend/shared/protos/billing/v1/billing.proto#L9-L18). Eight appointment RPCs, common ranges/errors/paging/risk, five ML RPCs, three analytics RPCs and five billing RPCs. ML imports appointment and common. | Reuse packages, tags and generated stubs. Common error exists without uniform use. Billing has no backend in this tree. No need to implement billing, treatment, drug or readmission workflows to deliver scheduling. |
| Prediction | [P/src/main.py:20–32](backend/ml/prediction-service/src/main.py#L20-L32), [P/routes and RPC:54–133](backend/ml/prediction-service/src/main.py#L54-L133). FastAPI declares `POST /predict/no-show` and `GET /health`. gRPC contains a separate no-show handler. Settings include `MODEL_NAME`, `MODEL_VERSION`, `ANALYTICS_URL`, `GRPC_PORT` and REST host/port. | Keep the endpoint names, gRPC client boundary and threshold semantics. Startup, field agreement and artifact loading are broken or unproven. No need for a model registry in demo mode. |
| Analytics | [A/src/analytics_service.py:12–62](backend/ml/analytics-service/src/analytics_service.py#L12-L62), [A/src/main.py:23–99](backend/ml/analytics-service/src/main.py#L23-L99), [A/src/models/analytics_model.py:18–40](backend/ml/analytics-service/src/models/analytics_model.py#L18-L40). Three empty gRPC responses. A separate FastAPI module defines predict, train, versions and `POST /analytics/predictions`. The SQLAlchemy table declared in source has visit ID, naive timestamp, probability and risk level. | Treat storage as unverified. Keep the ingestion route, separate event ownership from training, use independent DB permissions. No functioning drift, outcome linkage, streaming or retraining pipeline was established. |
| Model | [M/src/model_service.py:12–72](backend/ml/model-service/src/model_service.py#L12-L72), [M/src/main.py:7–70](backend/ml/model-service/src/main.py#L7-L70). gRPC constructs networks on demand. Separate FastAPI routes under `/models/no-show` expose train, predict and versions. Compose mounts an artifact directory. | Keep offline experiments separate. The image launches the gRPC script. The web dependencies are absent from M's direct requirements. No demonstrated artifact round trip, registry provisioning or trained model. |
| Browser, operations and tests | [root claims:5–30](README.md#L5-L30), [API and tests:65–108](README.md#L65-L108), [security and monitoring:115–126](README.md#L115-L126). No frontend, API gateway, migrations, application test files or in-tree CI/CD definition found in the 81 blobs. | No unit, integration or browser results for any component. Spring test support is declared. Each Python service's contributing guide mentions pytest and Sphinx, with no accompanying suite, docs build tree or pytest pin. No verified metrics collector, notifications or FHIR server. |

### Configuration and documentation drift

- [.env.example:2–28](.env.example#L2-L28) names database, profile, API, JWT, ML path and logging variables. These are examples. Main Compose interpolates `DB_USERNAME` and `DB_PASSWORD` into DB and Spring settings. It sets the DB host to `db` and supplies `ML_SERVICE_URL` and `ML_SERVICE_PORT`. The root environment template and example Compose file use `postgres`. The example Compose file publishes PostgreSQL on the host and references an absent `backend/core/ml-service`. A private environment file alone cannot wire an unused setting. Avoid default credentials and remove redundant configuration during authorized setup work.
- Main Compose uses a bridge, internal DB and named `postgres_data` volume. It publishes application and ML ports without loopback restrictions. Python services build from their own directories. All three Dockerfiles reference sibling proto sources outside those contexts. `ARTIFACTS_DIR` and a volume do not establish a loader. `FEATURE_DB_URL` is JDBC style despite SQLAlchemy. Check separate runtime and migration accounts. Never run the current configuration against an existing database.
- [root setup:40–63](README.md#L40-L63) suggests a dataset download and the legacy Compose invocation. No dataset is needed for the scheduling MVP. The documented `:appointment-service:test` omits the nested module path. `/predict` differs from Python. [prediction README:3–9](backend/ml/prediction-service/README.md#L3-L9) and [prediction endpoints:54–60](backend/ml/prediction-service/README.md#L54-L60), [analytics README:3–7](backend/ml/analytics-service/README.md#L3-L7) and [model README:3–12](backend/ml/model-service/README.md#L3-L12) overstate FHIR integration, clinical endpoints, drift and deployment. [P contributing:18–49](backend/ml/prediction-service/CONTRIBUTING.md#L18-L49), [A contributing:18–49](backend/ml/analytics-service/CONTRIBUTING.md#L18-L49) and [M contributing:18–49](backend/ml/model-service/CONTRIBUTING.md#L18-L49) give differing script launch paths. Test image entry points, then update instructions with observed results.
- Tracked `app.pid` and eleven `B/bin/main/` files complicate code search. Eight match source by Git blob ID. The copied YAML, handler and ML client differ, with an empty client mirror. [.gitignore:8–26](.gitignore#L8-L26) excludes build outputs and local env files, but does not resolve these tracked copies. Keep source authoritative and review history before any separate, approved cleanup. Preserve the wrapper JAR.

### Local evidence beyond the Git tree

- The ignored module `build/libs/` contains both `appointment-service-0.0.1-SNAPSHOT.jar` and `appointment-service-0.0.1-SNAPSHOT-plain.jar`. Even if the [image path](backend/docker/appointment-service/Dockerfile#L4) is corrected, a module-context wildcard can select both. These files give no proof of a clean build. Produce and select exactly one executable artifact inside the build stage.
- Ignored Gradle outputs, a virtual environment, editor metadata, an application log and one ignored `.env.example` under each Python service were present. Keep them out of the build context and verification inputs. Do not copy, print or commit their contents. The tracked root template is a separate file.
- [Ignore patterns](.gitignore) include `application-*.yml` and `application-*.properties`. A local test profile may disappear from a clean checkout. Prefer test-scoped programmatic overrides and verify any supporting resources are tracked. The [Spring defaults](backend/core/appointment-service/src/main/resources/application.yml#L1-L9) combine localhost PostgreSQL, automatic schema updates and SQL display. A test could modify an unrelated database simply by initializing Spring.
- The Kotlin handler, ML client and resource YAML in the tracked mirror differ from `src/main/`. Use the authored source map above. Neither the mirrors nor local build artifacts establish additional working features.

## Findings

Critical means the condition can compromise access, appointment integrity or safety if relied upon. High indicates a release blocker or serious reliability gap. Medium and Low identify narrower risks. These are source findings and prospective impacts. No live breach, data corruption or runtime failure is asserted.

| Severity | Finding and evidence | Potential impact | Recommended action |
|---|---|---|---|
| Critical | [server registration:20–26](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/config/GrpcServerConfig.kt#L20-L26) adds reflection without an auth interceptor. [get and list:65–137](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L65-L137) read without an actor or scope. The list maps whole entities with notes. | A reachable listener could reveal or alter other providers' visits. Filters alone cannot authorize access. | Keep the intermediate stack private. Minimize projections in 03. Deny by default, authorize both transports and disable public reflection in 04–05. |
| Critical | [update and cancel:139–225](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L139-L225) reads outside the save, resets status and reuses create. Cancellation drops its explanation. [service:17–48](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/service/AppointmentService.kt#L17-L48) lacks version checks, overlap protection or a transition policy. | Lost edits, reopened terminal visits, double bookings and unreliable outcomes. A merge could overwrite a record. A duplicate insert has not been demonstrated. | HAD-02 single transactional command per mutation, database overlap constraints, atomic version compare and one increment. Exercise real races and rollback. |
| High | [Appointment.toProto and reverse:12–41](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentMappers.kt#L12-L41), [create:35–54](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L35-L54) and [validator:12–51](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/validation/AppointmentValidator.kt#L12-L51). End time gains 30 minutes in output, reason is missing and offsets are discarded. The create handler skips the validator. | Read/edit cycles risk time drift, lost text and wrong local days. The mapper defect alone does not prove the stored end changed. | HAD-02 canonical instants, clock injection, code-point validation, exact detail round trips and separate safe list mapping. |
| High | [Compose:25–65](docker-compose.yml#L25-L65) expects an absent module Dockerfile, maps 8080 and 6560 while [Spring:15–25](backend/core/appointment-service/src/main/resources/application.yml#L15-L25) defaults to 8081 and 9090, and forces a prediction dependency. The actual Dockerfile copies a prebuilt wildcard JAR. | Clean local start depends on missing files and broken optional services. Configuration parsing can still pass. | HAD-01 root context, self-building image, health-based start order, explicit ports and profile isolation. |
| High | [JPA configuration:6–13](backend/core/appointment-service/src/main/resources/application.yml#L6-L13) uses automatic update. [entity:23–48](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/model/Appointment.kt#L23-L48) has local timestamps, implicit enum persistence and two sources for audit times when combined with manual handler timestamps. | Schema drift, ambiguous legacy instants, enum corruption or unexpected audit changes. | HAD-02 inspect schema, require source zone, preflight and rehearse reversible migration on an isolated copy. Validate on startup. |
| High | [Between:13–17](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/repository/AppointmentRepository.kt#L13-L17), [listAppointmentsInRange:50–58](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/service/AppointmentService.kt#L50-L58), [listAppointments:92–136](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L92-L136), [token decoder:3–7](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/util/PaginationUtils.kt#L3-L7). Inclusive upper bound, only date filtering, descending unstable ties, malformed tokens reset, next always set, Long narrowed to Int. No history implementation for [history contract:139–160](backend/shared/protos/appointment/v1/appointment.proto#L139-L160). | Incorrect daily totals, repeated visits and inappropriate visibility. | HAD-03 shared scoped predicate, half-open bounds, SQL aggregation, deterministic ordering, checked offsets and explicit history. |
| High | [errors:55–88](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L55-L88) and [preview failure:314–320](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L314-L320) echo exceptions or identifiers. [logging:8–29](backend/core/appointment-service/src/main/resources/application.yml#L8-L29) enables SQL output and application DEBUG. [ingestion:83–95](backend/ml/analytics-service/src/main.py#L83-L95) passes event data into logs. | Error bodies and instrumentation can leak sensitive context. SQL display alone does not prove bind values are logged. | HAD-01/04/05/09 safe defaults, error allowlists, log and trace redaction and sentinel tests. |
| High | [ML client:17–41](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/client/MLService.kt#L17-L41) uses an unbounded plaintext blocking call. [startup:13–26](backend/ml/prediction-service/src/main.py#L13-L26) imports mismatched stubs and calls a one-argument loader with two arguments. [other scorer:56–72](backend/ml/model-service/src/model_service.py#L56-L72) reads a nonexistent field. | Timeout, initialization failure or misleading results. The extra clinical routines include fixed recommendations. | HAD-01 isolate. HAD-08 use explicit simulation, a deadline and validated identity. Keep unsupported clinical RPCs unavailable. HAD-10 offline only. |
| High | [report_to_analytics:34–52](backend/ml/prediction-service/src/main.py#L34-L52) substitutes a patient identifier. [record_prediction:134–163](backend/ml/analytics-service/src/models/analytics_model.py#L134-L163) calls a datetime method on the module and reuses one session. | Misattributed or dropped events, linkage risk, unsafe concurrent writes. | HAD-09 quarantine legacy data, use exact event identity, authorized ingestion, per-request transactions and atomic deduplication. |
| Medium | [listener lifecycle:9–43](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/config/GrpcServerConfig.kt#L9-L43) combines a manual server, JVM shutdown hook and `javax.annotation.PreDestroy` with a starter. [dependencies:31–41](backend/core/appointment-service/build.gradle.kts#L31-L41) span generator/runtime versions. | Possible binding, annotation, reflection or restart failures. Duplicate listeners and compile failure require reproduction. | HAD-01 inspect resolved dependencies and generated imports, verify Boot 3 lifecycle, close channels, prove close/rebind. Avoid a blanket upgrade. |
| Medium | [two write paths:17–37](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/service/AppointmentService.kt#L17-L37), [runBlocking:53–54](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L53-L54), [validation:55–95](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/validation/AppointmentValidator.kt#L55-L95). Unused update permits reference reassignment. Repeated parsing and catch-all errors scatter policy. Blocking JPA inside suspend wrappers adds no asynchronous throughput. | Divergent rules and harder rollback, load testing and diagnostics. | HAD-02/03 use synchronous transactional JPA boundaries, explicit converters, thin handlers and typed failures. Keep slow work separate. |
| Medium | No tests or CI in the tree. [test setup:47–58](backend/core/appointment-service/build.gradle.kts#L47-L58) alone cannot prove coverage. Python inference, training and analytics duplicate feature and model code. | Green empty builds, version drift and hard-to-reproduce regressions. | Require nonzero test counts starting 01 and shared golden feature cases in 08/10. Separate reporting from model code. |
| Low | Tracked copies, stale docs and repeated generated source configuration in [source sets:78–106](backend/core/appointment-service/build.gradle.kts#L78-L106). | Edits to inactive files or confusing builds. | Reconcile guides in each milestone. Consider a separate reviewed cleanup after proving which paths are used. |

## Healthcare and privacy

| Boundary | Evidence today | Target and proof |
|---|---|---|
| Identity and isolation | DB credentials are configurable. No evidence of staff authentication, provider assignment checks or tenant separation. Patient IDs are plain references. | One clinic only. Resolve current account and assignment on every call. Intersect before counts, history, detail and prediction. Test scope changes and default denial. Cross-clinic use would require a separate tenancy and identity design. |
| Data minimization | Visit times, IDs, free text and predictions can identify a person when linked. The ML client includes patient and provider IDs. | Synthetic records only in every environment under this plan. Return text only on authorized detail. Keep patient, provider and narrative fields out of scoring and events. Restrict even pseudonymous visit IDs. Redact proxy, browser, SQL, gRPC and APM data. |
| Transport and secrets | Main DB lacks host publication, but the bridge does not authenticate peers. [client:17–20](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/client/MLService.kt#L17-L20) and Python servers use insecure transport. No verified TLS, secret rotation or at-rest controls. | Publish only required host ports on loopback for the demo. Keep container listeners reachable over their private network. Separate staff, service, migration and runtime credentials. Require TLS and authenticated peers across trust boundaries, encrypted disks/backups and managed key rotation before any broader use. No secrets in images, tracked configs or log exports. |
| Audit and retention | JPA created/updated dates cannot answer who changed what. No verified access audit, retention or recovery policy. | Record actor, visit, action, version, time and request ID atomically with successful writes. Isolate append-only audit access. Separate minimal security events for denied actions. Review read access auditing, retention by record type, deletion, backup expiry and restore drills before real use. |
| Professional review | Source cannot establish organizational safeguards or permitted uses. | Before any real-data pilot, qualified privacy, security, legal and clinical owners must determine HIPAA applicability, roles and agreements, minimum necessary use, risk assessment, patient rights, disclosure rules, incident response, training, access reviews, local law and model governance. No compliance or clinical-performance claim. |

### FHIR mapping opportunities

[Appointment fields:58–71](backend/shared/protos/appointment/v1/appointment.proto#L58-L71) and [commented participants:162–188](backend/shared/protos/appointment/v1/appointment.proto#L162-L188) are hints. There is no demonstrated FHIR resource serializer, endpoint, profile, terminology binding, CapabilityStatement or exchange test.

**Recommendation.** Keep the existing scheduling domain. Preserve the information an adapter will need during HAD-02 and HAD-05. Use [HL7 FHIR R4 Appointment](https://hl7.org/fhir/R4/appointment.html) as a worked design reference only. Choose the actual release, implementation guide, terminology and identifier authority with the recipient. No FHIR service, dependency or conformance claim belongs in the MVP.

| Decision | Preserve in HAD-02 and HAD-05 | Future adapter responsibility |
|---|---|---|
| Identity | Stable decimal appointment IDs, immutable opaque patient and provider references, and a distinct staff identity. Keep ID strings through HTTP. | Map business IDs as `Identifier.system` plus `value` under a controlled namespace. Keep server-assigned resource IDs and versions separate. Resolve external references through an authorized crosswalk. Reject ambiguous matches. |
| Participants | Preserve both parties and avoid conflating a login, a professional and an assignment. | Map the patient to a Patient actor and the provider to a Practitioner, or [PractitionerRole](https://hl7.org/fhir/R4/practitionerrole.html) when organization or role context matters. R4 requires a status for each participant. A booking does not establish individual acceptance. Require a documented source or reject an underdetermined export. |
| Lifecycle | Retain all five internal states and distinguish visit reason, cancellation explanation and staff notes. | Candidate [R4 status mappings](https://hl7.org/fhir/R4/codesystem-appointmentstatus.html) are `COMPLETED → fulfilled`, `CANCELLED → cancelled`, `NO_SHOW → noshow`. Map `SCHEDULED` to `pending` only if acceptance is outstanding. A reserved visit and a confirmed visit may both map to `booked`. Record lossy conversions and never infer confirmation on import. |
| Coding | Keep stable visit-type values and separate cancellation text. Preserve missing legacy explanations as unknown. | Use a versioned mapping of local type and reason to approved systems, codes and display terms. R4 uses `appointmentType` and `cancelationReason`. Do not invent codes, export unrestricted notes or treat a reason as a diagnosis. Validate required bindings and fail on unsupported mappings. |
| Time | Preserve actual start and end as offset-aware instants with microsecond precision. Keep clinic zone metadata separate. | Map to `start` and `end` with explicit offsets. Check equivalent instants, folds, precision loss and date boundaries in both directions. A UTC timestamp alone cannot recover the original zone. |
| Availability | Keep the current interval and overlap model. | [Schedule](https://hl7.org/fhir/R4/schedule.html) describes resource availability and [Slot](https://hl7.org/fhir/R4/slot.html) a potential booking interval. Require an authoritative inventory, exceptions and capacity before modeling either. Empty space in a filtered schedule cannot prove availability. |

**Optional demonstration after HAD-07.** A separately approved, read-only adapter could export a synthetic visit from the authorized detail projection to a local fixture. This demonstrates identifier resolution, status loss and profile validation without adding a second scheduling authority. Pin a sample profile, validate positive and negative fixtures, exercise all five states and unresolved actors, and compare round-trippable fields offline. Report losses explicitly. It can proceed independently of ML. Defer live EHR traffic, writes and bidirectional synchronization until there is a partner agreement covering identity, consent, access, audit, retry deduplication and conflict ownership. No generic new microservice is justified.

## ML review

**There is no verified path from a trained artifact to a reliable response.** A source-level network definition, an explicitly simulated score and validated production inference have different evidence requirements. Nothing was trained, loaded, downloaded or deployed here.

1. **Input and transport.** [predictNoShow:270–309](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L270-L309) reloads by appointment ID, a useful starting point. The client sends identifiers, offset-free time, enum and `dayOfWeek` as a name and `timeOfDay` as clock text. [ML wire format:31–48](backend/shared/protos/ml/v1/ml_service.proto#L31-L48) has `additional_data` at 6. [prediction gRPC:92–113](backend/ml/prediction-service/src/main.py#L92-L113) reads `features`. [model gRPC:56–72](backend/ml/model-service/src/model_service.py#L56-L72) reads `appointment_data`. Neither field exists. The response uses common `RiskLevel`. A second enum in [ML:104–109](backend/shared/protos/ml/v1/ml_service.proto#L104-L109) happens to share numbers. Do not depend on duplicate definitions.
2. **Startup and transport parity.** Compose targets 6561 while Python specifies 50051. The P Dockerfile generates only ML under a versioned input path, imports flat names and starts Uvicorn. `src.main:app` bypasses the gRPC startup under `__main__`. [P/src package:1–4](backend/ml/prediction-service/src/__init__.py#L1-L4) eagerly imports the app. The top-level `models` import also depends on the search path. P and M have independent inference code. A and M import stubs under `healthcare.*` although Python generation follows paths relative to the include root. Test actual images and imports, not only in-process doubles.
3. **Availability of features.** [M features:6–25](backend/ml/model-service/src/models/no_show_model.py#L6-L25) and [P features:6–25](backend/ml/prediction-service/src/models/no_show_model.py#L6-L25) expect ten values. The appointment can supply clinic weekday, minute and type once time handling is fixed. Previous no-shows and days since last visit require scoped, point-in-time history and a definition of actual attendance. Age, gender, insurance, distance and weather have no reliable source here. Do not fabricate them or add demographic collection for a demo. Preserve the visit snapshot as known at score time, including changes before versus after rescheduling.
4. **Preprocessing and training.** [M training:36–76](backend/ml/model-service/src/models/no_show_model.py#L36-L76) and [P duplicate:36–76](backend/ml/prediction-service/src/models/no_show_model.py#L36-L76) fill absent values with zero, return `(1,10)` per row and stack to `(N,1,10)` against a ten-wide input. Strings can contaminate numeric arrays. [gRPC preprocessing:149–195](backend/ml/model-service/src/model_service.py#L149-L195) uses modulo weekday, normalized hour and a different type vocabulary. [A:43–132](backend/ml/analytics-service/src/models/analytics_model.py#L43-L132) repeats a network. Arbitrary training dictionaries, no verified split, no fitted-transform contract and no time-cutoff checks leave leakage and reproducibility unresolved. Early stopping restores weights while the code reports final history entries. Re-evaluate the exported candidate.
5. **Artifacts and loading.** The three `src/models/base_model.py` files share a blob. [save_model and load_model:28–40](backend/ml/model-service/src/models/base_model.py#L28-L40) log to a run, then address a registry URI without demonstrated registration. `evaluate` is empty. `no-show` and `no_show_prediction` differ. Mutable `latest` does not ensure provenance. P calls `load_model(name, version)` where only `version` is accepted. M gRPC builds a fresh untrained network. The Compose mount and MLflow client do not prove versioning. Compose publishes model port 6563 while the gRPC script selects 50051. Require versioned local manifests, trusted artifacts and offline parity.
6. **Output and latency.** Python supplies fixed confidence and omits the appointment echo in its gRPC result. Kotlin forwards unvalidated probability, factors and recommendation. [clinical placeholders:74–147](backend/ml/model-service/src/model_service.py#L74-L147) lack evidence for clinical use. Never report these as explanations. Bound ML waits to 1.5 seconds, keep them outside DB transactions, reject invalid provenance and discard stale results. Track latency, invalid response counts and timeouts without labels containing IDs. No measured latency or service level exists yet.
7. **Reporting.** Only P's HTTP path schedules a report. It calls `datetime.utcnow()` on a module before the try block, performs blocking requests in async code and ignores response status. The actual Spring transport is gRPC. A targets empty gRPC handlers at 50052 while its separate web script defaults to 8001 and Compose expects 6562. Its model initializer creates tables on import, with JDBC syntax unsuitable for SQLAlchemy and no event uniqueness. Separate computed previews from displayed previews and recorded outcomes.
8. **Quality and equity.** Use a training-prevalence baseline and a transparent candidate first. Type codes are categorical and times are cyclic. Document encoding limitations. Evaluate calibration, false positives, prevalence changes and temporal or repeated-patient effects before considering more complexity. Future validation needs representative governed data, subgroup review with uncertainty and minimum sample sizes, drift thresholds, delayed outcome linkage, human oversight and a disable path. Synthetic results cannot establish fairness, usefulness or clinical validity. Never rank, deny or delay access based on a preview.

## Diagrams

### Current system from source

Solid arrows show code paths or declared startup behavior. Dotted arrows indicate incomplete connections. The diagram does not certify that a container starts.

```mermaid
flowchart LR
    Client[gRPC caller] --> Server[Manual Spring gRPC server]
    Server --> H[AppointmentGrpcService]
    H --> S[AppointmentService]
    S --> R[JPA repository]
    R --> DB[(PostgreSQL)]
    H --> C[Blocking ML client]
    C -. "6561 vs 50051" .-> G[Python gRPC handler]
    P[Prediction image] --> U[Uvicorn import]
    U -. "startup and loader gaps" .-> F[FastAPI prediction]
    F -. "HTTP hook only" .-> A[Analytics FastAPI]
    A -. "JDBC URL" .-> DB
    AI[Analytics image] --> AG[Empty gRPC responses]
    MI[Model image] --> MG[Separate model gRPC script]
    M[Model FastAPI module] -. "log and load" .-> Registry[Unverified MLflow registry]
```

### Recommended architecture

```mermaid
flowchart LR
    Staff[Staff browser] --> Web[React UI and same-origin proxy]
    Web --> HTTP[Spring MVC]
    Internal[Internal clients] --> RPC[Appointment gRPC]
    subgraph Core[One Spring deployment]
        HTTP --> Policy[Identity and policy]
        RPC --> Policy
        Policy --> Cases[Scheduling use cases]
        Cases --> Store[JPA and audit]
        Cases -. "explicit request only" .-> Preview[Preview adapter]
    end
    Store --> PG[(Scheduling schema)]
    Preview -. "HAD-08" .-> P[Internal Python demo]
    P -. "HAD-09 bounded worker" .-> Events[Event ingestion]
    Events --> ES[(Restricted event schema)]
    Train[HAD-10 offline experiment] --> File[Versioned local bundle]
    File --> Check[Offline parity test]
```

### Service dependencies

The two groups compare the current Compose start graph with the proposed one. Arrows mean “requires for startup”. Optional reporting and scoring calls do not add startup edges to core.

```mermaid
flowchart TB
    subgraph Today[Current]
        App[appointment-service] --> DB[db]
        App --> P[prediction-service]
        P --> M[model-service]
        A[analytics-service] --> M
    end
    subgraph Target[Proposed]
        Web[web profile] --> Spring[appointment-service]
        Spring --> D[healthy db]
        Events[analytics profile] --> D
        Demo[prediction profile independent]
        Model[model profile offline only]
    end
```

### Appointment creation after HAD-05

```mermaid
sequenceDiagram
    actor Staff
    participant API as Spring adapter
    participant S as Scheduling service
    participant D as PostgreSQL
    Staff->>API: Submit visit once
    API->>S: Authenticated actor and typed input
    S->>S: Authorize, sample clock, validate instants
    alt Invalid or forbidden
        S-->>API: Safe rejection without write
    else Valid
        S->>D: Begin and insert scheduled visit at version 1
        alt Active patient or provider overlap
            D-->>S: Named exclusion violation
            S->>D: Roll back
            S-->>API: Slot conflict
        else Insert succeeds
            S->>D: Insert audit and commit together
            D-->>S: Committed visit
            S-->>API: Exact detail
        end
    end
    API-->>Staff: 201 and Location or mapped failure
```

### No-show preview after HAD-08

```mermaid
sequenceDiagram
    participant UI as Selected detail
    participant Core as Spring
    participant DB as PostgreSQL
    participant P as Python scorer
    UI->>Core: Request preview by visit ID
    Core->>DB: Read permitted visit and release connection
    alt Denied, missing, ineligible or disabled
        Core-->>UI: Safe error without ML call
    else Eligible and enabled
        Core->>P: ID, UTC start, type and demo features
        alt Timeout, disabled upstream or invalid result
            Core-->>UI: 503 without substitute
        else Valid simulated response
            P-->>Core: Echo ID, probability, band and provenance
            Core->>DB: Recheck scope, version and eligibility
            alt Changed or access lost
                Core-->>UI: Discard and return appropriate error
            else Still current
                Core-->>UI: Labeled preview for scored version
                UI->>UI: Match current panel, session and version
            end
        end
    end
```

### Authentication and authorization after HAD-04 and HAD-05

```mermaid
flowchart TD
    Login[Browser auth POST] --> Origin{Exact allowed Origin}
    Origin -->|No| Forbidden[403]
    Origin -->|Yes| Auth[Verify login or refresh cookie]
    Auth -->|Invalid| Deny[401]
    Auth -->|Login or rotation| Session[Active session and token pair]
    Auth -->|Logout| Revoked[Revoke session and expire cookie]
    Session --> Bearer[HTTP or gRPC bearer]
    Bearer --> Check{Valid JWT, active session and staff}
    Check -->|No| Deny
    Check -->|Yes| Role{Action allowed}
    Role -->|No| Forbidden
    Role -->|Yes| Scope[Intersect with current assignment]
    Scope -->|Missing single visit| Missing[404]
    Scope -->|Authorized| Run[Scoped query or mutation]
```

### Proposed data flow and trust boundaries

```mermaid
flowchart LR
    Browser[Staff memory] -->|typed commands| Core[Spring]
    Core -->|permitted projections| Browser
    Core -->|visit and audit transaction| DB[(Core tables)]
    DB -->|recorded status only| Summary[Day aggregate]
    Summary --> Core
    Core -. "visit ID and minimal features" .-> Score[Demo scorer]
    Score -. "versioned simulated result" .-> Core
    Score -. "optional sanitized event" .-> Q[Bounded queue]
    Q -->|service credential| Ingest[Private ingestion]
    Ingest -->|unique event ID| Facts[(Events only)]
    Synthetic[Synthetic snapshots and outcomes] --> Offline[Offline evaluation]
    Offline --> Report[Metrics and artifact manifest]
```

## Traceability

Status applies to observed source at the pinned revision. **PARTIALLY IMPLEMENTED** denotes reusable behavior with material gaps. **NOT IMPLEMENTED** means the requested capability is absent. **REQUIRES REDESIGN** means an existing path conflicts with the target design. **BLOCKED** and **REQUIRES VERIFICATION** are available for dependency and evidence gaps. Use **COMPLETE** only after application verification. These findings were reconciled locally on 28 December. See [progress](#progress) for authorization and test status. Priority P0 blocks safe foundations, P1 delivers the MVP, P2 and P3 are optional.

| ID | Specification | Current Status | Existing Implementation | Missing Work | Dependencies | Priority | Complexity | Verification Method |
|---|---|---|---|---|---|---|---|---|
| HAD-01 | [Local stack](docs/specs/01-local-stack.md) | COMPLETE | [Compose](docker-compose.yml), [Gradle](backend/core/appointment-service/build.gradle.kts), [smoke test](scripts/smoke.sh) | Regression review pending | Local Docker and JDK 17 | P0 | Large | [01a–c reverified](#had-01-review-remediation) |
| HAD-02 | [Appointment writes](docs/specs/02-appointments.md) | PARTIALLY IMPLEMENTED | [create:31–63](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L31-L63), [entity:9–49](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/model/Appointment.kt#L9-L49) | Time, status, version, migration and races | 01 | P0 | Extra Large | 02a–e real PostgreSQL, migration recovery, RPC and races |
| HAD-03 | [Schedule and history](docs/specs/03-schedule.md) | PARTIALLY IMPLEMENTED | [range:50–58](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/service/AppointmentService.kt#L50-L58), [list wire:89–102](backend/shared/protos/appointment/v1/appointment.proto#L89-L102) | Shared filters, counts, scoped history, stable paging | 02 | P0 | Large | 03a–d fixture, numeric ties, scope and DST |
| HAD-04 | [Staff access](docs/specs/04-access.md) | NOT IMPLEMENTED | [registration point:20–26](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/config/GrpcServerConfig.kt#L20-L26), [placeholders:19–20](.env.example#L19-L20) | Staff, sessions, dual policy and audit | 03, HTTP repeats in 05 | P0 | Extra Large | 04a–d rotation, authorization, privacy and audit |
| HAD-05 | [Browser API](docs/specs/05-http.md) | NOT IMPLEMENTED | [Web dependencies:24–29](backend/core/appointment-service/build.gradle.kts#L24-L29), [service:13–20](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/service/AppointmentService.kt#L13-L20) | Typed MVC, errors, headers and parity | 04 | P1 | Large | 05a–c OpenAPI and cross-transport tests |
| HAD-06 | [Day dashboard](docs/specs/06-dashboard.md) | NOT IMPLEMENTED | No UI. [API claims:65–83](README.md#L65-L83) only | Client, state, accessible layout and reads | 05 | P1 | Large | 06a–c paired reads, viewport and cross-tab identity tests |
| HAD-07 | [Staff workflows](docs/specs/07-workflows.md) | NOT IMPLEMENTED | [partial backend commands:139–268](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt#L139-L268) only | Forms, actions, conflict recovery, outcomes | 06 | P1 | Large | 07a–e version sequence, lost responses, two tabs, no Python |
| HAD-08 | [No-show preview](docs/specs/08-no-show.md) | REQUIRES REDESIGN | [client:17–40](backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/client/MLService.kt#L17-L40), [scorer:92–113](backend/ml/prediction-service/src/main.py#L92-L113) | Unified schema, isolated demo, failure and freshness | 07 | P2 | Extra Large | 08a–d image, contract and outage tests |
| HAD-09 | [Prediction events](docs/specs/09-events.md) | REQUIRES REDESIGN | [hook:34–52](backend/ml/prediction-service/src/main.py#L34-L52), [ingestion:71–95](backend/ml/analytics-service/src/main.py#L71-L95) | Identity, backpressure, authorization and deduplication | 08 only | P3 | Large | 09a–c concurrency, retry and isolation tests |
| HAD-10 | [Offline evaluation](docs/specs/10-model.md) | REQUIRES REDESIGN | [training:36–88](backend/ml/model-service/src/models/no_show_model.py#L36-L88), [loader:28–40](backend/ml/model-service/src/models/base_model.py#L28-L40) | Snapshot schema, splits, baseline, report and reload | 08 only | P3 | Large | 10a–c repeatability and cross-environment parity |

## Roadmap

### Phase 0 — Review and reconciliation

- [x] Preserve the Cloud architecture review, source findings and supplied acceptance criteria.
- [x] Verify Darwin, the nested Git root, origin, branch, commit, history and initial clean state.
- [x] Inspect the archive, compare all destinations, install 17 files and reconcile both guidance documents against local implementation and configuration.
- [x] Incorporate the engineering recommendations and separate design choices from runtime work.
- [x] Verify documentation, original spec bytes, references and final Git scope. See [local validation](#local-validation).

**Separate authorization gate** · The user authorized HAD-01 only after Phase 0. Approval is still required for HAD-02 and later work.

### Phase 1 — Backend foundation

- [x] HAD-01 make scheduling independently startable on an isolated local machine.
- [ ] HAD-02 preserve every visit invariant through migrations, writes and races.
- [ ] HAD-03 make paging, counts and history agree. Keep pre-auth builds isolated.

### Phase 2 — Staff identity and HTTP

- [ ] HAD-04 authenticate staff, enforce scope and audit successful writes.
- [ ] HAD-05 provide the agreed browser contract and repeat security tests across transports.

### Phase 3 — Scheduling MVP

- [ ] HAD-06 deliver the accessible daily view and scoped detail.
- [ ] HAD-07 deliver booking through outcomes. Stop for release review with all Python services off.

### Phases 4 and 5 — Optional extensions

- [ ] Phase 4 · HAD-08 introduce an explicitly simulated preview.
- [ ] Phase 4 · HAD-09 add optional, best-effort event ingestion only if diagnostic events are useful.
- [ ] Phase 5 · HAD-10 evaluate a synthetic candidate offline. Do not make 09 a dependency or enable a trained serving mode.

### Phase 6 — Future considerations outside the MVP

| Trigger | Candidate and boundary |
|---|---|
| Optional interoperability demonstration after 07 | [Read-only synthetic mapping](#fhir-mapping-opportunities) against a selected profile. Live exchange requires an approved partner, identity resolution and consent review. |
| Measured staff workflow need | Consider availability management, waitlists, reminders or real-time notifications after defining capacity, delivery guarantees, consent and safe message content. |
| A governed outcome source and validated use case | Advanced analytics, calibration and drift monitoring with delayed labels, human review and a rollback threshold. Avoid retraining from prediction events. |
| Stable repeatable local checks | Move the same checks into CI with isolated DBs, dependency checks and protected artifacts. Add profiling and indexes from measured query plans before caching. |
| An approved deployment target | Design cloud networking, key management, production observability, backups, restores, incident response, load budgets and deployment rollback together. No deployment in this plan. |

## Milestones

Each milestone below describes work for a future authorized session. Paths use the [source map](#current-state). Named new files are suggestions. Criteria summaries supplement the full linked text. **01a–c passed locally. All other acceptance IDs remain unverified in the application.** The 15 original spec files remain unchanged. Additional cases below extend their acceptance criteria without changing their IDs. Each milestone also inherits the [quality strategy](#quality-strategy), including regression, security, documentation and rollback evidence. Commands are future targets and may require files or tests that do not exist yet.

### HAD-01 · Local development and infrastructure

[01a–c](docs/specs/01-local-stack.md) · **COMPLETE locally** · [Verification and remaining limitations](#had-01-verification). A clean setup gives developers a repeatable baseline independent of ML.

- [x] **Build baseline.** Record actual Gradle and Compose failures separately. Inspect Java 17, wrapper permissions, generated Java imports, `javax.annotation` requirements, reflection runtime, starter auto-configuration and duplicate source roots. Reproduce a dependency failure before changing its version. The separately authorized R005 correction below addresses a verified metadata mismatch without a demonstrated listener failure.
- [x] **Image and profiles.** Reuse `backend/docker/appointment-service/Dockerfile` with repository-root context. Use a multi-stage build and a strict `.dockerignore`. Retain the wrapper JAR. Exclude credentials, caches, mirrors, local data, models and host outputs. Build inside the first stage and copy exactly one executable `bootJar` to the runtime stage. Align both Compose files, `.env.example` and setup guidance. Make `db` and `appointment-service` the only defaults. Give `prediction`, `analytics` and `model` separate profiles. Remove the startup dependencies of prediction and analytics on model-service. Validate profile config only. Defer Python builds.
- [x] **Readiness.** Update B build/resources as necessary, K `config/GrpcServerConfig.kt`, `client/MLService.kt` and `grpc/AppointmentGrpcService.kt`. Add a small health controller, listener integration test and local smoke check. Give one component ownership of each listener and cleanup. Disable scoring without contacting Python. Require a successful PostgreSQL health check before Spring initialization. Add a Spring health check that runs inside the runtime image. Follow the port table below. No schema redesign.
- [x] **01a.** Generate usable stubs and executable JAR. On disposable PostgreSQL probe both listeners, including absent positive ID → `NOT_FOUND` over the real RPC port. Close and reopen the context. After 04 use an authenticated permitted client and separately expect anonymous denial.
- [x] **01b.** Prove image build without previous host output. Assert only two running services and expected bindings. Bound the outage test, observe `/health` 200 UP → 503 DOWN → 200 UP after DB recovery. Ensure a probe binary actually exists in the image.
- [x] **01c.** Read the same synthetic ID after container recreation on the same isolated volume. Check health redaction and no registry traffic. Add an assertion that no request reaches Python and prove profile combinations cannot pull model-service into core.

#### Network and lifecycle checks for 01b–c

[Compose service names](https://docs.docker.com/compose/how-tos/networking/) resolve on the project network. Container loopback reaches only that container. Bind Spring HTTP to a reachable container interface such as `0.0.0.0:8080`. Restrict access at host publication. Binding Spring only to `127.0.0.1` inside the container would prevent forwarding.

| Target inside the project network | Host publication by default | Verification |
|---|---|---|
| `appointment-service:8080` HTTP | `127.0.0.1:8080:8080` only | Probe from host and container. Minimal DB-based health, no connection strings. |
| `db:5432` PostgreSQL | None | Use container DNS from Spring. Check DB readiness with the configured database and role. |
| `appointment-service:9090` gRPC | None | Probe via an in-network client. Host integration tests start their own listener. |
| `prediction-service:50051` gRPC and `prediction-service:8001` HTTP | None | Future `prediction` profile only. Starting a profile never enables scoring by itself. |
| `analytics-service:6562` HTTP | None | Future `analytics` profile only. No core startup dependency. |

- [x] Use a unique project name, isolated network, disposable credentials and a project-owned volume. Check for inherited settings, overrides and shared resource names. No Python, external model, registry or analytics traffic during core start, health, reads or writes. Disable the preview RPC with `UNAVAILABLE` and assert zero outbound attempts. Distinguish deliberate build dependency retrieval from runtime traffic.
- [x] Verify delayed DB readiness, bounded probe timeouts, startup failure diagnostics without secrets, and recovery. On shutdown stop accepting work, close servers, channels and pools, then prove restart without leaked ports. Recreate containers against the same test volume for 01c before teardown. Leave unrelated projects and volumes untouched. Web publication belongs to the optional HAD-06 profile.

#### Integration database checks for 01a and later milestones

- [x] Start a fresh PostgreSQL 15 instance for the test run. Prefer Testcontainers with reuse off. A host Gradle process takes the container’s [runtime host and mapped port](https://java.testcontainers.org/features/networking/) or generated JDBC URL after startup. Inject that exact URL, unique database, user and password through test-only Spring properties before creating the application context. The normal Compose DB stays private.
- [x] An equivalent isolated Compose test project may run the test client on its own network or use a test-only override with a dynamically assigned loopback port. Discover its port from that project. Never reuse the development stack, a shared volume, a fixed localhost fallback or inherited credentials. Match the effective datasource to this run’s provisioned instance **before** JPA or any schema initializer can connect. A database name suffix alone is insufficient.
- [x] Fail the integration task when the container, settings or isolation proof are missing. Exercise missing Docker, an absent URL and an attempted external override. Assert no fallback connection or DDL. Override `ddl-auto` explicitly. Permit scratch schema creation only on the verified throwaway DB in 01. From 02 run migrations there and validate. Do not rely on an ignored local profile.
- [x] Start independent synthetic fixtures and an injected clock per test as applicable. Use ephemeral HTTP and gRPC ports where practical and read back actual ports. Test close and rebind separately. The listener test makes both assertions in one case. Reset state deterministically between cases. Release owned resources on failure as well as success. Require fresh test reports showing the named integration tests executed, with nonzero counts. The module’s `verifyHad01` task must reject missing, filtered-out, disabled, skipped or `NO-SOURCE` coverage.

**Verify** with the stack and JVM commands below, inspecting services and probes before the host build. **Done** when a second clean run works with the same documented setup and no hidden output dependency. **Rollback** the image/config changes together, isolate any failed test project and preserve all volumes. Never start legacy automatic DDL against user data.

### HAD-02 · Appointment integrity

[02a–e](docs/specs/02-appointments.md) · **PARTIALLY IMPLEMENTED** · Extra Large because it changes persistent representation, wire behavior and concurrent writes. Requires 01, controlled disposable DBs and a migration decision. The benefit is a booking whose actual time and status survive edits and contention.

- [ ] **Migration rehearsal.** Inspect real metadata and sequence state privately before any baseline. Add reviewed migrations under the proposed `backend/core/appointment-service/src/main/resources/db/migration/`, schema validation and legacy fixtures. Evaluate Flyway with the existing Boot line, PostgreSQL `btree_gist` availability and migration privileges. Preflight every row before mutation. Preserve IDs, sequence, null-text meaning and audit instants. Use the zero-based Kotlin enum order, stable strings and an explicit legacy zone for all naive dates. Stop on unknown codes, DST gaps/folds, invalid intervals, active overlap or incompatible data. Do not infer missing cancellation explanations.
- [ ] **Domain rules.** Reuse `model/Appointment.kt`, enum converters, validator intent and JPA repository. Update K `service/AppointmentService.kt`, `validation/AppointmentValidator.kt`, `grpc/AppointmentMappers.kt` and handler. Add an injectable clock, command validation, transition tests and safe error mapper. Enforce canonical references, signed positive decimal IDs, supported types, empty resource, text code-point limits and exact UTC instants. Persist actual end, original reason, independent cancellation and immutable references. Use one audit-time source.
- [ ] **Wire cutover.** In `backend/shared/protos/appointment/v1/appointment.proto` tags 13/14 on Appointment, 7 on Update and 3 on ChangeStatus and Cancel are free at this SHA. These tags were checked locally. Recheck at implementation time and regenerate consumers together. Reject missing/zero expected versions. Additive fields preserve wire parsing but **break legacy writes**. Inventory consumers and test an older request. Coordinate transition or version the interface if external clients cannot migrate.
- [ ] **Atomicity.** In a transaction check scoped existence, expected version, transition/time, then conflict. Create at version 1. Require expected versions in 1 through 9007199254740991, increment once per accepted mutation and flush before responding. Verify Hibernate initialization or use an explicit compare-and-increment. Prevent missed or double version increments and define behavior at the safe-integer ceiling. For a creation or reschedule enforce a future start, and require the existing visit to be in the future on edit. Count reason and notes in Unicode code points with maxima of 500 and 1,000. Validate the 1–500 character cancellation explanation before trimming it for storage. Enforce positive duration and separate named partial exclusions on active patient and provider ranges `[start,end)`. Map only those constraints to slot conflict. Handle flush and commit failures outside the failed transaction.
- [ ] **02a–b.** Verify `11:00–11:20 -06:00` → `17:00–17:20Z`, same reason, one confirmed row at version 3. Reject malformed and overflowing IDs, offsets missing, invalid times/types/resources, invalid references and text one over each limit. Include multibyte characters, clearing text, non-hour offsets and subsecond persistence.
- [ ] **02c.** Exercise every state and boundary. Before start allow confirm from scheduled, edit/cancel from active. Lock at start until end, then allow only outcomes from active. Terminal writes fail. Preserve both reasons. Stale cancel/edit → ABORTED before a fresh terminal-state rejection. Unsupported targets are invalid input.
- [ ] **02d–e.** Race provider overlap, patient overlap and same-version edits with independent committed transactions. Assert one winner, adjacency, distinct pairs and slot reuse. Test initialization, all ordinals, nonconsecutive IDs, restart, next ID, nulls and preflight failure with unchanged originals. Require migration diagnostics without record contents.

#### Additional acceptance for 02a–e

- [ ] **Precision.** Store visit and audit instants in [PostgreSQL](https://www.postgresql.org/docs/15/datatype-datetime.html) `timestamptz(6)`. Use Kotlin `Instant` on a microsecond grid. Truncate only server-generated clock samples to this grid before comparisons and persistence. Require explicit offsets on REST and gRPC input. Reject nonzero sub-microsecond remainders before converting or comparing. Emit canonical UTC `Z` with at most six fractional digits. Preserve full strings or equivalent exact values in the browser, including on a text-only edit. A millisecond `Date` round trip can lose precision. Test `.123456`, rejected `.1234567`, an offset crossing midnight and a one-microsecond boundary. Derive display offsets from the clinic zone. The original input offset is not recoverable from a stored instant.
- [ ] **02d.** Enforce positive duration and two named [PostgreSQL range exclusions](https://www.postgresql.org/docs/15/rangetypes.html), one per patient and one per provider, over `tstzrange(start_time,end_time,'[)')`. Both predicates must be exactly `status IN ('SCHEDULED','CONFIRMED')`. Test scheduled against confirmed, identical periods, partial overlap, adjacency, unrelated parties, self-edits, cancelled then replacement booking, and exclusion of completed and no-show history. Synchronize independent transactions at a barrier. Race bookings, same-version edits and edits of different visits into the same slot. Assert one winner, correct conflict class and unchanged loser, version and success audit.
- [ ] **02e.** Use synthetic legacy copies. Verify physical column types, nullability, all five status and type ordinals against Kotlin (0–4, distinct from wire values 1–5), IDs with gaps, existing text, audit timestamps and next sequence position including a sequence already ahead of the largest ID. Require a documented source timezone for each legacy time column, including audit values. `America/Chicago` is a fixture setting only. Block unknown zones, ambiguous folds, nonexistent DST times, invalid codes, collisions or lossy conversions before mutation. Require authoritative resolution and rerun preflight.
- [ ] **Recovery.** Quiesce writers and capture a restorable snapshot with row and sequence metadata. Rehearse injected failure, rollback and restore on the disposable copy. Verify row equality, sequence state and safe retry, then restart and insert a new row without collision. Check sequence state independently of transaction rollback. Document roll-forward versus restore, who authorizes recovery and how post-cutover writes would be reconciled. Never downgrade silently.

**Verify** with JVM plus PostgreSQL migration and generated-client suites. **Done** when all five criteria and rollback rehearsal pass. **Rollback** by stopping writers, retaining the original snapshot and using a reviewed forward repair or rehearsed restore. Never run an incompatible writer or silently downgrade migrated rows.

### HAD-03 · Scheduling, filters and history

[03a–d](docs/specs/03-schedule.md) · **PARTIALLY IMPLEMENTED** · Large because projections, totals, history and DST must agree under authorization. Requires 02. A scheduler must be able to trust the same day's list and denominator.

- [ ] Update K `repository/AppointmentRepository.kt`, service, gRPC handler and mapper, `util/PaginationUtils.kt` and list validation. Reuse existing pagination and history messages. Add a shared criteria builder, compact projection, grouped summary query and fixture loader restricted to tests. Pass an explicit scope until 04. No separate summary microservice or new RPC required.
- [ ] Intersect scope with exact patient, provider, status and type filters before rows or counts. Accept an unfiltered day. Use successive clinic midnights, start in `[from,to)`, ascending numeric `(start,id)` and reverse for patient history capped strictly before now. Keep overnight visits on their start date. Hide reason, notes and cancellation text even on gRPC, including the existing history notes field.
- [ ] Use decimal page indices, default 25, cap 100, reject overflow and malformed tokens. Handle large offsets before ORM conversion. Return an empty token on the last page, keep total beyond it. Define a tested overflow policy for `backend/shared/protos/common/v1/common.proto:41–45` signed 32-bit totals and max page increment. Never wrap. Use JPA criteria and PostgreSQL projections first. Consider indexes on `(start_time,id)` and party-prefixed equivalents only after query plans.
- [ ] **03a–b.** At the fixture clock assert pages `110,101,102` → `103,104,105` → `106,107` → empty, tokens 1, 2, empty and total 8. Assert scheduled/confirmed/completed/cancelled/no-show counts 3/1/2/1/1, rate 1/3, scheduled-only null rate, zero-result counts and combined IDs 101/106.
- [ ] **03c–d.** Same-day P-01 history is 103/101, restricted to 101 for DR-A. Test the 104/105 size-five tie, missing pagination, invalid filters, exactly-now exclusion, future ranges, empty results, 23/25-hour days, midnight adjacency and an overnight visit. Check enum omission versus unrecognized values.

#### Additional acceptance for 03a–d and 06a–c

- [ ] Seed a separate past tie for one patient with numeric IDs `9` and `10`, at the same start, using terminal rows so active overlap constraints still hold. Split it across size-one pages. Schedule returns `"9"` then `"10"`. History returns `"10"` then `"9"`. Repeat against unchanged data and verify identical order and tokens across SQL, gRPC and HTTP. Preserve decimal strings in the UI without lexicographic sorting or conversion through floating point.
- [ ] Check empty scope, conflicting provider filters, status/type combinations, empty day, final and beyond-end pages. Assert the same scoped predicate for all rows, counts and history. Filter before pagination. Reject signed, spaced, non-decimal or overflowing tokens including `2147483648`, page size 101 and invalid explicit HTTP zero. Test proto zero default, index `2147483647`, checked offset arithmetic and unrepresentable totals. Never wrap or reset malformed input to page zero.
- [ ] Inserts, moves and cancellations between index-based requests can repeat or skip rows. Pair list and summary by identity, scope, date, filters and request generation. Compare `totalCount` with the full summary total and the sum of its five counts, never with current page length. On disagreement retry the pair once. If still inconsistent, withhold the pair, expose manual refresh and show only a labeled previous result for the same authorized query if available. Reset paging on filter changes. Equal totals can still hide a status change. Test a same-count edit and manual refresh before considering a shared snapshot token.

**Verify** JVM tests against real PostgreSQL, fixture plus generated-client parity. **Done** when scoped rows and whole-filter aggregates agree for each scenario. **Rollback** by reverting query changes as a unit or disabling affected routes, never falling back to unscoped reads.

### HAD-04 · Authentication and authorization

[04a–d](docs/specs/04-access.md) · **NOT IMPLEMENTED** · Extra Large due to browser sessions, two transports, revocation and atomic auditing. Requires 03 and agreement on the demo permission matrix. Staff must see only the records and actions their current assignment permits.

- [ ] Add Spring Security, a supported JWT verifier/encoder, K `security/` policy and interceptors, auth controllers, security tests and migrations for staff, sessions, refresh digests and restricted mutation audit. Use local-only idempotent synthetic seeding with an adaptive password encoder and runtime inputs. Enforce unique usernames and valid assignments. No registration or public seed endpoint.
- [ ] Set exact allowed Origin for login, refresh and logout. Use a short signed access token with issuer, audience and active session checks, capped at 15 minutes or absolute expiry. Rotate an opaque HttpOnly SameSite=Strict cookie at `/api/v1/auth` atomically with an eight-hour absolute limit. Require Secure outside isolated loopback. Logout revokes access immediately on both transports. Keep tokens out of logs and URLs.
- [ ] Reuse manual gRPC registration only if chosen in 01. Apply metadata verification and the same service policy as HTTP. Disable public reflection. Admin can perform all actions. Scheduler can book, edit, confirm and cancel but cannot record outcomes. Provider can read assigned visits and record their outcomes only. All roles may request eligible previews inside scope. Deny unknown roles, disabled accounts and missing provider assignments.
- [ ] Check role capability before lookup, then scope. Bind each audit record to the actor, visit, action, timestamp, version and server-generated request ID. Use forbidden for denied actions regardless of ID, indistinguishable missing for absent and out-of-scope permitted detail. Conflicting list filters yield no rows. Preview checks scope and eligibility before unavailable. Store exactly one success audit in the write transaction. Prove an audit failure rolls back the mutation.
- [ ] **04a.** Test real cookie rotation, uniform credential rejection, invalid issuer/audience/signature, disabled staff, token and session expiry, origin rejection, logout and racing refresh. Add refresh/logout races and reassignment mid-session. Reject consumed tokens without clearing a concurrently issued valid cookie inadvertently.
- [ ] **04b–d.** Cover every role, method and anonymous access via gRPC. DR-A gets four rows and cannot discover 105 through any projection. Test eligible outcomes, denied writes, exactly one audit per commit and sentinel absence from headers logged, SQL, traces and safe errors. Repeat appointment HTTP cases in 05.

#### Additional acceptance for 04a–d, 05b and 06c

- [ ] Race two refreshes with one cookie. Exactly one rotates it. The loser gets 401 without expiring the winning cookie. A replay cannot extend the absolute session. Coordinate refresh across tabs, serialize it with login/logout, and test late responses against revocation. A completed logout must invalidate the session and its access tokens on both transports. If revocation is unconfirmed, clear local state anyway and require an explicit retry.
- [ ] Load a scheduler’s record and dirty form in one tab, delay detail/history and a write response, then switch to a different account in a second tab. Repeat with the same username but a changed role or provider assignment. Compare the refreshed `username`, `role` and `providerId` with the old session. Invalidate on a new login, sign-out or ambiguous identity even when names match. Coordinate an invalidation signal without sending credentials or records. Recheck returning tabs before displaying protected data.
- [ ] On change, hide old content immediately, advance a session generation, abort requests and discard late responses even when cancellation fails. Purge patient and appointment data, summaries, filters, page tokens, selections, previews, caches, drafts, form errors and pending actions across tabs. Require a fresh authorized view. Never retry the previous principal’s request, restore a prior draft or display an old frame under a new identity. Test back navigation, suspended tabs and out-of-order responses. Restrict the one-read retry to unchanged identity and scope.
- [ ] Repeat with disabled staff, expired and revoked sessions, reassignment, permission loss during editing and missing provider assignment. Recheck active authorization server-side for REST and gRPC. A forbidden action yields 403 or `PERMISSION_DENIED` for any ID. A permitted but out-of-scope lookup is indistinguishable from absence (404 or `NOT_FOUND`). Test totals, history and preview too. Prove each successful mutation commits exactly one restricted audit record and rejected operations commit none. Document signing-key rotation.

**Verify** JVM tests with an in-process client, actual bound interceptor and real HTTP cookie jar. **Done** when all currently exposed routes fail closed and the 05 repeat is tracked. **Rollback** by withdrawing access and revoking sessions, retaining audit history. Do not restore an open listener.

### HAD-05 · REST and OpenAPI

[05a–c](docs/specs/05-http.md) · **NOT IMPLEMENTED** · Large because authorization, error mapping and response shapes must agree across transports. Requires 04. A browser receives one stable contract for existing scheduling rules.

- [ ] Reuse Web, Jackson Kotlin, auth and shared services. Add K `http/` controllers, typed request and projection DTOs, centralized exception mapping and contract tests under B. Expose [the 13 operations](docs/specs/contracts/openapi.yaml) including existing health and session routes. Provide list, summary, patient history, detail, creation, full edit, status, cancel and bodyless preview. No new schema, gateway, second service or direct browser gRPC required.
- [ ] Use string IDs, strict enum and property handling, offset-aware input, UTC output, server request IDs, 201 with matching Location, 200 for reads and edits, 204 on logout. Apply `Cache-Control: no-store` on session and appointment success and failure, including framework errors. Redact URLs and query strings in proxy and Spring access logs.
- [ ] Map invalid input to safe 400 fields, unauthenticated to 401, forbidden to 403, scoped absence to 404, overlap/stale/invalid state to distinct 409 codes and prediction outage to 503. Keep minimal DB health 503 separate. Never echo unknown keys or submitted values. Preserve internal error privacy.
- [ ] **05a.** HTTP create → Location read → edit → confirm → cancel → authenticated gRPC read. Reverse the creation direction. Compare timestamps, text, status and version. Include an ID above JavaScript's safe integer and a `%2B` offset.
- [ ] **05b–c.** Repeat 04 over HTTP, including revocation, permission before lookup, empty pages, summary and history. Exercise malformed JSON, numeric enums, unknown edit fields, nulls, slot/version/state errors, body on preview and disabled 503 while scheduling succeeds. Validate successful and failed responses and headers against OpenAPI 3.1.

**Contract review.** Contract patterns at lines 499–506 and 638–656 cannot enforce numeric bounds by themselves. The fields map at 1192–1198 needs a server allowlist. Specify precedence for malformed requests versus authorization, duplicate query keys, non-JSON input and unsupported methods. Distinguish a general DB outage from `PREDICTION_UNAVAILABLE`. Define the supported error for each before changing the contract. **Verify** JVM contract suite plus an authenticated smoke flow from a permitted Origin. **Done** when every operation and critical failure has exercised evidence. **Rollback** withdraw MVC appointment routes while retaining protected gRPC and session security.

### HAD-06 · Daily dashboard

[06a–c](docs/specs/06-dashboard.md) · **NOT IMPLEMENTED** · Large because the client must handle session recovery, accessible interaction and concurrent reads together. Requires 05. Staff need to find a visit without losing their place or seeing stale data under a new date.

- [ ] Create `frontend/` with a pinned Node version, React, TypeScript, Vite, lockfile, typed `src/api/`, `src/session/`, `src/schedule/`, unit and browser tests. Add a loopback web profile in Compose and same-origin proxy preserving Origin and Set-Cookie. Use `http://127.0.0.1:5173` for that profile. No database or new public API work. Document local seeding and browser setup.
- [ ] Implement sign-in, coordinated single refresh and one read retry, cross-tab rotation and sign-out. Use browser coordination without sharing records. On logout failure clear local data, flag unconfirmed revocation and offer retry. Prevent silent session restoration after an unconfirmed logout. Never replay writes, persist bearer tokens or put IDs into navigation URLs.
- [ ] Build clinic-zone date navigation, accessible filters, full-filter counts, paged schedule, selected detail and a separate 90-day history window anchored to clinic today. Pair list and summary by filter snapshot, retry a count mismatch once, ignore late results and clearly label same-query stale data. Clear inaccessible panels promptly. Keep manual refresh. A separate global state framework and live push have no current justification.
- [ ] **06a.** Scheduler sees 8 visits, 4 open and 33.3%. DR-A sees 4, 2 and 50.0%. Verify stable counts through paging and an explained dash for no recorded outcomes.
- [ ] **06b–c.** At history size two P-01 panel IDs are 103/101/109, or 101/109 for DR-A. Check focus return, keyboard-only flow, slow day switching, empty day versus no matches, each read failure, expired session, inaccessible ID, cross-tab logout and remote browser zone at 390 and 1440 px.

**Amendment.** Equal totals do not guarantee a common database snapshot when only a status changes. Document eventual consistency for MVP, test a concurrent same-count edit and allow refresh. Add a shared revision later only if strict agreement is required. **Verify** web commands plus at least one real Spring/PostgreSQL browser run. **Done** when roles, race recovery and accessible navigation work on both sizes. **Rollback** disable the web profile and withdraw the client without modifying stored records.

### HAD-07 · Booking and appointment workflows

[07a–e](docs/specs/07-workflows.md) · **NOT IMPLEMENTED** · Large because recovery from contention and uncertain network results matters as much as a successful save. Requires 06. This is the release gate for staff scheduling.

- [ ] Extend `frontend/src/schedule/` and the typed client. Add booking/edit forms, confirmation and cancellation dialogs, outcome controls, clinic-time conversion tests and two-tab browser cases. Reuse the 02 state table, 04 permission table and 05 DTOs. No new routes, tables or libraries by default. Evaluate timezone tooling only if the pinned runtime cannot resolve folds and gaps reliably.
- [ ] Preserve seconds, fractions, end time and the chosen instant. Show the clinic offset for repeated hours. Permit overnight visits, immutable references on edit, an editable suggested duration and separate cancellation explanation. Warn on dirty close. Keep labels, focus, Escape and action visibility consistent. Enforce decisions again on the server.
- [ ] Send the reviewed version and disable concurrent submit. Keep drafts on invalid/overlap, show fresh detail separately on stale version and require a new decision. A timeout after submission can mean success. Reconcile with a read before another attempt. After a confirmed write, retry failed reads only. Refresh counts, page, history and detail, retire stale previews and step back from an emptied page.
- [ ] **07a–b.** Run together. Book P-08/DR-A at 11:30 for 20 minutes, confirm, move to 12:00, reopen at version 3. Reject the 11:10 move overlapping 104 without consuming a version. Discard the failed draft. Cancel the still-confirmed noon visit with `expectedVersion=3`. Assert `CANCELLED` at version 4, original visit reason intact, separate cancellation explanation, 9 total and 2 cancelled. Prove slot reuse.
- [ ] **07c–e.** Reset before independent cases. Race tabs and double-click, assert one save, unchanged summary on failure and no draft overwrite. Advance both clocks to exactly 17:30Z and sign in afresh. Only an eligible actor can record the outcome for 104. DR-A's rate goes from 50.0% to 33.3%. Reject the spring 02:30 gap, offer fall 01:30 at 06:30Z or 07:30Z. Complete all actions with keyboard on both sizes and Python off.

#### Write acceptance across 02c–d, 05c and 07a–c

Use the [workflow requests](docs/specs/examples/clinic-day.json) in sequence. Only a committed write advances the version. A rejected or rolled-back command leaves saved fields, `updatedAt`, version and success audit unchanged. For transport loss, first establish whether a commit occurred.

| Step or condition | HTTP result | gRPC result | Required evidence |
|---|---|---|---|
| Book, confirm, reschedule | 201 with Location, then 200 twice | `OK` | One row, versions 1 → 2 → 3, still confirmed at noon |
| Conflicting move at version 3 | 409 `SLOT_CONFLICT` | `ALREADY_EXISTS` | A fresh read still shows noon at version 3. Preserve draft only for the same authorized user. |
| Cancel with expected version 3 | 200 | `OK` | Version 4, both reasons intact. A replacement booking is possible. |
| Stale edit, losing same-version race or replay of a successful update | 409 `STALE_VERSION` | `ABORTED` | Check version before state and overlap. Reload separately and require a new decision. |
| Fresh attempt on a terminal visit, repeat confirmation or time-locked change | 409 `INVALID_TRANSITION` | `FAILED_PRECONDITION` | No further increment. Protect cancelled, completed and no-show rows. |
| Missing, zero or invalid version or unsupported status target | 400 `INVALID_ARGUMENT` | `INVALID_ARGUMENT` | Safe field errors. No mutation. |
| Unexpected internal write failure with confirmed rollback | 500 `INTERNAL` | `INTERNAL` | No sensitive detail or partial audit. |
| Response lost after commit | No reliable HTTP response | Transport failure, possibly `DEADLINE_EXCEEDED` or `UNAVAILABLE` | Outcome unknown to caller. Re-read before retrying. Never translate this into a preview error or automatically resubmit. |
| Save acknowledged, refresh fails | Retain 2xx write result | Retain `OK` write result | Show saved version, mark reads stale, retry only reads. |

- [ ] Double-click sends one request. A second independent overlapping creation must hit the same database conflict rule. No cross-device idempotency guarantee follows from disabling a button. Test a lost response after commit, including a create without a returned ID. Search authorized results before asking the user to decide. Recheck scope on every recovery path, including an emptied last page and a role change during save.

**Verify** JVM and web groups, real core with ML off. **Done** when a staff member can complete the whole script without a service client. **Rollback** withdraw write controls and retain read-only UI and server records.

### HAD-08 · Optional simulated no-show preview

[08a–d](docs/specs/08-no-show.md) · **REQUIRES REDESIGN** · Extra Large due to two languages, multiple protocols, container startup, access and stale-response races. Requires the independently usable 07 release. The business value is a safe integration demonstration, with no clinical decision or performance claim.

- [ ] **Wire.** Update `backend/shared/protos/ml/v1/ml_service.proto` and `backend/shared/protos/appointment/v1/appointment.proto`. Recheck free tags for ML 8–9 and appointment 5–8, retain probability tags 3 and 1 with optional presence and the common risk enum. Regenerate both languages. Document migration of P's internal HTTP body and old serializers omitting zero. Prohibit absent probability from becoming zero.
- [ ] **Python.** Rework P Dockerfile, requirements, package initializers and `src/main.py`. Add one strict validator/scorer, deterministic demo and listener tests. Compile common, appointment and ML with S as include root using root build context. Import versioned modules, start internal gRPC 50051 and HTTP 8001 together and stop both cleanly. Explicitly declare direct dependencies and test tools. Avoid TensorFlow, MLflow, loaded artifacts and reporting on the demo path.
- [ ] **Spring and UI.** Update K client and appointment handler, add a shared preview use case and detail-only UI. Configure the same clinic zone and `PREDICTION_MODE` in Compose. Default disabled, require explicit demo on both sides. The browser sends no body. Ignore legacy feature overrides on appointment gRPC. Check permission, eligibility and version from storage. Release the DB, make one call with a 1.5-second deadline, verify output, then recheck scope, current time and version. No DB schema change.
- [ ] Send visit ID, UTC start, type and only `schema_version=demo-v1`, ISO weekday, local minute and type 1–5 as string map values. Recompute in Python. Return exact ID, simulated flag, provenance and a finite band-consistent probability. Spring adds scored version. Do not send patient/provider, reason or notes. Show **Simulated example** beside every value. No recommendation, list ranking or fallback.
- [ ] **08a–b.** Test the actual image via both transports with 104 → Tuesday/660/1 → 0.20 LOW, 106 → 0.40 MEDIUM and 107 → 0.70 HIGH. Verify noon and 15:00 changes, 0, 0.299, 0.30, 0.599, 0.60, 1, unknown keys, missing/nonfinite values, mismatched IDs, wrong versions and bands. Python rejects invalid requests with 422 or INVALID_ARGUMENT.
- [ ] **08c–d.** Test disabled, mixed modes, initialization failure, timeout, bad outputs, outage and retry by user. Check Python health modes and safe Spring 503. Hold a call across a reschedule, start boundary, logout, assignment change and panel switch. Return stale where applicable. Unauthorized calls never reach Python. Verify no DB connection is held, no event dependency and simultaneous bookings succeed.

**Amendment.** The second eligibility check needs a fresh clock reading after scoring. Document response precedence if logout and an edit race. Two Python transports add maintenance. Keep HTTP internal for parity only and avoid an additional public endpoint. **Verify** prediction pytest with generated stubs, JVM, web and preview profile groups. **Done** when disabled, demo and failed modes all preserve scheduling. **Rollback** switch off both modes and the profile, leave additive tags intact.

### HAD-09 · Optional prediction events

[09a–c](docs/specs/09-events.md) · **REQUIRES REDESIGN** · Large because best-effort delivery, transactional deduplication and privacy interact. Requires 08 and an approved purpose for diagnostic events. A computed prediction does not imply a displayed preview, attended visit or missed visit.

- [ ] Update P `src/main.py` and common scoring exit. Add a bounded, nonblocking reporter and worker with safe drop/retry counters. Set `PREDICTION_REPORTING=false` by default. Enqueue once after valid Python output for either transport. Generate a UUID per computation and reuse the exact timestamp and payload on retry. Allow 500 ms per delivery attempt and at most one retry on timeout, connection error or 5xx. No 4xx retry.
- [ ] Update A Dockerfile, dependencies and `src/main.py`. Add a dedicated event schema, repository, migration and tests separate from `src/models/analytics_model.py`. Only private `POST /analytics/predictions` at `analytics-service:6562` runs in this image. Avoid gRPC generation and model initialization. Require a distinct runtime bearer credential. Validate strict shape, signed positive string appointment ID, UTC time, UUID, finite score, band and demo provenance. No other identifiers or inputs.
- [ ] Use a SQLAlchemy PostgreSQL URL and least-privilege writer with per-request transactions. New event table with unique event ID and timezone-aware timestamp. Insert atomically, compare normalized payload on conflict and return 202 only after commit. No automatic corrections or joins to the existing `predictions` table. No scheduling DB writes.
- [ ] **09a.** Concurrent identical replay returns 202 with one row. Conflicting payload returns 409. Independent computations yield two rows. Test a timeout after commit and normalization at persisted timestamp precision.
- [ ] **09b–c.** Verify 401, 422, DB 503 without partial writes, disabled reporting, queue saturation with a blocked worker, bounded retries and no payload logs. Prove one event on each successful path, none on validation failure, and unchanged booking latency behavior and recorded totals with the worker blocked.

**Amendment.** Specify queue capacity, shutdown/drop behavior, retention and credential rotation. Missing credentials disable reporting safely and visibly. The guarantee is idempotent storage of received events. Process failure can lose queued events. No broker or exactly-once delivery commitment is warranted. **Verify** pytest in P and A, event profile group and authenticated replay against a disposable DB. **Done** when isolation and concurrency proofs hold. **Rollback** switch reporting off, stop worker and ingestion, preserve event and legacy tables for review.

### HAD-10 · Offline training and evaluation

[10a–c](docs/specs/10-model.md) · **REQUIRES REDESIGN** · Large because reproducibility requires point-in-time data, training discipline and a second environment. Requires 08's feature definitions, independent of 09. The result should show whether a candidate can be evaluated and reloaded consistently.

- [ ] Inspect M `src/main.py`, `src/model_service.py` and both M/P `src/models/` directories. Add one small shared `schedule-v1` schema/transform, synthetic generator, offline driver, report template, parity tests and ignore rules for datasets and bundles. Keep the live app disabled or simulated. No scheduler API, DB, registry or online model service change required.
- [ ] Accept exactly three ordered numeric features in `(N,3)` with clinic weekday, minute and appointment type. Check dtype, valid ranges, missing values and schema version. Reject legacy ten-wide bundles and post-outcome information. Reuse existing NumPy and scikit-learn for a simple candidate or adapt Keras only if justified. Separate the candidate from the deterministic `demo-v1` rule.
- [ ] Use seeded synthetic snapshots, multiple dates, repeated patients, unique appointment IDs and both classes per chronological window. Freeze features at prediction time and exclude subsequent edits, outcome fields and event-derived labels. Include only completed = 0 and no-show = 1. Require label availability before the next window, use IDs for overlap checks only and record overlap. Fit transforms on train, choose settings on validation, freeze, then evaluate test once per run.
- [ ] Store a single named, explicitly versioned local bundle with preprocessing, feature order, zone, revision, seed, environment pins, split IDs, evaluation and integrity metadata. Use one loader signature. Evaluate the saved candidate and constant training-prevalence baseline. Report split counts, dates, prevalence, Brier mean squared probability error, precision and recall at ≥0.60 and null with reasons for undefined metrics.
- [ ] **10a–c.** Two clean runs must reproduce examples, split IDs and baseline. Reject duplicates, missing inputs, impossible cutoffs and unknown labels. Compare fixed-batch predictions in P with pre-export values within `1e-5`. Missing or incompatible artifacts exit nonzero without demo fallback. Include commands, both results, limitations and no promotion.

**Amendment.** Resolve “held-out” in 10a as final test data. Validation may select settings, never fit preprocessing or inform baseline prevalence. Specify reproducibility tolerances and report versions. A pipeline can pass even if the model loses to baseline. **Verify** pytest in M and P and the future documented offline command twice, only with explicit training authorization. **Done** when independent reload, leakage tests and the comparison report are reproducible. **Rollback** reject the candidate version, retain the last verified bundle and leave live modes unchanged.

## Decisions

These are recommendations for review. Status identifies when to confirm each choice. Existing constraints refer to the [observed source](#current-state). Prefer the smallest change that meets correctness, privacy and operational needs.

| Decision and current problem | Alternatives and trade-offs | Recommendation and impact | Status |
|---|---|---|---|
| D1 · Service size. Compose couples four applications for one workflow. | Independent deployables allow scaling but multiply startup, failure and testing costs. A full rewrite discards useful Kotlin and Python boundaries. | Retain Spring as a modular scheduling core with access, validation, queries and adapters. Keep Python optional and training offline. Fewer mandatory processes, same language boundary. | Proposed for 01 |
| D2 · Service contracts. gRPC exists, browser REST is only described. | gRPC alone requires a browser bridge. Replacing it breaks consumers. Two rule engines invite divergence. | Retain internal v1 gRPC and add thin MVC REST over the same use cases. Budget for mapping and contract parity tests. | Proposed for 02–05 |
| D3 · Server ownership. Manual bootstrap and starter coexist. | Starter management reduces lifecycle code if compatible. Explicit management preserves current registration but requires lifecycle tests. | Verify auto-configuration first. Keep a single working registration, prefer explicit lifecycle around the existing handler if starter incompatibility is reproduced. Ensure interceptors attach to the listener actually used. | Verify in 01 |
| D4 · Persistence. Automatic schema changes cannot document conversions. | Hibernate update is convenient but unsafe for backfills. Flyway SQL is transparent for PostgreSQL. Liquibase adds a change model useful for multi-DB needs absent here. | Prefer reviewed versioned SQL via Boot-compatible Flyway plus schema validation. Budget for privileges, baseline rehearsal and migration locks. Retain JPA for ordinary operations. | Pending schema review in 02 |
| D5 · Conflict handling. Saves have no concurrency guard. | Application pre-checks race. Serializable retries add complexity. Range exclusions are PostgreSQL-specific but enforce integrity for every writer. | Use two partial GiST exclusions plus per-row optimistic comparison, names and safe mappings. If extensions are prohibited, require equivalent database-enforced serialization and overlap checks for every writer. Block release until races pass. | Pending DB capability in 02 |
| D6 · Staff auth. No wired security. | Server-only sessions simplify browser logout but need a separate gRPC scheme. External OIDC centralizes lifecycle but adds setup. JWT plus DB session checks costs a lookup and refresh complexity. | For the specified demo use Spring Security, short JWT, rotating cookie and current staff lookup. A simpler opaque bearer session is viable only with an approved contract change. Revisit institutional identity before broader use. | Proposed for 04 |
| D7 · Browser and gateway. No client exists. | Server-rendered pages reduce build tooling but complicate the specified typed interactions. A gateway centralizes many services at an extra operational cost. | React, TypeScript and Vite support typed forms and rapid interaction tests. One same-origin proxy to Spring is enough. Keep Node and browser test cost in 06. No gateway. | Proposed for 06 |
| D8 · Communication timing. Existing ML call blocks and events lack isolation. | Synchronous booking gives immediate authority. Synchronous reporting delays callers. Durable messaging improves delivery but requires more operations. | Synchronous DB-backed writes, manual refresh, bounded optional preview and best-effort event worker. Accept event loss explicitly. Revisit durable delivery only for a new requirement. | Proposed for 07–09 |
| D9 · Python ownership. P, A and M mix prediction and training. | One Python application is easy to start but shares failures and credentials. Maintaining three always-on serving runtimes duplicates code. | One optional scorer, an independently enabled event sink and an offline experiment. Reuse FastAPI for private tests/ingest and gRPC for the existing Spring client. Share only schema and transforms that require parity. | Proposed for 08–10 |
| D10 · Model technology. Current TensorFlow code requires unsupported inputs. | Keras offers nonlinear modeling at greater packaging and validation cost. A constant baseline and small scikit-learn candidate are easier to interpret. | Use training prevalence and regularized logistic regression with train-fitted categorical encoding and explicit time transforms. The existing scikit-learn pin suffices for planning. Defer TensorFlow/Keras to a separately justified nonlinear comparison. Justify any added complexity with held-out evidence and parity. No clinical interpretation. | Open for 10 |
| D11 · Model management. Registry logging and loading disagree. | MLflow helps multi-user tracking but adds availability, access and operational dependencies. A local manifest needs explicit version discipline. | Local immutable versioned bundle and report first. No implicit latest, registry or auto-promotion. Add registry approval and rollback only when multiple producers or deployments justify it. | Proposed for 10 |
| D12 · Observability. Console prints and raw errors lack privacy controls. | A full telemetry platform helps distributed diagnosis but expands sensitive surfaces. Local probes alone do not cover audit. | Start with health, sanitized structured events, restricted transactional audit and aggregate timing/error counters. Add exporters only after a retention and access review. | Proposed for 01/04 |
| D13 · Interoperability. Comments suggest FHIR semantics. | A FHIR-native rewrite expands identity and terminology scope. An adapter later limits coupling at the cost of explicit mappings. | Preserve stable identifiers, times, reasons and role distinctions during 02/05. An offline export against a sample profile could demonstrate mapping loss cheaply. Require a partner profile for actual exchange. | Mapping choices in 02/05, adapter deferred beyond 07 |
| D14 · Development and deployment. Compose files and ports diverge. | Host-only builds hide environment drift. Full cloud orchestration adds unnecessary service requirements. | One canonical root-context local Compose path, aligned example and optional profiles. Use disposable test resources. Cloud rollout requires a separate design and approval. | Proposed for 01, deployment deferred |
| D15 · Test isolation. The same Spring defaults can reach a developer DB and run DDL. | A shared DB is convenient but can hide dependencies and mutate unrelated state. Testcontainers needs a working container runtime. | Require per-run PostgreSQL. Prefer Testcontainers for host Gradle and a separate project for Compose smoke tests. Reject implicit fallback before initialization. | Required from 01 |
| D16 · Read consistency. The contract exposes separate list and summary operations. | A snapshot token or keyset cursor adds protocol and storage work. Index paging offers no cross-request snapshot. | Keep the existing API, pair reads and retry a mismatch once. Surface stale results and reset when context changes. Reconsider snapshots on measured need. | Proposed for 03/06 |
| D17 · Delivery checks. No in-tree CI or application suite exists. | Automating an empty build hides failures. Waiting until release delays regression detection. | Add a small CI job after 01 proves repeatable clean builds and nonempty isolated tests. Add later checks as each milestone passes. | Separate approval after 01 |

## Quality strategy

### Evidence required for every future change

Use [AGENTS.md](AGENTS.md), the [task index](docs/specs/README.md), the full acceptance text and the current checkout. Record revision, command, test name, number executed, observed result, changed paths and blockers per criterion. A missing suite, mock response or passing schema check is insufficient for a runtime gate. Preserve previous passing scenarios as new layers arrive.

| Layer | Existing support and proposed proof |
|---|---|
| Kotlin rules | Spring Boot starter-test and JUnit Platform are configured. Add parameterized state/clock, Unicode, malformed ID, enum and mapper round-trip tests. Unit tests should not require network or a live database. |
| DB and transactions | Use the [mandatory disposable PostgreSQL setup](#integration-database-checks-for-01a-and-later-milestones) with a negative isolation test. Cover legacy migration preflight and rollback, sequence, constraints, audit atomics, independent concurrent sessions with barriers and restart. An in-memory substitute cannot prove GiST behavior. |
| API and service integration | Exercise generated gRPC clients in process and over actual bound ports, including metadata, status codes, deadlines and context shutdown. Use Spring HTTP tests and real cookie requests. Verify all 13 operations against OpenAPI 3.1, content, headers and safe errors. Write through one transport and read the result through the other. |
| Authorization and abuse resistance | Test every role × action × own/other/absent visit, anonymous and revoked sessions, role changes, invalid Origins and filters. Include prediction denial, count inference, audit rollback and sentinel scans across access logs, traces and exceptions. Never use live accounts. |
| UI | No client framework or runner installed in the tree. Proposed Vitest and Testing Library cover typed state, time arithmetic and interaction. Playwright justifies a separate browser runner for cookies, multiple tabs, keyboard flow, narrow/wide layouts, same-origin proxy checks and real backend workflows. |
| Python and ML | Contributor guides suggest pytest. Pin test tooling when authorized. Validate imports, strict inputs, feature vectors, serialization, parity and error mapping. Use stubs for deadlines and a built image for actual listeners. Keep offline artifact tests separate from the demo. |
| Operational failure and load | Test DB down/up, restarts, isolated profiles, listener leaks, ML timeout, queue saturation and credential absence. On synthetic volumes inspect query plans, rows scanned, connection occupancy and p50/p95 under scheduled reads plus competing writes. Compare core latency with ML off and stalled. Establish a measured baseline before setting performance targets. |
| Regression and delivery | Gate each milestone on previous checks with adapted auth. Use a clean build without stale mirrors, validate docs and inspect diffs. Add CI later once the local commands are reliable. Keep failed checks visible and do not convert skipped tests into success. |

### Continuous integration after HAD-01

After two reproducible runs from clean inputs, propose a small pull-request check using the same pinned JDK, wrapper, disposable database and image smoke commands. Fail on missing integration test reports, skipped required cases and leaked resources. Retain only sanitized reports. Start with generation, compilation, nonempty unit and listener tests, core image startup, health and fixture checks. Extend to migration races in 02, scoped queries in 03, authorization and contract regressions in 04–05, component and browser flows in 06–07. Keep optional Python, event and offline parity suites independent of the core build. No deployment, registry credentials, real records, automated training or CI workflow was added during Phase 0.

### Shared assets and acceptance commands

[clinic-day.json](docs/specs/examples/clinic-day.json) contains ten synthetic rows, eight on the selected clinic day. Seed in a test-only loader with next ID above 110. Pin server and browser to `2030-01-15T16:00:00Z` in `America/Chicago`. Reset between independent cases, keep 07a–b together and advance both clocks for 07d. Never expose a public fixture or clock endpoint. [check_examples.py](docs/specs/check_examples.py) recalculates example expectations. It makes no application calls. [openapi.yaml](docs/specs/contracts/openapi.yaml) defines the proposed wire behavior. Compare actual responses and request rejection against it, including cross-field constraints that cannot be proved from YAML.

### Historical validation

**Cloud results from 27 December** · `python3 docs/specs/check_examples.py` passed. Python 3.12.14, PyYAML 6.0.3 and jsonschema 4.26.0 parsed the files, resolved 184 local references across 11 paths and 13 unique operations, checked 22 component schemas and validated 31 inline and fixture instances with Draft 2020-12 and format checking. This does not constitute full OpenAPI conformance certification. Compose v2.40.3 read each pinned remote YAML from stdin using `docker compose -p had-doc-review -f - config --quiet` and `config --services` with isolated dummy inputs. Both parsed with an obsolete-version warning. Main selected five services, example three. Neither validated build contexts, startup nor runtime health.

Pandoc parsed all 14 Markdown files, including seven Mermaid code blocks. The local link and fragment check covered both authored files and the original package. All 15 extracted files matched the ZIP byte for byte. Source citations were checked against the pinned tree and source line counts. No application source was written. A Git no-index comparison against an empty file found no whitespace errors in the two new documents. These checks describe the Cloud copy. The local checks follow.

### Local validation

| Check on 28 December 2026 | Result and limits |
|---|---|
| Checkout | Ran `pwd`, `uname -s`, `git rev-parse --show-toplevel`, `git rev-parse HEAD`, `git log -5 --oneline`, `git branch -a` and private origin and upstream checks. Darwin, expected root, `main` and exact reviewed SHA verified. |
| Installation | Inspected all 17 regular archive entries before extracting. Compared every destination and rechecked final bytes against the ZIP. Both root documents were reconciled. The 15 files under `docs/specs/` match exactly. |
| Specifications | All ten HAD rows link to their specs and all 37 original acceptance IDs remain in the tracker as unrun. The extra test cases in this plan supplement them. |
| Synthetic example | Reviewed the checker, then ran `python3 docs/specs/check_examples.py` with Python 3.13.11. Passed pages, totals, history windows, booking arithmetic, simulated preview inputs and DST. |
| Contract and fixture | Python JSON and PyYAML 6.0.3 parsed the inputs with duplicate-key checks. All 184 local references resolve across 11 paths and 13 unique operations. jsonschema 4.26.0 checked 22 Draft 2020-12 schemas and validated 23 fixture objects plus 9 inline examples including the nested zone example. Offset-aware timestamps were checked. This is structural validation only. |
| Documentation | All 245 local links across 24 project Markdown files resolved, including 30 heading fragments and 116 source line ranges. Seven diagrams passed local Mermaid syntax parsing in Node (five flowcharts, two sequences). No visual rendering check. Reviewed for credentials, private paths and sensitive data. Fixture identifiers are synthetic. |
| Working tree | Compared `git status --short --branch --untracked-files=all`, `git diff --stat` and `git diff --cached --stat` before and after. Exactly 17 expected untracked paths, no tracked diff or staged files. The archive and temporary validation files are outside Git. |

No project build, application test, live OpenAPI exchange, migration, service start or model run was part of this validation. Application acceptance remains open.

### Future verification commands

**Future commands only** for an authorized checkout. Run at root unless otherwise indicated, with a unique Compose project name, private synthetic-only environment file and unused local ports. Confirm no inherited production settings, named shared volumes or live credentials. Do not run all groups indiscriminately. Start with the smallest relevant failing check. Set `COMPOSE_PROJECT_NAME` to a new test-only name and select only the intended environment and Compose files. Reject pre-existing resources. No command here authorizes a later phase.

**Stack · 01 onward.** Verify the root-context image build before creating host outputs. Use a fresh test workspace with no user artifacts. Inspect service list and bindings, run the future smoke test for outage, recovery and same-volume recreation. The HTTP probe alone covers only the healthy path.

```bash
docker compose config --quiet
docker compose config --services
for profile in prediction analytics model; do docker compose --profile "$profile" config --quiet || exit 1; done
docker compose build appointment-service
docker compose up -d --build --wait
docker compose ps
curl -fsS http://127.0.0.1:8080/health
```

**JVM · 01–08.** Use a verified isolated build environment without pre-existing outputs. The first command checks generation and compilation. The next must run the milestone's actual tests with disposable DB settings. Record missing dependencies before any version change.

```bash
./gradlew :backend:core:appointment-service:generateProto :backend:core:appointment-service:compileKotlin
./gradlew :backend:core:appointment-service:test :backend:core:appointment-service:bootJar
./gradlew :backend:core:appointment-service:dependencyInsight --dependency grpc-core --configuration runtimeClasspath
```

**Web · 06–08.** After the UI and scripts exist, install the documented browser runtime and run against the actual authorized stack. Repeat 07 with only web, Spring and PostgreSQL running.

```bash
docker compose --profile web up -d --build --wait
(cd frontend && npm ci && npm run test:unit && npm run build && npm run test:e2e)
```

**Python and optional profiles · 08–10.** Run `python -m pytest` in each applicable service directory using separate prepared environments and generated stubs where required. For 08 run P and the first profile command after verifying disabled mode separately. For 09 run P and A and the second command with a private credential. For 10 run M and P offline. A trustworthy one-command experiment does not exist. Define its entry point and execute twice only in an approved training task.

```bash
PREDICTION_MODE=demo docker compose --profile web --profile prediction up -d --build --wait
PREDICTION_MODE=demo PREDICTION_REPORTING=true docker compose --profile prediction --profile analytics up -d --build --wait
```

Re-run the fixture check after relevant changes. Preserve original examples during review. For approved specification changes, explain the conflict, add a failing case, revise the contract and update affected examples and clients in agreement. Retain prior cases for backward-compatibility testing.

## Risk register

Likelihood is a qualitative judgment if the current design were relied upon. It is independent of any unobserved deployment. Review the highest-impact risks first.

| Risk | Severity | Likelihood | Impact | Mitigation | Related Milestone |
|---|---|---|---|---|---|
| Tests inherit localhost and automatic DDL | Critical | High without overrides | Tests could alter unrelated data during startup | Verify provisioned target before connection, prohibit defaults and test negative setup | 01 onward |
| Ignored artifacts or config mask clean-checkout failures | High | High | Wildcard selects both JARs or tests depend on untracked settings | Build from root in stages, verify tracked resources and repeat from clean inputs | 01 |
| Unscoped RPCs or proxy/SQL logs expose sensitive records | Critical | High if reachable | Unauthorized disclosure or changes | Synthetic-only isolated work, minimal projections, least privilege, dual policy and redaction tests | 01, 03–05 |
| Concurrent bookings, stale writes or invalid status changes | Critical | High under contention | Conflicting visits, loss of updates or outcome integrity | Exclusions, atomic versions, permitted transitions and barrier tests | 02, 07 |
| Legacy timestamps or ordinal conversion misinterpreted | Critical | Unknown | Irreversible schedule corruption | Inspect schema and source zone, preflight, protected backup and rehearsal | 02 |
| Clean deployment cannot find the image inputs or correct ports | High | High | Developers cannot start the scheduler | Rebuild from root, verify probes and profile isolation before host build | 01 |
| Starter/generator/runtime mismatch or resource leak | High | Medium | Build, bind or restart failure | Resolve graph, close channels and verify actual listener twice | 01, 08 |
| Offsets lost, duration inflated, cancellation text discarded | High | High | Wrong visit time, reason or state | Instant mapping and detail round-trip tests on both transports | 02, 05, 07 |
| Paging and summary use different filters or snapshots | High | High | Missing visits or misleading rates | Shared scope and SQL predicates, stable sort, explicit refresh consistency | 03, 06 |
| Required versions or auth break legacy clients | High | High for old writers | All existing edits fail or unprotected fallbacks appear | Inventory clients and coordinate regeneration, test old callers and fail closed | 02, 04, 08 |
| Refresh replay, role change or stale tabs bypass intended scope | High | Medium | Revocation delay or residual displays | Atomic rotation, current staff lookup and multi-tab purge tests | 04–07 |
| Lost HTTP response triggers duplicate write | High | Medium | Conflicting or repeated mutations | No automatic replay, block pending submission and reconcile server state | 05, 07 |
| Scorer outage or phantom confidence affects care | Critical | Medium if enabled | Blocked booking or false clinical reliance | Disable by default, isolate failures, reject bogus scores and label simulations | 01, 08 |
| Misidentified, duplicated or lost prediction event | High | High with existing hook | Data linkage and unreliable analytics | New minimal schema, bounded queue, UUID replay, counters and separate permissions | 09 |
| Feature drift, repeated patients or label leakage inflate results | High | High without controls | Invalid promotion or unfair use | Time cutoffs, train-only transforms, baseline, parity and governance | 10 |
| No regression automation and duplicated source | Medium | High | False green builds and inconsistent fixes | Check test counts and source paths, require repeatable gates before CI | All |

## Open questions

### Blocking decisions

| Decision point | Recommended default | Consequence |
|---|---|---|
| May implementation continue? | HAD-01 is ready for independent review. | Obtain explicit approval before any Git publication or HAD-02 work. |
| If legacy rows exist, what source zone and migration authority apply? | Inspect metadata first, obtain an authoritative source zone and approval for any destructive work. Stop on ambiguity. Use separate disposable databases until resolved. | Blocks conversion of affected records, not clean-database planning. Assuming the demo zone risks changing historical instants. |
| Are there consumers that cannot upgrade with new version and bearer requirements? | Check local and external consumers before 02/04. Coordinate one cutover for a closed demo. Introduce a compatibility version only for confirmed independent clients. | Blocks a breaking rollout, not the initial stack check. Maintaining two contracts increases testing effort. |

### Non-blocking decisions

| Choice | Proposed default and trade-off |
|---|---|
| Clinic and references | Retain a configurable America/Chicago clinic, opaque case-sensitive references and synthetic staff. Less setup, no proof of master patient identity or provider availability. |
| Access model | Accept the proposed three-role matrix and 15-minute/eight-hour limits for demo review. Confirm the scheduler/outcome split before 04. Simpler sessions would change the proposed contract. |
| UI data consistency | Accept explicit refresh, paired fetch and a visible stale state for MVP. Shared revisions add API and storage work if exact snapshots are needed. |
| Preview and event purpose | Stop at 07 by default. Approve 08 only for an integration demo and 09 only if diagnostics justify storing linkable events. Default reporting off with loss counters. |
| Offline candidate | Start with a small statistical classifier and prevalence baseline. Use Keras only for an explicit comparison. Simpler models reduce packaging and explanation cost. |

### Future considerations

| Question | Recommended default and trade-off |
|---|---|
| Which jurisdiction, data custodian, retention period and production controls apply? | Allow only synthetic local demonstrations pending professional review. This postpones real-data testing while avoiding unsupported compliance assumptions. |
| Is an offline interoperability demonstration useful after 07? | Choose a sample release and profile only if approved. Obtain a named EHR partner, implementation guide and identity authority before any live exchange. |
| What deployment target, service levels, recovery objectives and model oversight are appropriate? | Measure the local baseline and agree on owners and budgets before adding cloud components, drift alerts, automation or guaranteed event delivery. |

## Progress

**Last verified state · 28 December 2026.** Local, unstaged work on `feature/had-01-local-infrastructure` based on `9a3669a45163402478d3db3b27d3f3a39286b3e7`. [Phase 0 evidence](#local-validation) covers documentation and source review only. [Original HAD-01 verification](#had-01-verification) and [review remediation](#had-01-review-remediation) cover the application. The status column in the [traceability matrix](#traceability) describes source maturity. The table below tracks execution. A blocked check is neither a pass nor evidence of a failed test.

| Milestone | Completed evidence | Remaining work and acceptance state | Blocker or next step |
|---|---|---|---|
| Phase 0 · Complete | Verified local baseline, reviewed source, installed 17 files, reconciled architecture and engineering guidance, validated documentation and Git scope | No remaining Phase 0 technical tasks | HAD-01 authorized separately |
| HAD-01 · Complete locally | Two original five-test runs, then two clean remediation runs with 16 mandatory JVM cases each, real PostgreSQL 15, both listeners and reflection | 01a, 01b, 01c passed. Python profiles validated as configuration only | Independent regression review before authorized Git work or HAD-02 |
| HAD-02 · Pending | Write and mapper defects traced, proposed tags checked locally | 02a, 02b, 02c, 02d, 02e unrun. Migration, transitions and races | 01 and legacy preflight |
| HAD-03 · Pending | Example pages, rates, histories and DST calculations pass | 03a, 03b, 03c, 03d unrun in app. Real queries and projection tests | 02 |
| HAD-04 · Pending | Role and transport coverage reviewed | 04a, 04b, 04c, 04d unrun. Identity, audit, revocation and scope | 03, repeat HTTP in 05 |
| HAD-05 · Pending | YAML, schemas, references and representative fixture objects checked | 05a, 05b, 05c unrun. Implement adapter and prove parity | 04 |
| HAD-06 · Pending | Synthetic expected counts and windows checked | 06a, 06b, 06c unrun. Web client and browser flows | 05 |
| HAD-07 · Pending | Example booking and overlap arithmetic checked | 07a, 07b, 07c, 07d, 07e unrun. Staff workflow and MVP gate | 06 |
| HAD-08 · Optional | Proto gaps and synthetic preview examples reviewed | 08a, 08b, 08c, 08d unrun. Modes, listeners, validation and resilience | 07 and opt-in |
| HAD-09 · Optional | Reporter and ingestion mismatch traced | 09a, 09b, 09c unrun. Worker, schema, replay and failure isolation | 08 and event purpose |
| HAD-10 · Optional | Shapes, loading and evaluation gaps traced | 10a, 10b, 10c unrun. Offline experiment, parity and report | 08 and explicit training scope |

**Resume here.** Independently review all modified and untracked files against the Phase 0 commit and the [remediation evidence](#had-01-review-remediation). Await separate approval for Git operations and HAD-02. Keep recording evidence by acceptance ID and preserve historical results.

### HAD-01 verification

**28 December 2026 · Original implementation, before remediation.** Verified the Darwin arm64 checkout and private origin. After `git fetch origin`, `main`, `origin/main` and the initial clean worktree matched `9a3669a45163402478d3db3b27d3f3a39286b3e7`. Switched with `git switch -c feature/had-01-local-infrastructure`. JDK 17.0.15, Gradle 8.14, Docker Engine 29.7.2 on Linux arm64, Compose plugin v5.3.1 with wait support. Port 8080 was free. An unrelated service already owned host 5432 and was left running. No developer database, model, ignored JAR or generated mirror supplied verification data.

**Reproduced baseline.** Both Compose files parsed with obsolete version warnings, selecting five and three services. In an isolated Git archive, the first no-cache appointment build failed with a missing module Dockerfile. The actual Dockerfile expected a host JAR and the developer module had both executable and plain JARs. The separate wrapper run succeeded at generation, Kotlin, Java and bootJar, with `test NO-SOURCE`. No baseline runtime failure or duplicate bind was established. No legacy application was started. Port drift, required Python startup edges, eager channel construction and automatic updates against a default database were found in source.

**Decisions and compatibility.** Kept the existing Boot, Kotlin, JDK, wrapper, protobuf inputs, protoc 3.24.0 and gRPC Java generator 1.58.0. Boot 3.2's import selector uses import candidates. The resolved net.devh 2.14.0.RELEASE starter registered via legacy spring.factories and the service used manual registration. Removed that starter, made its existing grpc-services 1.51.0 reflection dependency explicit and declared javax.annotation-api 1.3.2 directly as compile-only for generated Java. The original executable also contained that JAR transitively. Core resolves to 1.59.0 and PostgreSQL JDBC to 42.6.0. Spring now owns the single server and its bounded Jakarta shutdown. No client channel is initialized. The dormant adapter accepts a caller-owned stub. RPC signatures and scheduling semantics are unchanged. Failure descriptions omit identifiers and raw exceptions. Preview returns UNAVAILABLE even for missing IDs.

The root-context image builds `appointment-service.jar` and runs it as UID 10001 with a Java 17 JRE and curl. Compose binds only loopback HTTP and uses an SQL readiness probe with the restricted application login. A separate bootstrap password is required. The [first-start script](backend/docker/appointment-service/init.sql) creates only the existing entity shape on empty PostgreSQL volumes. Normal Spring startup validates it. This is neither a migration nor a conversion of legacy records. A new project is required for a new demo. The [example](docker-compose.example.yml) includes the canonical Compose file. The three Python profiles are independent configuration targets. No Python service, model registry or external scoring dependency is needed.

| ID | Command or test | Observed result |
|---|---|---|
| 01a · Pass | In two clean source copies after the image build, ran `./gradlew --version`, then module `generateProto`, `compileKotlin`, `clean test bootJar` and `dependencyInsight --dependency grpc-core --configuration runtimeClasspath`. See [exact commands](README.md#verify-a-change). | Both clean runs executed 5 tests with 5 passes, 0 failures, 0 errors and 0 skips in JUnit XML. The executable manifest names Boot JarLauncher and AppointmentServiceApplicationKt. Generated AppointmentServiceGrpc is packaged. |
| 01a · Pass | [ListenerIntegrationTest](backend/core/appointment-service/src/test/kotlin/com/healthcare/appointment/ListenerIntegrationTest.kt) · `listenersServeAndRebindWithoutOutboundRequests` | PostgreSQL 15 on a fresh tmpfs. Real HTTP UP, absent positive ID NOT_FOUND, successful synthetic create and get, disabled prediction UNAVAILABLE. Two Spring contexts on the same dynamically assigned ports, two closed pools, terminated gRPC servers and channels, both ports rebound. No ML bean, managed scoring channel or connections to the configured prediction, analytics or registry trap. No credential or record markers in captured output. |
| 01a · Pass | [DatabaseIsolationTest](backend/core/appointment-service/src/test/kotlin/com/healthcare/appointment/DatabaseIsolationTest.kt) · `missingDockerFailsBeforeApplicationStartup`, `missingDatasourceFailsBeforeRefresh`, `redirectedDatasourceFailsBeforeRefresh`, `missingContainerProofFailsBeforeRefresh` | The missing CLI case blocked provisioning. The remaining cases called the initializer directly on an unrefreshed context. A further unfiltered test run with synthetic invalid inherited URL, Hikari, credential and DDL settings passed without those markers in XML. An isolated image with networking disabled and no settings failed before pool startup. |
| 01b · Pass | Two runs of `bash scripts/smoke.sh --no-cache` in separate copies, with fresh project names, networks, credentials and volumes. The script runs `config --quiet`, `config --services`, `build --no-cache appointment-service`, `up -d --build --wait` and `ps`. | Each file passed all eight profile combinations. Only db and appointment-service ran. Non-root runtime, private 5432 and 9090, only 127.0.0.1:8080 published. Both containers healthy. Host and container probes succeeded. In-network HTTP/2 calls returned gRPC 5 and 14. Observed 200 UP → 503 DOWN → 200 UP with identical application ID and start time. A failed readiness probe kept Spring waiting on recreation. |
| 01c · Pass | Smoke SQL insert and reload, exact body checks, log and health history scans, listener traffic assertion | Generated synthetic ID 1 in each project, retrieved it after both containers changed on the same volume. No configured passwords, application role, JDBC URL or record marker appeared in the checked logs or probes. The controlled TCP trap covers application endpoints, not a host-wide packet capture. |
| Additional · Pass | Docker context export, documented startup and direct `curl -fsS http://127.0.0.1:8080/health`, `python3 docs/specs/check_examples.py` | A snapshot containing host build output exported exactly 24 allowed files, with the wrapper as the only JAR. A third fresh project using the README commands returned UP and shut down cleanly. No test containers or project networks remained. Port 8080 was free. Three new Compose volumes retained. All synthetic example checks passed. |

**Isolation and failure follow-up.** The original [test helper](backend/core/appointment-service/src/test/kotlin/com/healthcare/appointment/DisposablePostgres.kt) used the local Docker CLI in place of an additional Java container library. It pinned the local socket, randomized credentials, discovered the loopback mapping and rechecked the running ID, label, memory-backed data directory and exact settings before refresh. Hibernate created the JVM test schema with a privileged disposable login. Compose used the bootstrap SQL and restricted application login. Integration tests cannot be served from Gradle's cache. The first test trial passed the four negative cases but failed during teardown because it compared Docker stop output to a bare ID. Docker had removed the container and the old flag emitted a deprecation message. The fix checks command success and polls for actual removal. Both clean suites then passed. A separate host probe during recreation initially had no connection. Readiness polling and a subsequent direct probe after Compose wait succeeded.

**Scope of the original evidence.** The five-case results were inspected manually. At that point there was no enforced coverage gate. Shutdown and subsequent port reuse were separate assertions in one listener test. The first smoke run used Docker stop’s deprecated `--time` spelling and the second used `-t`. Both used a fixed synthetic marker. The original verification left three Compose volumes, four application image tags (including a build trial) and private settings. Keep those resources separate from subsequent runs.

**Limits and rollback.** No original spec amendments or appointment rule changes. Python images, authentication, appointment REST, migrations, race protection and legacy time or status conversions were outside scope. The demo still has unauthenticated private RPCs and reflection. Keep it isolated with synthetic data. Gradle reports deprecations for a future major version. Image tags and upstream package repositories can change. Recheck these during maintenance. Stop only the verified project with `down --timeout 30`, retain credentials and volumes, and reverse the reviewed changes as a unit. Do not restore automatic schema updates against existing data. Before HAD-02, obtain approval, resolve legacy source zones and enum evidence, identify incompatible callers and plan reversible migration rehearsal.

### HAD-01 review remediation

**28 December 2026 · Separate local verification.** The reviewed baseline contained 12 modified and 7 untracked files, with no staged changes. The remediation amended nine of those files and added five test files or resources. The other ten files, original spec assets and Phase 0 commit remain unchanged. The first review approved the implementation with recommendations. Independent regression review is pending.

- **R001, R013.** Six appointment handlers now record one parameterized diagnostic for an unexpected exception. Two tests check the operation, exception class, valid SQLState or safe fallback and exact generic client error. A standalone MVC test forces a connection failure and checks the complete 503 body. The real outage check remains in [smoke](scripts/smoke.sh).
- **R002, R003.** Boot binds the real application YAML in a database-free regression test. The [test-only hooks](backend/core/appointment-service/src/test/resources/META-INF/spring.factories) filter inherited configuration before config loading and validate ownership and effective persistence settings during context refresh before database beans initialize. Negative startup cases use a mock connection trap. An unconfigured Boot test, missing URL, invalid ownership, redirected primary, pool or JPA settings and automatic DDL are rejected. IDE tests need the same test resources. See [the shared pattern](README.md#adding-a-database-integration-test).
- **R005.** The earlier executable paired grpc-services 1.51.0 with grpc-core 1.59.0 despite the former’s exact 1.51.0 core request. Runtime dependency reports and the new executable agree on 1.59.0 for both. The direct javax.annotation-api 1.3.2 declaration is compile-only. The same artifact ships at runtime through grpc-kotlin-stub 1.4.0. The generated Java client and real server reflection work together.
- **R006–R008.** Each listener case uses a fresh, labeled PostgreSQL 15 tmpfs container initialized with the canonical SQL. The application receives only the restricted role. The new case checks the effective user and privileges, Hibernate validation, reflection discovery, create, generated ID, read, cancel and persisted ordinal. Four cleanup tests cover primary and suppressed failures, standalone cleanup errors, incomplete launches, non-running states and ownership mismatches. Abrupt termination can leave resources. See [safe diagnosis](README.md#troubleshooting-and-rollback).
- **R004, R012, R016, R017.** The smoke test keeps the same image through recreation and checks both containers changed on the same volume. Reload requires the generated ID and a per-run 128-bit random marker. Final cleanup checks the project, service and image ID before dropping the exact temporary tag. It verifies tag absence and removes its private settings on normal exit. The README separates reusable developer settings from smoke settings and documents interrupted first-start recovery in a new project.

**R009 · Coverage gate.** Run `./gradlew :backend:core:appointment-service:verifyHad01`. The task requires an actual test invocation and fresh passing JUnit XML for each named case in the [module build](backend/core/appointment-service/build.gradle.kts). A disposable copy passed all 16, allowed a targeted controller test, then rejected a filtered suite, an excluded test task with prior evidence, a clean `test NO-SOURCE`, a renamed required method, a disabled case, a forced assertion failure and a missing or backdated listener report. Separate configuration-only runs rejected an injected localhost fallback and `ddl-auto: update` without attempting a connection. The restored copy passed again.

**Repeatability and acceptance.** The two remediation snapshots (`first` and `second` under the ignored local evidence directory `build/had01-remediation.3sLoPMSW`) include all authored changes and untracked test resources. Both started without host build output. Their executable inputs, tests and scripts match the working tree. Only documentation differs. The earlier evidence stays separate.

| Gate | Result in both remediation snapshots |
|---|---|
| 01a | Passed. After the no-cache smoke run, JDK 17 and Gradle 8.14 generated protobufs, compiled Kotlin and completed a clean test and executable JAR build. The standalone gate reran all 16 cases with inherited synthetic datasource, profile, configuration and DDL overrides. Each of the four XML sets contained seven isolation, four cleanup, two real listener, two diagnostics and one health test, with zero failures, errors or skips. Closure and port rebinding remain separate checks within one test. |
| 01b | Passed. Both Compose files and eight profile combinations each, only two default services, non-root JVM, private PostgreSQL and gRPC, loopback HTTP, delayed readiness, exact 200 → 503 → 200 with the same application ID and start time. Private RPC checks returned NOT_FOUND and UNAVAILABLE. |
| 01c | Passed. IDs and random markers survived recreation. Health bodies and scanned logs contained no tested sensitive markers. The configured outbound trap received no connection. No Python image or registry was required. |
| Additional | Passed. Both temporary application tags and settings directories were absent after exit. The four prior containers, six networks and 13 image entries matched the baseline. All seven earlier volumes remained and only two new smoke volumes were retained. No JVM test containers remained and port 8080 was released. Synthetic examples passed and all 15 spec assets match HEAD. |

**Verification notes.** A shell expansion in the initial host command produced an invalid Gradle task name. Explicit module paths fixed the invocation. The first empty-test fixture cleared previous results without displaying the literal task label. A clean fixture then reported `test NO-SOURCE` and the gate rejected both. These checks used separate copies and required no change to production behavior.

**Deferred by design.** R010 and R011 belong to HAD-02. Reassess the three-second JDBC socket timeout for migration connections and include future migration resources in the image allowlist and build. R014 defers dependency caching and digest pinning to CI or optimization work. R015 retains the dormant ML adapter until HAD-08. No later milestone or Git publication is authorized.
