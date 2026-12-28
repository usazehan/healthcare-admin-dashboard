"""Check the synthetic fixture with Python 3.9+ and IANA timezone data.

This checks example calculations only. It does not exercise the API, database,
authentication, model, or UI. Use the task acceptance tests for those checks.
"""
import json
import re
from collections import Counter
from datetime import datetime, timedelta, timezone
from itertools import combinations
from pathlib import Path
from zoneinfo import ZoneInfo


TYPES = {"CONSULTATION": 1, "FOLLOW_UP": 2, "CHECK_UP": 3, "EMERGENCY": 4, "SPECIALIST": 5}
ACTIVE = {"SCHEDULED", "CONFIRMED"}


def instant(value):
    if not re.search(r"T\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)$", value):
        raise ValueError("Expected an offset-aware timestamp")
    return datetime.fromisoformat(value.replace("Z", "+00:00")).astimezone(timezone.utc)


def check(label, actual, expected):
    if actual != expected:
        raise ValueError(f"{label}: {actual!r} does not match {expected!r}")


def summary(rows):
    counts = Counter(row["status"] for row in rows)
    missed = counts["NO_SHOW"]
    outcomes = missed + counts["COMPLETED"]
    return dict(total=len(rows), scheduled=counts["SCHEDULED"],
                confirmed=counts["CONFIRMED"], completed=counts["COMPLETED"],
                cancelled=counts["CANCELLED"], noShow=missed,
                noShowRate=missed / outcomes if outcomes else None)


def overlaps(a, b):
    same_party = a["patientId"] == b["patientId"] or a["providerId"] == b["providerId"]
    return (same_party and instant(a["startTime"]) < instant(b["endTime"])
            and instant(b["startTime"]) < instant(a["endTime"]))


def check_workflow(data, visits, active, now, zone):
    # HAD-07a and 07b share one booking. The failed edit consumes no version.
    create, steps = data["createRequest"], data["workflow"]
    check("confirm", steps["confirmRequest"], dict(status="CONFIRMED", expectedVersion=1))
    check("booking references", (create["patientId"], create["providerId"]), ("P-08", "DR-A"))
    for request, local_time, conflicts in (
        (create, "11:30", []),
        (steps["editRequest"], "12:00", []),
        (steps["conflictingEditRequest"], "11:10", ["104"]),
    ):
        start = instant(request["startTime"])
        check("booking day and time", start.astimezone(zone).strftime("%Y-%m-%d %H:%M"),
              f"2030-01-15 {local_time}")
        check("future slot", start > now, True)
        check("duration", instant(request["endTime"]) - start, timedelta(minutes=20))
        slot = {**create, **request}
        check("slot conflicts", [r["id"] for r in active if overlaps(slot, r)], conflicts)
    check("conflict code", data["conflictResponse"]["code"], "SLOT_CONFLICT")
    for name, version in (("editRequest", 2), ("conflictingEditRequest", 3), ("cancelRequest", 3)):
        check(name, steps[name]["expectedVersion"], version)
    check("cancel explanation", bool(steps["cancelRequest"]["cancellationReason"].strip()), True)
    check("after cancellation", summary(visits + [{"status": "CANCELLED"}]), steps["afterCancel"])


def check_previews(expected, active, now, zone):
    by_id = {r["id"]: r for r in active if instant(r["startTime"]) > now}
    check("preview cases", [p["appointmentId"] for p in expected["previews"]], ["104", "106", "107"])
    for preview in expected["previews"]:
        r = by_id[preview["appointmentId"]]
        local = instant(r["startTime"]).astimezone(zone)
        if r["id"] == "104":
            type_id = TYPES[r["type"]]
            features = dict(schema_version="demo-v1", day_of_week=str(local.isoweekday()),
                            time_of_day=str(60 * local.hour + local.minute), appointment_type=str(type_id))
            check("internal scoring input", expected["predictionRequest104"],
                  dict(appointment_id=r["id"], start_time=r["startTime"],
                       type=type_id, additional_data=features))
        probability = 0.2 if local.hour < 12 else 0.4 if local.hour < 15 else 0.7
        band = "LOW" if probability < 0.30 else "MEDIUM" if probability < 0.60 else "HIGH"
        check("simulated preview", preview,
              dict(appointmentId=r["id"], version=r["version"], probability=probability,
                   riskLevel=band, modelVersion="demo-v1", simulated=True))


