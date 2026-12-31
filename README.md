# Healthcare Admin Dashboard

Local, single-clinic scheduling demo. **Use synthetic records only.** The default stack is a Kotlin/Spring Boot appointment service and PostgreSQL 15. There is no staff authentication, appointment REST API or browser UI yet. Appointment validation, time handling, concurrency and history have known gaps. Use a private local Docker engine.

## Start on macOS

Use Docker Desktop with a local Linux engine on a Unix socket, a free loopback port 8080, curl and OpenSSL. The Docker Compose plugin must support profiles, health-based dependencies, `up --wait --wait-timeout`, JSON config output and `include` for the example file. The initial local verification used Compose v5.3.1.

Run from the Git root containing `gradlew`. Image builds need access to Docker Hub, Ubuntu package archives, Gradle and Maven repositories. The runtime needs no Python, model, dataset or cloud account.

Check the Docker context is local and port 8080 is free. Leave existing containers and listeners alone.

```bash
env -i HOME="$HOME" PATH="$PATH" docker context inspect --format '{{.Endpoints.docker.Host}}' | grep -q '^unix:///' && echo "Local Docker socket"
env -i HOME="$HOME" PATH="$PATH" docker info --format '{{.OSType}} {{.Architecture}} {{.ServerVersion}}'
docker compose version
docker compose up --help | grep -- --wait
lsof -nP -iTCP:8080 -sTCP:LISTEN
```

**First setup only.** Generate a private V1 project name, independent target ID and three unrelated passwords. Use a fresh project even if you ran the earlier demo. This refuses to overwrite the ignored settings file. Keep it for subsequent starts of this volume. If it exists already, check ownership before using it.

```bash
(
  set +x
  set -euC
  umask 077
  project=$(openssl rand -hex 12)
  target=$(openssl rand -hex 16)
  admin=$(openssl rand -hex 24)
  runtime=$(openssl rand -hex 24)
  migration=$(openssl rand -hex 24)
  {
    printf 'COMPOSE_PROJECT_NAME=had02_%s\nDB_TARGET_ID=%s\n' "$project" "$target"
    printf 'POSTGRES_PASSWORD=%s\n' "$admin"
    printf 'DB_USERNAME=demo_scheduler\nDB_PASSWORD=%s\n' "$runtime"
    printf 'MIGRATION_USERNAME=demo_migrator\nMIGRATION_PASSWORD=%s\n' "$migration"
  } > .env.had02-v1.local
)
```

The [environment template](.env.example) contains placeholders only. Keep the generated settings private and paired with this project's volume. Never share rendered Compose configuration, container inspection output or credentials. The role names must be distinct lowercase identifiers beginning with a letter. Only the database receives the bootstrap administrator password.

**Start after setup** with this one command. The clean environment and explicit files keep inherited profiles, overrides and datasource settings out of the demo.

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had02-v1.local -f docker-compose.yml up -d --build --wait --wait-timeout 150
```

**Verify** two healthy services and exactly `{"status":"UP"}` on HTTP 200. A failed database probe returns HTTP 503 and `{"status":"DOWN"}`. The application pool reconnects when PostgreSQL returns.

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had02-v1.local -f docker-compose.yml ps
curl -q --noproxy '*' --max-time 6 -fsS http://127.0.0.1:8080/health
```

