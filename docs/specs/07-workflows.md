# HAD-07 · Complete the scheduling workflow

**Requires** HAD-06. **Release milestone** — A staff member can do the day’s work in the browser without using a service client. Extend the existing schedule, detail panel and typed client. Use the [state table](02-appointments.md), [role matrix](04-access.md) and [HTTP contract](contracts/openapi.yaml).

## Interactions

1. **New appointment.** The header action opens patient ID, provider ID, type, clinic start date and time, end date and time, optional reason and notes. Default to the selected day and a 30-minute suggested duration that the user can change. Never add time to an explicit end. Trim IDs before submission. Allow an overnight end. Show the clinic zone and elapsed duration between the actual instants.
2. **Edit.** Pre-fill all editable fields from current detail. Preserve an unchanged instant including any seconds and its offset when editing text only. Keep patient and provider read-only. A move to another date offers a link to that date. Explain that confirmation is preserved.
3. **Confirm or cancel.** Confirm once. Cancellation opens a separate dialog with the slot, required explanation and explicit final action. Never overwrite the visit reason. Close or Escape leaves the record unchanged.
4. **Record an outcome.** At or after end, show eligible users “Completed” and “No-show” with confirmation. Terminal records are read-only. Render actions from the permission matrix and transition table, then enforce them again on the server.
5. **Recover.** Send `expectedVersion` from the detail the user reviewed on edit, status change and cancellation. Block a second submit while pending. Preserve input on validation or overlap errors. For a stale version, fetch fresh detail, show what changed and offer reload without silently replacing the draft’s version. Require a fresh decision before applying edits. On an ambiguous network failure, ask staff to refresh and check the record before attempting another write.
6. **Refresh.** After success, show the returned record and refresh the summary, relevant history and day. If a read then fails, state that the save succeeded and allow retry of the read only. Remove rows that no longer match and step back if the last page became empty. Announce the change. Clear any preview for a changed visit.

Use clinic-zone calendar arithmetic. Reject nonexistent local times and require an explicit choice of offset for a repeated hour. Send offset-aware timestamps. Mirror validation near the fields and focus the first error. Warn before discarding a dirty form.

## Acceptance

- [ ] **07a** With the fixture clock, use the [example create request](examples/clinic-day.json) to book `P-08` with `DR-A` for 11:30–11:50 local. The total becomes 9. Confirm it, move it to 12:00–12:20, and reopen it after refresh. Duration stays 20 minutes and status stays confirmed at version 3.
- [ ] **07b** Try to move the same visit to 11:10–11:30, overlapping `104`. Preserve the draft and show a conflict. Discard the failed draft and cancel the still-saved 12:00 visit with an explanation. Confirm version 4 and an unchanged visit reason. The day still has 9 rows, with 2 cancelled. The slot is reusable.
- [ ] **07c** Open the same future visit in two scheduler tabs before either saves. Save from one and verify the stale edit in the second cannot overwrite it. Double-clicking Save sends one request. A failed save leaves summary counts unchanged.
- [ ] **07d** Advance both clocks to `2030-01-15T17:30:00Z` and sign in afresh. A scheduler has no outcome action. As `DR-A`, mark `104` completed. The no-show rate for `DR-A` falls from 50.0% to 33.3%. Reject March 10, 2030 at 02:30. Verify November 3 at 01:30 offers both `06:30Z` and `07:30Z`.
- [ ] **07e** Run the complete workflow with Python services stopped. All primary actions work at both target viewport sizes and using the keyboard.

Run the HAD-06 frontend checks, `./gradlew :backend:core:appointment-service:test` and the browser flow against the real Spring/PostgreSQL stack. Treat 07a and 07b as one sequential test using the fixture’s `workflow` requests and expected totals. Reset fixtures before each independent scenario.
