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

**First setup only.** Generate a private project name and two unrelated passwords. This refuses to overwrite the ignored settings file. Keep it for subsequent starts of this volume. If it exists already, check ownership before using it.

```bash
(
  set +x
  set -euC
  umask 077
  project=$(openssl rand -hex 12)
  admin=$(openssl rand -hex 24)
  app=$(openssl rand -hex 24)
  printf 'COMPOSE_PROJECT_NAME=had01_%s\nPOSTGRES_PASSWORD=%s\nDB_USERNAME=demo_scheduler\nDB_PASSWORD=%s\n' \
    "$project" "$admin" "$app" > .env.had01.local
)
```

The [environment template](.env.example) lists the required values. Only `db` receives the bootstrap administrator's `POSTGRES_PASSWORD`. Spring and the DB probe use the restricted login `DB_USERNAME` and `DB_PASSWORD`. Choose a simple lowercase role name distinct from `postgres` and a separate random password. The setup saves `COMPOSE_PROJECT_NAME` to scope the network, volume and service names. Avoid printing rendered configuration or sharing Docker inspection output.

**Start after setup** with this one command. The clean environment and explicit files keep inherited profiles, overrides and datasource settings out of the demo.

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had01.local -f docker-compose.yml up -d --build --wait --wait-timeout 150
```

**Verify** two healthy services and exactly `{"status":"UP"}` on HTTP 200. A failed database probe returns HTTP 503 and `{"status":"DOWN"}`. The application pool reconnects when PostgreSQL returns.

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had01.local -f docker-compose.yml ps
curl -q --noproxy '*' --max-time 6 -fsS http://127.0.0.1:8080/health
```

**Shut down** after checking the selected project in `ps`. This removes only the selected containers and network. Keep the project settings and named volume together. Never add a volume removal flag.

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had01.local -f docker-compose.yml down --timeout 30
```

## Service boundaries

| Service | Private ports | Host access | When it runs |
|---|---|---|---|
| db | 5432 | None | Default. PostgreSQL 15 with a project-owned `postgres_data` volume |
| appointment-service | HTTP 8080, gRPC 9090 | HTTP only on 127.0.0.1:8080 | Default. Waits for a successful SQL probe under the application role |
| prediction-service | HTTP 8001, gRPC 50051 | None | Optional `prediction` configuration |
| analytics-service | HTTP 6562 | None | Optional `analytics` configuration |
| model-service | No published listener | None | Optional `model` configuration |

Docker builds the exact executable JAR with the committed Gradle wrapper and Java 17 in a separate stage. The runtime uses a Java 17 JRE, curl and a numeric non-root user. Compose sets `SERVER_ADDRESS` and `GRPC_SERVER_ADDRESS` to listen on container interfaces, and `SERVER_PORT` and `GRPC_SERVER_PORT` to the ports above. Outside Compose the listeners default to loopback. Compose supplies `SPRING_DATASOURCE_URL` for the `healthcare` database on `db`, with `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` derived from the application role. There is no fallback to a host database.

On an empty volume the PostgreSQL entrypoint runs [init.sql](backend/docker/appointment-service/init.sql) once. It creates the restricted role and appointment table, preserving ordinal enums and local timestamps. Spring validates the schema and performs no initialization. Subsequent starts reuse the volume. Changing the SQL or settings does not reinitialize the database or rotate an existing password. Never point the demo at an unrelated database.

The internal appointment RPCs remain unauthenticated, including reflection. `PredictNoShow` returns `UNAVAILABLE` immediately. `ML_SERVICE_URL` and `ML_SERVICE_PORT` reserve `prediction-service:50051` for later. The application creates no scoring channel. The optional Python images and their actual listeners remain unverified. Profiles do not enable scoring. Validate configuration only, for example with

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had01.local -f docker-compose.yml --profile prediction config --services
```

## Verify a change

Use a clean source copy. Stop the demo first to release 8080. Run the smoke test before host Gradle so there are no locally built JARs. It needs Bash, jq, nc, curl, OpenSSL and a local Unix-socket Docker context. A fresh project and private credentials are generated each time.

```bash
bash scripts/smoke.sh --no-cache
```

