# HAD-09 · Record optional prediction events once

**Optional after HAD-08.** Diagnose scoring behavior without using it to infer attendance. Change `backend/ml/prediction-service/src/main.py`, `backend/ml/analytics-service/src/main.py`, `src/models/analytics_model.py` within analytics, and the associated containers and migrations.

## Contract

Default `PREDICTION_REPORTING` to `false`. Pass the flag to prediction in Compose. When enabled, enqueue one best-effort event after Python validates its output. This records a computed prediction even if the downstream UI later discards it. Give it a new event ID per scoring request and reuse that ID on a delivery retry. Do not report from both the transport and the scorer. Use a nonblocking bounded queue and separate worker with a 500 ms delivery timeout. Retry once on a timeout, connection failure or 5xx. Never retry a 4xx. Reuse the full original payload, including the UTC timestamp. Count dropped events without logging payloads.

Send `POST /analytics/predictions` on the private HTTP listener `analytics-service:6562`. Start only the FastAPI ingestion app for the optional `analytics` profile. Do not run the unused gRPC generation step, model initializer or training routes in that image. Send an environment-supplied service credential in the Authorization bearer header. Keep it separate from staff tokens. Allow the core stack and disabled reporter to start without it.

```json
{
  "event_id": "01d9eb9c-f731-45e9-a99f-2ba79073b198",
  "appointment_id": "104",
  "prediction_time": "2030-01-15T16:00:00Z",
  "no_show_probability": 0.2,
  "risk_level": "LOW",
  "model_version": "demo-v1",
  "simulated": true
}
```

Use the true appointment ID. Prohibit patient ID, provider ID, notes, reason and input features. Validate the exact shape, aware UTC timestamp, UUID, signed 64-bit positive decimal appointment ID, finite probability and consistent band. Require `demo-v1` and `simulated=true` in this release. Use a SQLAlchemy-compatible PostgreSQL connection, timezone-aware timestamps, a session per request and a unique event key. Create a new event table via migration and treat the existing `predictions` table as unverified history. On key conflict, compare validated payloads at the same timestamp precision, never overwrite. Do not call the current shared `self.db` session or log event contents. Do not infer corrected appointment IDs from the existing reporting bug.

## Acceptance

- [ ] **09a** Return 202 after committing a new event. Identical replay returns 202 with one stored row, including concurrent retries. Reuse of the ID with a different payload yields 409. Two distinct scores of the same appointment produce two rows.
- [ ] **09b** Reject bad credentials with 401 and malformed bodies with 422. A database outage yields 503 with no partial row. Hold the worker at a test barrier and fill the queue. A score and a booking must finish before releasing the worker. Verify the drop counter, retry limit and disabled mode.
- [ ] **09c** Exercise both scoring transports. With a healthy queue and DB, verify one event per successful Python score, no event on a Python validation or scoring failure and no sensitive values in ordinary logs. Neither event counts nor simulated scores change day totals or recorded no-show rates.

Run `python -m pytest` in each affected service, then start `PREDICTION_MODE=demo PREDICTION_REPORTING=true docker compose --profile prediction --profile analytics up -d --build --wait` with local test settings and replay the example against disposable PostgreSQL. No drift detection, notifications or automated retraining in this task.
