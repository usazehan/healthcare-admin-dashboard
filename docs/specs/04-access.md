# HAD-04 · Sign staff in and enforce scope on both transports

**Requires** HAD-03. **Change surface** — appointment module dependencies, security configuration, migrations, service authorization and `config/GrpcServerConfig.kt`. Implement the auth paths in the [browser contract](contracts/openapi.yaml).

## Proposed permissions for the demo

| Capability | Admin | Scheduler | Provider |
| --- | --- | --- | --- |
| Day, totals, detail, past visits, optional preview | Clinic | Clinic | Assigned visits only |
| Book, edit, confirm, cancel | Yes | Yes | No |
| Mark completed or no-show | Yes | No | Assigned visits only |

A provider’s scope is the `providerId` on the server-side staff record. Permit clinic-wide staff to filter by provider. For providers, intersect every query with that scope, including counts and history. A conflicting filter yields no rows. For an authenticated caller, check role capability before looking up a specific visit. A forbidden action always yields `PERMISSION_DENIED` (403), regardless of whether an ID exists. For a permitted action, look up the ID inside the caller’s scope. Missing and out-of-scope rows both yield `NOT_FOUND` (404).

Apply that lookup to `PredictNoShow` using only `appointment_id`. Ignore legacy caller-supplied features. Require a future scheduled or confirmed visit, otherwise return `FAILED_PRECONDITION`. Until HAD-08, return `UNAVAILABLE` for an eligible request without contacting Python.

## Implementation

- Create a local-only seed command for synthetic admin, scheduler and provider accounts. Use runtime-supplied passwords, a standard Spring Security password encoder and unique usernames. Seed the fixture provider as `DR-A`. Repeated seeding must not create duplicate accounts. Do not commit credentials or enable registration. No default access for unknown roles.
- Login returns an access JWT, UTC `expiresAt`, role, username, `providerId` (null for non-providers) and clinic zone. Cap its lifetime at the earlier of 15 minutes or session expiry. Use Spring Security verification with configured issuer, audience, signature, expiry and active session ID. Require runtime signing configuration. On each request resolve the current active staff record and scope. Deny disabled accounts and providers missing an assignment.
- The browser keeps access tokens in memory. Use a rotating opaque refresh token in an HttpOnly, SameSite=Strict cookie named `refresh_token` scoped to `/api/v1/auth`. Require Secure outside isolated loopback development. Store only a digest with session ID, staff ID and an absolute 8-hour expiry. Require an exact match to the configured browser Origin for login, refresh and logout, including the port. Reject absent, null or foreign origins with 403 before changing a session. Rotate atomically without extending the absolute expiry. A missing, consumed or expired token returns 401. A successful logout immediately revokes access on both transports and expires the cookie using the same path.
- Authenticate all appointment REST routes and gRPC methods, including history and prediction. Apply the policy to the HTTP appointment routes when HAD-05 adds them. Use bearer metadata on gRPC. Route both through the same authorization checks. Expose only minimal health and auth entry points without a bearer token. Disable public reflection and avoid publishing internal services.
- Record successful appointment mutations transactionally with actor ID, visit ID, action, timestamp, version and request ID. Keep free text, identifiers from patient records, score inputs and credentials out of ordinary logs, access logs, traces and errors. Use a restricted audit table for the minimum references above. Turn off SQL parameter logging.

## Acceptance

- [ ] **04a** Correct credentials issue the expected role. Wrong username and wrong password return the same generic 401. Test invalid issuer and audience, access and absolute expiry, disabled accounts, cookie flags and cross-origin attempts. Race two refreshes with the same token and expect one success. Verify logout invalidates an unexpired JWT on gRPC here and on the appointment HTTP routes in HAD-05.
- [ ] **04b** Run the permission table against gRPC and, in HAD-05, HTTP. Missing authentication yields `UNAUTHENTICATED`. `DR-A` sees 4 of the fixture’s 8 visits, never sees `105` and cannot infer its existence through totals, history or prediction.
- [ ] **04c** An assigned provider can complete an eligible visit but cannot book. A scheduler cannot record an outcome. An admin can do both. Verify a rejected operation writes no change and creates no success audit record.
- [ ] **04d** Send sentinel text in notes, auth headers and malformed input. Assert it is absent from captured logs and error bodies. Check exactly one audit entry for each committed mutation.

Run `./gradlew :backend:core:appointment-service:test`. Include an in-process gRPC client with and without bearer metadata and a real HTTP cookie round trip.
