# Repository audit

Static review of [main at 88c27294](https://github.com/usazehan/healthcare-admin-dashboard/tree/88c272942c7e53e9ef15af4cc97cc80a072c6221). This inventory describes source and configuration. It does not certify a successful build or deployment.

## Where the requirements came from

The reviewed tree contains 81 files, including ten Markdown files. Four discuss features. The other six are one `CONTRIBUTING.md` and one `CODE_OF_CONDUCT.md` in each Python service. No standalone spec, `AGENTS.md`, frontend, test suite or migration directory was present at this revision.

| Source | What to retain | What still needs proof or implementation |
| --- | --- | --- |
| [Root README](https://github.com/usazehan/healthcare-admin-dashboard/blob/88c272942c7e53e9ef15af4cc97cc80a072c6221/README.md) | Staff scheduling, access control, no-show support | Listed REST and JWT endpoints, notifications and monitoring are aspirations. The tree has no Spring REST controllers or staff authentication implementation. |
| [Prediction README](https://github.com/usazehan/healthcare-admin-dashboard/blob/88c272942c7e53e9ef15af4cc97cc80a072c6221/backend/ml/prediction-service/README.md) | Spring calls Python for scoring | Its no-show path matches the FastAPI decorator. The root README’s `/predict` differs. No clinical prediction workflow is in scope. |
| [Analytics README](https://github.com/usazehan/healthcare-admin-dashboard/blob/88c272942c7e53e9ef15af4cc97cc80a072c6221/backend/ml/analytics-service/README.md) | Track predictions separately from outcomes | The gRPC handlers return empty responses. Drift detection and automatic retraining are unverified. |
| [Model README](https://github.com/usazehan/healthcare-admin-dashboard/blob/88c272942c7e53e9ef15af4cc97cc80a072c6221/backend/ml/model-service/README.md) | Training and versioning are separate concerns | No trained model artifact or verified registry deployment is included. |

## Evidence that drives the order

| Area | Observed in source | Follow-up |
| --- | --- | --- |
| Build | `settings.gradle.kts` includes `:backend:core:appointment-service`. Compose expects a Dockerfile under that module. The actual `backend/docker/appointment-service/Dockerfile` copies a prebuilt JAR. The example Compose file points at a missing `backend/core/ml-service`. | 01 |
| Networking | Spring defaults to HTTP 8081, gRPC 9090 and ML at localhost:5000. Compose publishes 8080 and 6560 without changing Spring’s listeners, and targets prediction on 6561. Python configures gRPC 50051. | 01, 08 |
| Appointments | [Appointment proto](https://github.com/usazehan/healthcare-admin-dashboard/blob/88c272942c7e53e9ef15af4cc97cc80a072c6221/backend/shared/protos/appointment/v1/appointment.proto) declares eight RPCs. [Kotlin handlers](https://github.com/usazehan/healthcare-admin-dashboard/blob/88c272942c7e53e9ef15af4cc97cc80a072c6221/backend/core/appointment-service/src/main/kotlin/com/healthcare/appointment/grpc/AppointmentGrpcService.kt) override seven. History is missing. Update resets status, cancellation drops the explanation, and list uses the time range alone. | 02, 03 |
| Fields | `grpc/AppointmentMappers.kt` adds 30 minutes to the saved end and omits `reason`. `validation/AppointmentValidator.kt` exists but handlers skip it. The entity uses offset-free LocalDateTime and has no explicit enum mapping. The validator drops offsets too. | 02 |
| Queries | The repository uses inclusive `findByStartTimeBetween`, ordered newest first by the service. `PaginationUtils` silently resets malformed tokens to page zero. The handler always emits a next token. | 03 |
| Access | `.env.example` contains JWT placeholders. `config/GrpcServerConfig.kt` starts a server directly. It enables reflection. No authorization interceptor or browser authentication layer is wired here. | 04, 05 |
| Python builds | All three Python Dockerfiles refer to `../../shared/protos` outside their Compose build contexts. Prediction generates only the ML file and imports flat stub names despite the versioned folders. | 08, 09 |
| Scoring | [ML proto](https://github.com/usazehan/healthcare-admin-dashboard/blob/88c272942c7e53e9ef15af4cc97cc80a072c6221/backend/shared/protos/ml/v1/ml_service.proto) defines `additional_data`. Python reads `request.features`. Kotlin sends different keys than the model expects. Uvicorn imports the app without entering the gRPC startup block. | 08 |
| Reporting | `prediction-service/src/main.py` substitutes the patient ID for the appointment ID. Analytics’ Docker command starts gRPC while ingestion lives in a separate FastAPI module. The SQLAlchemy URL defaults to JDBC. The ingest model keeps one DB session for all requests. | 09 |
| Models | Prediction calls `load_model(name, version)` on import but its base class accepts only `version`. The training service’s gRPC path creates a fresh network and reads a nonexistent `appointment_data` field. Neither path proves a trained model can be served. | 08, 10 |

The FHIR annotations in protobuf comments are useful mapping hints. A tested FHIR adapter and a billing backend would each require their own design. Neither is a prerequisite for the local dashboard.