**Shut down** after checking the selected project in `ps`. This removes only the selected containers and network. Keep the project settings and named volume together. Never add a volume removal flag.

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had02-v1.local -f docker-compose.yml down --timeout 30
```

## Service boundaries

| Service | Private ports | Host access | When it runs |
|---|---|---|---|
| db | 5432 | None | Default. PostgreSQL 15 with a project-owned `postgres_data_v1` volume |
| appointment-service | HTTP 8080, gRPC 9090 | HTTP only on 127.0.0.1:8080 | Default. Waits for a successful SQL probe under the application role |
| prediction-service | HTTP 8001, gRPC 50051 | None | Optional `prediction` configuration |
| analytics-service | HTTP 6562 | None | Optional `analytics` configuration |
| model-service | No published listener | None | Optional `model` configuration |

Docker builds the exact executable JAR with the committed Gradle wrapper and Java 17 in a separate stage. The runtime uses a Java 17 JRE, curl and a numeric non-root user. Compose sets `SERVER_ADDRESS` and `GRPC_SERVER_ADDRESS` to listen on container interfaces, and `SERVER_PORT` and `GRPC_SERVER_PORT` to the ports above. Outside Compose the listeners default to loopback. Compose supplies `SPRING_DATASOURCE_URL` for the `healthcare` database on `db`, with `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` derived from the application role. There is no fallback to a host database.

### V1 startup and ownership

1. Only on a **new empty** project volume, PostgreSQL runs [init.sql](backend/docker/appointment-service/init.sql). The administrator creates the two logins, restricts database and schema privileges, installs the `btree_gist` prerequisite and records the random target ID and expected roles in `bootstrap.target`. The bounded TCP readiness probe authenticates as the runtime login and executes `SELECT 1`. A healthy database can still be an invalid migration target.
2. Spring requires explicit `SPRING_FLYWAY_URL`, `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD` and `DB_TARGET_ID`. Compose maps the separate `MIGRATION_USERNAME` and `MIGRATION_PASSWORD` and pins both JDBC URLs to the same private endpoint. The application checks the packaged resource, configuration, runtime authentication, target identity, roles and schema before migration. The bootstrap-owned marker protects against accidentally selecting another volume with working credentials. It cannot protect against a hostile administrator or a clone containing the same marker.
3. Boot runs managed Flyway on a dedicated connection. The migrator owns the history table and [V1 appointments schema](backend/core/appointment-service/src/main/resources/db/migration/V1__appointments.sql) in `public`. V1 preserves local timestamps, ordinal enums, identity and the original column layout. The runtime Hikari pool gets only appointment SELECT, INSERT and UPDATE plus sequence USAGE. Startup checks V1 history, checksum, grants and schema, then Hibernate validates before either listener serves clients.
4. **Local demo tradeoff.** The Spring process holds both restricted logins. A process compromise could expose migration authority even though routine JPA and health checks use the runtime pool. The administrator stays outside Spring. Application and database diagnostics suppress driver details, failing SQL and record values. Keep this stack private and synthetic.

Flyway 9.22.3 uses a session advisory lock with `postgresql.transactional-lock=false`. This lets transactional V1 SQL and the history insert use the same transaction. The migration driver has a 2-second connection timeout, 4-second login timeout and 12-second socket timeout. PostgreSQL limits a statement to 8 seconds and a database lock wait to 3 seconds. Flyway retries the history lock three times. These are per-operation limits. The runtime socket timeout stays at 3 seconds for outage detection.

Subsequent starts validate the same project. Editing the bootstrap SQL or environment does not rotate existing credentials or reinitialize a volume. Leave earlier `postgres_data` volumes untouched. V1 remains the only packaged and active migration. The V2 rehearsal below runs solely on disposable test instances. HAD-02 acceptance 02a–02e remains pending.

The internal appointment RPCs remain unauthenticated, including reflection. `PredictNoShow` returns `UNAVAILABLE` immediately. `ML_SERVICE_URL` and `ML_SERVICE_PORT` reserve `prediction-service:50051` for later. The application creates no scoring channel. The optional Python images and their actual listeners remain unverified. Profiles do not enable scoring. Validate configuration only, for example with

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had02-v1.local -f docker-compose.yml --profile prediction config --services
```

## Verify a change

Use a clean source copy. Stop the demo first to release 8080. Run the smoke test before host Gradle so there are no locally built JARs. It needs Bash, jq, nc, curl, OpenSSL, unzip, cmp and a local Unix-socket Docker context. A fresh project and private credentials are generated each time.

```bash
bash scripts/smoke.sh --no-cache
```

The [smoke test](scripts/smoke.sh) checks both Compose files and all profile combinations, builds the core, rejects a mismatched target on a healthy disposable database and compares the V1 bytes in the running image’s JAR with source. It checks owners and history, probes HTTP and private gRPC, then verifies DB outage and recovery without a Spring restart. It delays DB readiness during recreation and matches a generated ID and random record marker on the same volume. Omit `--no-cache` for a cached build.