def main():
    fixture = Path(__file__).resolve().parent / "examples" / "clinic-day.json"
    data = json.loads(fixture.read_text(encoding="utf-8"))
    query, expected = data["query"], data["expected"]
    now = instant(data["clock"])
    zone = ZoneInfo(data["clinicZone"])
    start, end = instant(query["from"]), instant(query["to"])
    day = now.astimezone(zone).replace(hour=0, minute=0, second=0, microsecond=0)
    check("clinic midnights", (start, end), (day, day + timedelta(days=1)))
    rows = data["appointments"]
    check("seed IDs", sorted(int(r["id"]) for r in rows), list(range(101, 111)))
    for r in rows:
        check("canonical ID", r["id"], str(int(r["id"])))
        check("type", r["type"] in TYPES, True)
        check("status", r["status"] in ACTIVE | {"CANCELLED", "COMPLETED", "NO_SHOW"}, True)
        check("version", type(r["version"]) is int and 1 <= r["version"] < 2**53, True)
        s, e = instant(r["startTime"]), instant(r["endTime"])
        check("positive duration", s < e, True)
        updated = instant(r["updatedAt"])
        check("audit dates", instant(r["createdAt"]) <= updated <= now, True)
        check("seed cancellation reason", bool(r["cancellationReason"].strip()), r["status"] == "CANCELLED")
        if r["status"] in ("COMPLETED", "NO_SHOW"):
            check("outcome time", e <= updated, True)
        else:
            check("pre-visit update", updated < s, True)
    ordered = sorted(rows, key=lambda r: (instant(r["startTime"]), int(r["id"])))
    visits = [r for r in ordered if start <= instant(r["startTime"]) < end]
    ids = [r["id"] for r in visits]
    for label, n in (("pages", query["pageSize"]), ("pagesSize5", 5)):
        check(label, [ids[i:i+n] for i in range(0, len(ids), n)], expected[label])
    check("tied starts at size-5 boundary", visits[4]["startTime"], visits[5]["startTime"])
    provider = [r for r in visits if r["providerId"] == "DR-A"]
    scheduled = [r for r in visits if r["status"] == "SCHEDULED"]
    for name, subset in (("summary", visits), ("providerA", provider), ("scheduledOnly", scheduled)):
        check(name, summary(subset), expected[name])
    check("combined filter", [r["id"] for r in provider if r["patientId"] == "P-01"],
          expected["providerAPatient01"])
    for name, lower in (("historyPatient01", day), ("panelHistoryPatient01", day - timedelta(days=90))):
        history = [r for r in reversed(ordered) if r["patientId"] == "P-01"
                   and lower <= instant(r["startTime"]) < now]
        check(name, [r["id"] for r in history], expected[name])
        check(name + "ProviderA", [r["id"] for r in history if r["providerId"] == "DR-A"],
              expected[name + "ProviderA"])
    active = [r for r in rows if r["status"] in ACTIVE]
    check("seed conflicts", any(overlaps(a, b) for a, b in combinations(active, 2)), False)
    check_workflow(data, visits, active, now, zone)
    check_previews(expected, active, now, zone)
    for month, date, hours in [(3, 10, 23), (11, 3, 25)]:
        local = datetime(2030, month, date, tzinfo=zone)
        elapsed = (local + timedelta(days=1)).astimezone(timezone.utc) - local.astimezone(timezone.utc)
        check("DST day", elapsed, timedelta(hours=hours))
    print("PASS: fixture pages, totals, history windows, booking examples, preview inputs and DST")


if __name__ == "__main__":
    main()