The [smoke test](scripts/smoke.sh) checks both Compose files and all profile combinations, builds the core, probes HTTP and private gRPC, then verifies DB outage and recovery without a Spring restart. It delays DB readiness during recreation and matches a generated ID and random record marker on the same volume. Omit `--no-cache` for a cached build.

The script creates private, single-run settings with `umask 077` in an ignored `build/had01.*` directory excluded from Docker builds. Its exit handler removes these settings, the project containers and network. It keeps the application image through recreation, then checks ownership before removing only its temporary tag and verifying the tag is gone. Smoke volumes remain and are never reused. Earlier runs' resources and the developer's reusable settings stay separate.

For JVM verification use JDK 17, the committed wrapper and local Docker. Run `verifyHad01` for the milestone. It runs the tests and checks fresh JUnit XML for each required case. Missing, filtered, skipped, failed or stale evidence fails verification.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
./gradlew --version
./gradlew :backend:core:appointment-service:generateProto :backend:core:appointment-service:compileKotlin
./gradlew :backend:core:appointment-service:verifyHad01 :backend:core:appointment-service:bootJar
./gradlew :backend:core:appointment-service:dependencyInsight --dependency grpc-core --configuration runtimeClasspath
./gradlew :backend:core:appointment-service:dependencyInsight --dependency grpc-services --configuration runtimeClasspath
```

For a targeted run use `./gradlew :backend:core:appointment-service:test --tests '*HealthControllerTest'`. Inspect `backend/core/appointment-service/build/reports/tests/test/index.html` for names and counts. Only in a disposable source copy, prepend `:backend:core:appointment-service:clean` to the verification and JAR tasks. The separate example check `python3 docs/specs/check_examples.py` requires Python 3.9+ and IANA data.

### Adding a database integration test

Use [withPostgres](backend/core/appointment-service/src/test/kotlin/com/healthcare/appointment/DisposablePostgres.kt) with the test resources on the classpath. In an IDE, work from the repository root or the appointment module. The helper starts PostgreSQL 15 on temporary memory-backed storage, mounts the same initialization SQL and injects the restricted login and discovered loopback port. The [Boot test guard](backend/core/appointment-service/src/test/kotlin/com/healthcare/appointment/TestDatabaseGuard.kt) checks ownership and effective settings before database initialization. Never supply a developer datasource or publish the Compose DB.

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
- **Interrupted first start** — PostgreSQL may have initialized its data directory before the setup SQL finished. A restart can skip the script. Check the selected project's configuration and container status privately with the commands below. Verify the original settings belong to this volume, the roles are distinct and the read-only SQL file is available. The DB probe requires a successful login and access to the appointment table. Keep raw logs and settings private. Never enable Hibernate update or rerun initialization against an existing volume.
- **Separate recovery project** — after releasing 8080 on the verified project, use the smoke command for an isolated diagnostic run. For a fresh interactive demo, repeat first setup, start, verification and shutdown using an unused `.env.had01.recovery.local` in place of `.env.had01.local` throughout. Generate a new project name and credentials. Keep both sets of settings with their corresponding volumes.
- **Interrupted tests** — abrupt termination can bypass cleanup. Identify the smoke project by its printed random name. For JVM tests, list all containers labeled `had01.run`, including stopped ones, using the last command below. Confirm the full ID, run label and that no test still owns it before considering cleanup. Preserve prior verification artifacts, volumes and settings.
- **Rollback** — shut down the verified project as above, preserve credentials and volume, then review and revert the build, image, Compose, bootstrap, Spring and test changes as a unit. Keep the old automatic-DDL application disconnected from all existing databases. No existing schema conversion is part of HAD-01.

```bash
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had01.local -f docker-compose.yml config --quiet
env -i HOME="$HOME" PATH="$PATH" docker compose --env-file .env.had01.local -f docker-compose.yml ps --all
env -i HOME="$HOME" PATH="$PATH" docker ps --all --no-trunc --filter label=had01.run --format '{{.ID}} {{.State}} {{.Label "had01.run"}}'
```

See the [specifications](docs/specs/README.md), [implementation evidence](IMPLEMENTATION_PLAN.md#progress) and [engineering guide](AGENTS.md). Licensed under the [MIT License](LICENSE).
