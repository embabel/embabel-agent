#!/usr/bin/env python3
"""Check the published language trials and reproduce their table without running programs or models."""
from collections import Counter
from decimal import Decimal
import json
from pathlib import Path
import runpy
import re
from statistics import median

ROOT = Path(__file__).resolve().parents[1]
FLOWS = ROOT / "services/flows"
ORACLE = runpy.run_path(str(ROOT / "tools/check-change-pilot.py"))
GROUPS = {
    "haiku": ("claude-haiku-5-5", ("lisp", "ts"), 2),
    "sonnet": ("claude-sonnet-5-5", ("lisp", "ts"), 1),
    "compact": ("claude-haiku-5-5", ("compact",), 2),
    "luna": ("gpt-6-luna", ("lisp",), 2),
    "nor": ("gpt-6-luna", ("lisp",), 2),
}

# FollowUpFixture.verify checks customer arguments as well. The ledger retains only operation names.
ORIGINAL = [("C17", 1000, "team-violet"), ("C24", 1000, "review-27"), ("C39", 600, "review-12")]
SQL = {
    "ORIGINAL": ORIGINAL,
    "ORDER_PENDING": [ORIGINAL[1], ("C17", 750, "review-41"), ORIGINAL[2]],
    "EMPTY": [],
    "QUERY_ONLY": [(customer, score, "none") for customer, score, _ in ORIGINAL],
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def expected(case, fixtures):
    if case not in SQL:
        job, portfolio = case.split("_")
        return ORACLE["solve"](job, fixtures[portfolio]), ORACLE["CALLS"]
    rows = [dict(customer=c, score=s, route=r) for c, s, r in SQL[case]]
    calls = Counter(["salesReports.sql"])
    if case != "QUERY_ONLY":
        for _, score, route in SQL[case]:
            if score >= 900:
                calls["incidentDesk.active"] += 1
            calls["supportTeam.owner" if route == "team-violet" else "offerDesk.quote"] += 1
    return rows, calls


def check_grade(record, rows, calls, key):
    stage, report = record["stage"], record["report"]
    attempted, completed = Counter(record["attempts"]), Counter(record["completed"])
    if "status" in record:
        require(stage == "EXECUTION" and record["status"] == "TIMED_OUT", f"{key} invalid timeout")
    require(not completed - attempted, f"{key} unattempted service completion")
    if stage in ("CHECK", "EXECUTION"):
        require(report is None and (stage != "CHECK" or not attempted), f"{key} invalid failure evidence")
        return
    correct = report == {"rows": rows} and attempted == completed == calls
    require(report is not None and stage == ("CORRECT" if correct else "WRONG"), f"{key} grade mismatch")


def validate(trials):
    fixtures = json.loads((FLOWS / "recovery/fixtures.json").read_text())
    portfolios = json.loads((FLOWS / "recovery/holdout.json").read_text())
    held = {p["name"]: p for p in portfolios}
    require(len(portfolios) == len(held) == 6, "Expected six distinct holdout portfolios")
    cases = list(SQL) + [f"{j}_{p}" for j in ORACLE["JOBS"] for p in ("BASE", "SHIFT")]
    required = Counter((group, model, arm, case, repeat)
                       for group, (model, arms, count) in GROUPS.items()
                       for arm in arms for case in cases for repeat in range(1, count + 1))
    keys = [(t["group"], t["model"], t["arm"], t["case"], t["repeat"]) for t in trials]
    actual = Counter(keys)
    require(actual == required, f"Missing {required - actual}, unexpected or duplicate {actual - required}")
    systems, users = {}, {}
    for key, trial in zip(keys, trials):
        case, attempts = trial["case"], trial["attempts"]
        hashes = [trial["systemSHA256"], trial["userSHA256"]] + [a["sourceSHA256"] for a in attempts]
        require(all(re.fullmatch("[a-f0-9]{64}", h) for h in hashes), f"{key} invalid digest")
        prompt = (trial["arm"], "sql" if case in SQL else "recovery")
        require(systems.setdefault(prompt, trial["systemSHA256"]) == trial["systemSHA256"],
                f"{key} changed system prompt for {prompt}")
        require(users.setdefault(case, trial["userSHA256"]) == trial["userSHA256"], f"{key} changed user prompt")
        require(type(trial["repeat"]) is int, f"{key} invalid repeat")
        require(type(trial["elapsedMs"]) is int and trial["elapsedMs"] >= 0, f"{key} invalid elapsed time")
        require(1 <= len(attempts) <= 3 and trial["outcome"] == attempts[-1]["stage"], f"{key} attempt history")
        require(all(a["stage"] in ("CHECK", "EXECUTION") for a in attempts[:-1]), f"{key} repair after answer")
        rows, calls = expected(case, fixtures)
        for i, a in enumerate(attempts, 1):
            require(all(type(a[k]) is int and a[k] >= 0 for k in ("input", "output", "reasoning"))
                    and a["input"] > 0 and a["reasoning"] <= a["output"], f"{key} attempt {i} invalid usage")
            if "cacheRead" in a or "cacheWrite" in a:
                require(all(type(a[k]) is int and a[k] >= 0 for k in ("cacheRead", "cacheWrite"))
                        and a["cacheRead"] + a["cacheWrite"] <= a["input"], f"{key} attempt {i} cache totals")
            price = a["estimate"]
            require(price is None or (type(price) in (int, Decimal) and Decimal(price).is_finite() and price >= 0),
                    f"{key} attempt {i} invalid estimate")
            require((a["checkReason"] is not None) == (a["stage"] == "CHECK"), f"{key} check reason")
            if trial["group"] == "nor":
                require(a["reasoning"] == 0, f"{key} unexpected reasoning tokens")
            check_grade(a, rows, calls, (key, i))
        names = list(held) if case not in SQL and trial["outcome"] != "CHECK" else []
        require(Counter(h["name"] for h in trial["holdouts"]) == Counter(names), f"{key} holdout coverage")
        if any("recheck" in h for h in trial["holdouts"]):
            require(all("recheck" in h for h in trial["holdouts"]), f"{key} partial recheck")
        for h in trial["holdouts"]:
            job, fixture = case.split("_")[0], held[h["name"]]
            rows = ORACLE["solve"](job, fixture)
            require(fixture["expected"][job] == {"rows": rows}, f"{key} holdout oracle mismatch")
            check_grade(h, rows, ORACLE["CALLS"], (key, h["name"]))
            if "recheck" in h:
                check_grade(h["recheck"], rows, ORACLE["CALLS"], (key, h["name"], "recheck"))


def summarize(group, arm, trials):
    def grade(rows):
        return f"{sum(t['outcome'] == 'CORRECT' for t in rows)}/{len(rows)}"

    sql = [t for t in trials if t["case"] in SQL]
    recovery = [t for t in trials if t["case"] not in SQL]
    first = sum(t["attempts"][0]["stage"] == "CORRECT" for t in trials)
    calls = [a for t in trials for a in t["attempts"]]
    # Output already includes reasoning for both providers.
    tokens = sum(a["input"] + a["output"] for a in calls)
    reasoning = sum(a["reasoning"] for a in calls)
    prices = [a["estimate"] for a in calls]
    cost = "unavailable" if None in prices else f"${sum(prices):.6f}"
    seconds = median(t["elapsedMs"] for t in trials) / 1000
    replay = [h for t in recovery if t["outcome"] == "CORRECT" for h in t["holdouts"]]
    passed = f"{sum(h['stage'] == 'CORRECT' for h in replay)}/{len(replay)}" if replay else "n/a"
    print(f"| {group} | {arm} | {grade(sql)} | {grade(recovery)} | {first}/{len(trials)} | {grade(trials)} | "
          f"{len(calls)} | {tokens:,} | {reasoning:,} | {cost} | {seconds:.3f} | {passed} |")


def check_optional(trials):
    fixtures = json.loads((FLOWS / "recovery/fixtures.json").read_text())
    required = Counter((t["case"], t["arm"]) for t in trials if t["group"] == "sonnet")
    records = [json.loads(line, parse_float=Decimal)
               for line in (FLOWS / "languages/optional.jsonl").read_text().splitlines()]
    require(Counter((r["case"], r["arm"]) for r in records) == required, "Optional case coverage")
    for r in records:
        rows, reads = expected(r["case"], fixtures)
        require(r["model"] == GROUPS["haiku"][0], "Optional model mismatch")
        require(r["answerCorrect"] == (r["report"] == {"rows": rows}), "Optional report mismatch")
        require(r["readAudit"] and Counter(r["attempts"]) == Counter(r["completed"]) == reads,
                "Optional read audit mismatch")
        require(r["correct"] == (r["answerCorrect"] and r["readAudit"]), "Optional grade mismatch")
        # These particular traces took the direct path, with one tool call per service read.
        require(not r["errors"] and Counter(r["calls"]) == Counter({k.replace(".", "_"): n for k, n in reads.items()}),
                "Optional route is not direct")
        require(all(type(r[k]) is int and r[k] > 0 for k in ("input", "output", "turns", "elapsedMs")),
                "Invalid optional usage")
    total = sum(r["input"] + r["output"] for r in records)
    cost = sum(r["estimate"] for r in records)
    print(f"Optional: {sum(r['correct'] for r in records)}/{len(records)} correct, "
          f"{sum(len(r['calls']) for r in records)} direct reads, 0 programs, {total:,} tokens, ${cost:.6f}")


def main():
    ledger = FLOWS / "languages/matched.jsonl"
    trials = [json.loads(line, parse_float=Decimal) for line in ledger.read_text().splitlines()]
    validate(trials)
    print("| Group | Arm | SQL | Recovery | First | Final | Model calls | Tokens | Of which reasoning | "
          "Est. USD | Median s | Holdouts from correct programs |")
    print("| --- | --- |" + " ---: |" * 10)
    for group, (_, arms, _) in GROUPS.items():
        for arm in arms:
            summarize(group, arm, [t for t in trials if t["group"] == group and t["arm"] == arm])

    print()
    for group, (_, arms, _) in GROUPS.items():
        for arm in arms:
            checks = Counter(a["checkReason"] for t in trials if t["group"] == group and t["arm"] == arm
                             for a in t["attempts"] if a["stage"] == "CHECK")
            print(f"{group} {arm}: {sum(checks.values())} refused {dict(checks)}")
    replay = [h for t in trials for h in t["holdouts"]]
    rechecks = [h["recheck"] for h in replay if "recheck" in h]
    print(f"Replays: {len(replay)}, {sum(h.get('status') == 'TIMED_OUT' for h in replay)} timed out. "
          f"Separate recheck: {sum(h['stage'] == 'CORRECT' for h in rechecks)}/{len(rechecks)}")
    check_optional(trials)


if __name__ == "__main__":
    main()
