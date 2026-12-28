# HAD-01 · Start scheduling from a clean checkout

**Outcome** — A developer can run the database and appointment service without installing an ML stack, finding a model or building a JAR by hand.

**Read first** — `settings.gradle.kts`, `backend/core/appointment-service/build.gradle.kts`, `backend/docker/appointment-service/Dockerfile`, `docker-compose.yml`, `docker-compose.example.yml`, `.env.example`, `src/main/resources/application.yml` within the module and Kotlin `config/GrpcServerConfig.kt`.

## Work

1. Run the Gradle build and Compose build separately. Record actual failures before changing dependencies. Keep Java 17, the committed wrapper and existing shared proto source root. Verify generated Java/gRPC imports resolve. Check the manual `GrpcServerConfig` alongside the server starter and the shutdown hook. Ensure one owner starts and stops each listener and closes any client channel.
2. Use repository-root build context and the existing Dockerfile path. A build stage produces the module’s executable `bootJar`. Copy that single artifact into the runtime stage. Exclude local credentials, data, build outputs, tracked `bin/` copies and model files from the context. Retain the Gradle wrapper JAR.
3. Default Compose starts `db` and `appointment-service`. Remove required startup dependencies on Python. Give the Python services separate optional profiles named `prediction`, `analytics` and `model`. Remove the required dependencies from prediction and analytics to model-service. Validate their Compose configuration in isolation. Building the Python images is outside this task. Disable the existing scoring RPC with `UNAVAILABLE` and no network calls. Supply a local test environment example with matching database variables, update the stale Compose example and document one start command.
4. Keep PostgreSQL internal on 5432. Bind Spring HTTP to 8080 in Compose, published only at `127.0.0.1:8080`. Use appointment gRPC 9090 internally. Configure prediction as `prediction-service:50051` for later use. Publish no other ports. Set the listener ports explicitly and use the Compose hostname `db`, replacing the example’s `postgres` hostname.
5. Use a PostgreSQL health check, wait for it before starting Spring and configure a Spring container health check that works inside its runtime image. Add `GET /health` on Spring. Return `200 {"status":"UP"}` when the scheduler can reach its DB and `503 {"status":"DOWN"}` when it cannot. Avoid exposing settings or exception details. ML availability never changes this check.

## Acceptance

- [ ] **01a** A clean build generates usable stubs and an executable JAR. A Spring integration test starts the server with a disposable PostgreSQL database and asserts both listeners respond. Call `GetAppointment` for an absent positive ID on the actual gRPC port and expect `NOT_FOUND`. Close and restart the context to detect leaked listeners.
- [ ] **01b** Default Compose starts only the two core services without pre-existing output directories. An HTTP probe succeeds. Stopping the test database causes 503, then recovery restores 200 without rebuilding.
- [ ] **01c** Insert a synthetic row into the disposable DB, recreate the core containers with the same volume and read back its ID. No secret or connection string appears in health responses. No requests go to a model registry.

## Verify

Use a fresh checkout, a unique Compose project name, free loopback port 8080 and a private `.env` with disposable values. Use Compose v2 with `--wait`. The image build must also work before running host Gradle. Add a repeatable local smoke check for the outage, recovery and restart cases in 01b–c.

```bash
docker compose config --quiet
for profile in prediction analytics model; do docker compose --profile "$profile" config --quiet || exit 1; done
docker compose up -d --build --wait
docker compose ps
curl -fsS http://127.0.0.1:8080/health
./gradlew :backend:core:appointment-service:clean :backend:core:appointment-service:test :backend:core:appointment-service:bootJar
```

Leave scheduling semantics, authentication, UI and scoring implementation to later tasks. This intermediate build is for isolated development only.
