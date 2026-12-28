# HAD-06 · Find a visit on the daily dashboard

**Requires** HAD-05. **User story** — As a scheduler I can see the clinic’s day, narrow it to one provider, and open a visit without losing my place. As a provider I see only my assignments.

Create `frontend/` with React, TypeScript, Vite, a lockfile, unit tests and browser tests. Use a typed client for the [Spring contract](contracts/openapi.yaml). Proxy `/api` through the UI origin locally. Add a Compose `web` profile serving the dashboard on loopback port 5173. Use `http://127.0.0.1:5173` as the configured browser origin for this profile. Preserve Origin through the proxy and forward Set-Cookie. Pin the Node version and document how to seed the three synthetic roles.

## Screen behavior

| Surface | What the user sees | Interaction |
| --- | --- | --- |
| Sign-in | Username, password, sign-in button, generic error | Submit once, then open the clinic’s current day. Restore a valid session with one refresh on reload. |
| Day header | Date, clinic zone, previous day, Today, next day, refresh, last successful refresh, signed-in role and sign out | Compute the date in the clinic zone even if the browser is elsewhere. Return to page one on a day change. |
| Overview | Total visits, open visits (scheduled + confirmed, including overdue), completed, cancelled, no-shows and no-show rate | Use the full filtered summary. Show a dash with “No recorded outcomes” for a null rate. Show percentages to one decimal place. |
| Filters | Exact patient ID, provider ID, type, status, Apply and Clear | Hide provider choice for a provider. Apply filters to rows and summary together. Apply and Clear reset pagination. Clear retains the selected day. |
| Schedule | Local start–end, patient ID, provider ID, type, status label and View | Sort as returned. Provide Previous and Next using a token stack and show the visible range and total. Keep record data and IDs out of the address bar, navigation history and logs. Redact API request paths and queries in access logs. |
| Detail panel | Visit fields, explanation of cancellation when present, and patient history | Fetch detail on demand. Request paged history newest first, from local midnight 90 days before today to tomorrow’s local midnight. The server excludes starts at or after now. Anchor this to clinic today even when browsing another day. Close restores focus, filters, scroll and page. |

Use a compact table on desktop and labeled rows stacked on narrow screens. Provide visible focus, keyboard-operable controls, labeled inputs, textual statuses and a polite live region for fetch and save results. On mobile use a full-screen detail view. Make the primary action reachable without horizontal page scrolling.

## Loading and recovery

- Fetch rows and summary for the same filter snapshot. Commit both together. Discard superseded results, including late panel and history responses. On mismatched totals, retry the pair once and then offer manual refresh. Never display a new date next to the old day’s numbers. Distinguish first load, an empty day, no matches, refresh failure and loss of access. A failed refresh may keep the previous same-query result only with a visible stale label and retry.
- When a protected read gets 401, coordinate one in-flight refresh and retry that read once. Avoid concurrent use of a rotating cookie across tabs. Never refresh recursively on an auth failure. If session recovery fails, clear local state and return to sign-in. Do not replay writes automatically. Clear data on logout or loss of scope, including cached panels and pending requests. Notify other tabs of sign-out without sending record data. If logout cannot reach the server, explain that revocation is unconfirmed and offer retry. Do not persist records or bearer tokens in browser storage.
- Make refreshing explicit. No invented chart, risk badge, patient name or hard-coded count when the API has no value.

## Acceptance

- [ ] **06a** At the [fixture clock](examples/clinic-day.json), with page size 3, a scheduler sees 8 visits, 4 open visits and 33.3% no-shows. A `DR-A` provider sees 4 visits, 2 open visits and 50.0%. Paging does not change totals. A scheduled-only filter shows a dash for the rate.
- [ ] **06b** Apply a filter, open a visit, browse its history and close it using only the keyboard. For `P-01` the full window includes `103,101,109` for a scheduler and `101,109` for `DR-A`. Use history page size 2 to exercise Next. Focus returns to the triggering row. Rapid day changes never display an older response.
- [ ] **06c** Test no results, a failed list, a failed summary, expired session, logout and a provider opening an inaccessible ID. Verify both 390 px and 1440 px viewports, including a browser in a different zone.

Add `npm run test:unit`, `npm run test:e2e` and `npm run build` under `frontend/`. Run them after `npm ci`. Document browser installation. Run `docker compose --profile web up -d --build --wait` and exercise at least one browser flow against real Spring and PostgreSQL.