The script creates private, single-run settings with `umask 077` in an ignored `build/had02.*` directory excluded from Docker builds. Its exit handler removes these settings, the project containers and network. It keeps the application image through recreation, then checks ownership before removing only its temporary tag and verifying the tag is gone. Smoke volumes remain and are never reused. Earlier runs' resources and the developer's reusable settings stay separate.

For JVM verification use JDK 17, the committed wrapper and local Docker. Run both gates together. The cumulative `verifyHad02` gate requires 216 identities in fresh JUnit XML, including the original 196 (which already include all 16 HAD-01 cases) and 20 rehearsal tests. Missing, filtered, skipped, failed or stale evidence fails verification.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
./gradlew --version
./gradlew :backend:core:appointment-service:generateProto :backend:core:appointment-service:compileKotlin
./gradlew :backend:core:appointment-service:verifyHad01 :backend:core:appointment-service:verifyHad02 :backend:core:appointment-service:bootJar
./gradlew :backend:core:appointment-service:dependencyInsight --dependency flyway-core --configuration runtimeClasspath
./gradlew :backend:core:appointment-service:dependencyInsight --dependency postgresql --configuration runtimeClasspath
./gradlew :backend:core:appointment-service:dependencyInsight --dependency grpc-core --configuration runtimeClasspath
./gradlew :backend:core:appointment-service:dependencyInsight --dependency grpc-services --configuration runtimeClasspath
```

For a targeted run use `./gradlew :backend:core:appointment-service:test --tests '*HealthControllerTest'`. Inspect `backend/core/appointment-service/build/reports/tests/test/index.html` for names and counts. Only in a disposable source copy, prepend `:backend:core:appointment-service:clean` to the verification and JAR tasks. The separate example check `python3 docs/specs/check_examples.py` requires Python 3.9+ and IANA data.

### Rehearse V2 on synthetic copies only

Run the gates above in a clean copy. For focused feedback use `./gradlew :backend:core:appointment-service:test --tests 'com.healthcare.appointment.migration.*'`. No database URL, developer settings or volume is needed. The [test-only SQL and digest](backend/core/appointment-service/src/test/resources/had02-rehearsal/) are outside the startup migration path. Compare the raw SQL SHA-256 with the independently reviewed candidate manifest before any separately authorized promotion. Changed bytes require another rehearsal. Flyway's history checksum is a separate check.

1. The fixture verifies each fresh PostgreSQL 15 container, local socket, loopback port, label and temporary storage. It checks the login and target on physical connections. The migration role owns the application schema objects, the runtime role performs ordinary writes, and administration stays outside Spring and Flyway.
2. The empty path executes published V1. The populated path stops writers, locks a synthetic historyless source and records the verified schema, binary table export, identity sequence and comparison state in memory. It restores only those application objects into a separate empty peer with its own bootstrap identity and grants. The source stays unchanged.
3. Inspect the restored copy read-only before creating history. The fixture records America/Chicago for both visit columns and UTC for both audit columns. These are synthetic source facts. Never infer a missing zone from clinic or machine settings. Stop on unknown shape, history, grants, ordinals, references, text, unsafe sequence, unrepresentable or ambiguous time, gap, interval or active overlap. Obtain authoritative evidence before correcting only a working copy, then repeat the entire inspection.
4. Only this verified historyless peer may receive one explicit Flyway baseline at 1. It records a baseline with no V1 checksum. The locked pass rechecks the input and binds the four time resolutions to the current transaction. Verify all values, sequence position, grants, both exclusions and successful V2 history together. Compare a real PostgreSQL restart with a separate no-op Flyway rerun, then check generated IDs. Keep writers stopped throughout conversion and recovery.

**Private diagnostics and recovery.** Review the local test report for failure categories, affected column counts, checkpoint and SQLSTATE. Keep values, SQL, exception chains, credentials and raw server output out of reports. PostgreSQL suppresses ordinary error output and statement logging in this fixture. The privacy probe verifies a startup capture control and checks sanitized client and application errors. A missing control is inconclusive.

The repository owner must explicitly authorize recovery. This rehearsal's D8 authority covers only newly created, verified synthetic instances. After a fault, use a new connection to compare the full pre-attempt state, including the independent sequence, baseline if present, history and released locks. Retry identical bytes only after proving rollback and removing the transient fault. Independently restore the retained snapshot to another verified empty peer and repeat all checks. Stop on any unexplained difference. Never restore over a database, mix writers, silently downgrade or touch retained volumes.

Any future cutover needs separate approval and a choice between a reviewed forward repair and a rehearsed restore. Before restoring, freeze writes, preserve the failed state and inventory all writes since the snapshot. Reconcile their IDs, versions, times and outcomes against authoritative records, review conflicts and verify an approved replay on the restored copy before considering a switch. Keep old and new writers isolated until verification and sign-off.

### Adding a database integration test

Use [withPostgres](backend/core/appointment-service/src/test/kotlin/com/healthcare/appointment/DisposablePostgres.kt) with the test resources on the classpath. In an IDE, work from the repository root or the appointment module. The helper starts PostgreSQL 15 on temporary memory-backed storage, mounts the same bootstrap SQL and supplies the discovered loopback URL, target ID and separate runtime and migration logins. Only test instrumentation may use the disposable administrator outside Spring. The [Boot test guard](backend/core/appointment-service/src/test/kotlin/com/healthcare/appointment/TestDatabaseGuard.kt) checks ownership and effective settings before database initialization. Never supply a developer datasource or publish the Compose DB.

```kotlin
val settings = mapOf("server.port" to 0, "grpc.server.port" to 0)
withPostgres { database ->
    database.application(settings).run().use { context ->
        // Read the actual bound ports from the context and exercise the application.
    }
}
```

## Troubleshooting and rollback

- **Cannot connect to Docker** — start Docker Desktop, select a local Linux engine and check the CLI can reach it. Use the Compose plugin with the options above.
- **Port busy** — identify the listener. Stop only a verified project you own or wait for the port to become free.
- **Build failure** — check registry and dependency access, JDK 17 and the executable wrapper. Build from the root. Never supply a host JAR or generated source.
- **Interrupted first start** — PostgreSQL may have initialized its data directory before the setup SQL finished. A restart can skip the script. Check the selected project's configuration and container status privately with the commands below. Verify the original settings belong to this volume, the roles are distinct and the read-only SQL file is available. The probe requires only the restricted TCP login. A failed bootstrap or mismatched target requires a new project. Keep raw logs and settings private. Never enable Hibernate update or rerun initialization against an existing volume.
- **Failed migration** — check the sanitized startup category and project selection privately. After a transactional V1 failure, the empty history table may remain. Once the temporary fault is resolved, retry the same verified project with its original settings. V1 and its success record must both be present or both absent. Stop on any unexplained object, missing grant, history mismatch, failed entry or future version. Preserve the volume for review. Never baseline, clean, repair history, edit V1 or start a different writer against it.
- **Separate recovery project** — after releasing 8080 on the verified project, use the smoke command for an isolated diagnostic run. For a fresh interactive demo, repeat first setup, start, verification and shutdown using an unused `.env.had02-v1.recovery.local` in place of `.env.had02-v1.local` throughout. Generate a new project name and credentials. Keep both sets of settings with their corresponding volumes.
- **Interrupted tests** — abrupt termination can bypass cleanup. Identify the smoke project by its printed random name. For JVM tests, list all containers labeled `had01.run`, including stopped ones, using the last command below. Confirm the full ID, run label and that no test still owns it before considering cleanup. Preserve prior verification artifacts, volumes and settings.
- **Rollback** — shut down the verified project as above, preserve credentials and volume, then review and revert the build, image, Compose, bootstrap, Spring and test changes as a unit. Use a separate project for any earlier application. Never point an older writer at this volume or mount a previous database as the V1 target. No in-place downgrade is provided.

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had02-v1.local -f docker-compose.yml config --quiet
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had02-v1.local -f docker-compose.yml ps --all
env -i HOME="$HOME" PATH="$PATH" docker ps --all --no-trunc --filter label=had01.run --format '{{.ID}} {{.State}} {{.Label "had01.run"}}'
```

See the [specifications](docs/specs/README.md), [implementation evidence](IMPLEMENTATION_PLAN.md#progress) and [engineering guide](AGENTS.md). Licensed under the [MIT License](LICENSE).
