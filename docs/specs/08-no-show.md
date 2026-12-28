# HAD-08 · Show an optional, clearly labeled no-show preview

**Requires** HAD-07. **Outcome** — Staff can test the prediction connection on a future visit. An absent model, slow service or bad response leaves scheduling fully usable.

**Change surface** — Kotlin `client/MLService.kt` and appointment handlers, Protos `ml/v1/ml_service.proto` and `appointment/v1/appointment.proto`, `backend/ml/prediction-service/`, Compose and the UI detail panel.

## One scoring path

1. Default `PREDICTION_MODE` to `disabled` on Spring and Python. Only explicit `demo` on both sides enables the preview. Starting a Compose profile alone does not opt in. Remove import-time model loading and the existing automatic analytics call. The detail panel may request a preview for an authorized, future scheduled or confirmed visit only. No bulk calls on the day list. Reload the visit by ID on the server, disregard client feature overrides, and derive inputs from the stored visit. Reject ineligible visits with HTTP `INVALID_TRANSITION` or gRPC `FAILED_PRECONDITION`. Missing and inaccessible visits make zero ML calls.
2. Under the optional `prediction` profile, use a repository-root build context. Copy the shared proto tree, compile common, appointment and ML together with `backend/shared/protos` as the include root and import from the resulting versioned paths. Declare runtime dependencies. Start both the gRPC listener on 50051 and the FastAPI app on 8001 through the actual container entry point. Keep them internal. Cleanly shut down both.
3. Use `MLService.PredictNoShow` from Spring with a 1.5-second deadline and no automatic retries. The gRPC `additional_data` map contains string values for `schema_version=demo-v1`, `day_of_week` (Monday 1 to Sunday 7), `time_of_day` (local hour × 60 + minute, 0–1439 even on DST days) and `appointment_type` (proto number 1–5). Send the actual appointment ID, UTC start and matching enum type. Omit patient ID, provider ID and free text from demo scoring.
4. Keep the internal `POST /predict/no-show` endpoint for contract testing. Use the exact [fixture](examples/clinic-day.json) keys in `expected.predictionRequest104` for `appointment_id`, `start_time`, numeric `type` and `additional_data`. Return `appointment_id`, `probability`, `risk_level`, `model_version` and `simulated`. Recompute the three feature values in the configured clinic zone and reject missing, extra or inconsistent keys (422 on Python HTTP, `INVALID_ARGUMENT` on ML gRPC). Document the change from the unfinished `patient_id/features` body. Both transports call a single validator and scorer. Use `healthcare.common.v1.RiskLevel` for the proto response.
5. In explicit demo mode only, use a deterministic test double. For a valid input return 0.20 before local noon, 0.40 from noon to before 15:00, and 0.70 from 15:00 onward. These arbitrary values exercise the UI. Never apply this rule as a real risk model or as an automatic fallback. Emit `modelVersion=demo-v1` and `simulated=true`. Keep the UI label **Simulated example** beside every value.
6. Preserve the existing band boundaries. Below 0.30 is LOW, 0.30 through less than 0.60 is MEDIUM, and 0.60 through 1.00 is HIGH. Use the unrounded value. Reject missing, nonfinite or out-of-range output, inconsistent bands and mismatched IDs. Use proto3 optional scalar presence for the existing probability fields without changing tags so a missing value cannot become zero. Require exact demo provenance. Spring returns the visit version it scored.
7. Show probability, band and version in the selected detail only. Discard results for an old appointment or version. Never display fixed confidence, generated reasons or clinical advice. Do not change order, access, status or booking eligibility based on a score.

## Wire compatibility and stale results

Keep the existing RPC names. Verify new field numbers against the checkout before generation. Leave legacy confidence, factors, recommendation and patient fields unset.

| Proto message | Existing field with presence | New fields |
| --- | --- | --- |
| `healthcare.ml.v1.NoShowPrediction` | `optional double probability = 3` | `string model_version = 8`, `bool simulated = 9`. Echo `appointment_id` at its current tag 2. |
| `healthcare.appointment.v1.PredictNoShowResponse` | `optional double no_show_probability = 1` | `string appointment_id = 5`, `int64 version = 6`, `string model_version = 7`, `bool simulated = 8` |

Read a scoped snapshot before the ML call and release the DB connection. After scoring, recheck scope, version and eligibility. Return `ABORTED` / `STALE_VERSION` on a version change, without returning a score. Do not hold a transaction open while waiting for Python. In the UI, discard a response that no longer matches the open panel or its version.

## Failure behavior and acceptance

- [ ] **08a** Test both listeners in the built image. For fixture `104` send Tuesday `"2"`, `"660"` minutes and consultation `"1"`. Both transports return 0.20 LOW. `106` yields 0.40 MEDIUM and `107` yields 0.70 HIGH. Browser text and the returned simulation flag agree.
- [ ] **08b** Test 0, 0.299, 0.30, 0.599, 0.60 and 1, plus missing features, wrong keys, missing probability, NaN, infinity and mismatched identity. Invalid inputs fail validation. Invalid upstream output becomes unavailable.
- [ ] **08c** Disabled scoring, an unavailable scorer, timeout or service failure produce a sanitized Spring 503 and “Prediction unavailable” with retry. Do not substitute zero. Booking remains operational. FastAPI `GET /health` reports `disabled` or `demo` with 200 for a working listener and `unavailable` with 503 for initialization failure. No trained artifact or registry is needed.
- [ ] **08d** Pause a score, reschedule the same visit and release the response. Expect a stale-version error with no displayed score. Test logout and a change of selection while a response is pending. Tests prove an unauthorized request never reaches Python. No automatic analytics dependency.

Pass the clinic zone and prediction mode to both services in Compose. Add pinned test dependencies. Run `python -m pytest` inside `backend/ml/prediction-service` with generated stubs, the Gradle and UI suites, and `PREDICTION_MODE=demo docker compose --profile web --profile prediction up -d --build --wait`. Verify disabled and unavailable modes separately.
