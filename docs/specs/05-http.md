# HAD-05 · Give the dashboard one browser API

**Requires** HAD-04. **Outcome** — A browser can schedule visits through Spring. No browser calls to Python, direct database access or second implementation of business rules.

Add Spring MVC controllers, typed DTOs, exception mapping and request tests in the appointment module. Follow [OpenAPI](contracts/openapi.yaml). Reuse the [HAD-04](04-access.md) auth routes and policy. Keep existing gRPC methods available. `/health` is outside the API prefix. Paths below are relative to `/api/v1`.

| Method and path | Request | Success |
| --- | --- | --- |
| POST `/auth/login` | username, password, same origin | 200 session and refresh cookie |
| POST `/auth/refresh` · POST `/auth/logout` | Refresh cookie, same origin | 200 rotated session or 204 logged out |
| GET `/appointments` | from, to, optional patientId, providerId, status, type, pageSize, pageToken | 200 page of compact rows |
| GET `/appointments/summary` | Same filters except paging | 200 total, five counts, noShowRate |
| GET `/appointments/{id}` | Positive decimal ID | 200 full detail |
| GET `/appointments/patient/{patientId}` | from, to, optional pageSize, pageToken | 200 page of past visits |
| POST `/appointments` | patientId, providerId, startTime, endTime, type, optional reason and notes | 201 detail and Location |
| PUT `/appointments/{id}` | startTime, endTime, type, reason, notes, expectedVersion | 200 detail |
| PUT `/appointments/{id}/status` | CONFIRMED, COMPLETED or NO_SHOW as status, expectedVersion | 200 detail |
| POST `/appointments/{id}/cancel` | cancellationReason, expectedVersion | 200 detail |
| POST `/appointments/{id}/no-show-prediction` | No body, use persisted fields | 200 preview in HAD-08, otherwise 503 for eligible visits |

**Wire rules.** Use lower camel case, unprefixed uppercase enums and timestamp strings with offsets. A compact row contains id, patientId, providerId, startTime, endTime, type, status and version. Detail adds reason, notes, cancellationReason, createdAt and updatedAt. Pages have items, totalCount, nextPageToken and hasMore. History rows contain id, startTime, providerId, type, status and noShow. Never include reason or notes in schedule rows. Reject unknown write fields, attempts to set patient, provider or status during an edit, numeric enum coercion and bodies on the preview route. Keep appointment IDs as strings throughout. Set Location to `/api/v1/appointments/{id}` on creation.

## Failures

For example, return `{"code":"SLOT_CONFLICT","message":"This time is no longer available.","requestId":"req-17"}` for an overlap. Generate a fresh request ID server-side and reuse it for audit. Every 400 includes a `fields` map keyed by known API field names with safe messages. Use `{}` when no safe field is identifiable. Never include submitted values or unknown field names. Set `Cache-Control: no-store` on all appointment and session responses, including errors.

| HTTP | gRPC | Stable HTTP code |
| --- | --- | --- |
| 400 | INVALID_ARGUMENT | INVALID_ARGUMENT |
| 401 / 403 / 404 | UNAUTHENTICATED / PERMISSION_DENIED / NOT_FOUND | Same as gRPC |
| 409 | ALREADY_EXISTS / ABORTED / FAILED_PRECONDITION | SLOT_CONFLICT / STALE_VERSION / INVALID_TRANSITION |
| 503 | UNAVAILABLE / DEADLINE_EXCEEDED | PREDICTION_UNAVAILABLE |
| 500 | INTERNAL | INTERNAL |

Use [HAD-02](02-appointments.md) for version and transition precedence. A request targeting CANCELLED through the status route is invalid (400). Reconfirming a confirmed visit at the current version is a disallowed transition (409). Reserve `PREDICTION_UNAVAILABLE` for preview failures. The separate `/health` route retains its minimal 503 body.

## Acceptance

- [ ] **05a** Log in, create a visit, fetch its Location, edit, confirm and cancel. Verify the final record through an authenticated gRPC client. Create a different visit over gRPC and read it through HTTP. The two transports agree on instants, text, state and version.
- [ ] **05b** Run the HAD-04 permission matrix over HTTP, including unauthenticated calls, forbidden actions and out-of-scope IDs. Test cookie endpoints separately and verify a revoked JWT fails immediately. Verify the fixture day and history through HTTP, including empty results. Assert status, response shape and privacy of error messages.
- [ ] **05c** Unknown fields, stale versions, overlaps and forbidden transitions map to distinct codes above. With scoring disabled, an authorized future visit yields 503 on preview while all scheduling operations still pass.

Run `./gradlew :backend:core:appointment-service:test`. Validate representative success and error bodies against the checked-in contract. Add a local smoke test using synthetic credentials supplied at runtime and an explicit allowed Origin. Include an ID above the JavaScript safe integer limit and a positive UTC offset encoded with `%2B` in a query.
