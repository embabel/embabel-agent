#!/usr/bin/env python3
"""Check language pilot ledgers with optional matched controls, counting every request.

CHECK marks a rejected draft. EXECUTION and ANSWER both passed the checker.
Only the fixture grades answers. A wrong answer must never trigger a repair.
"""
import argparse
from collections import Counter, defaultdict
from itertools import product
import json
from pathlib import Path
import runpy

PILOT = runpy.run_path(str(Path(__file__).with_name("summarize-pilot.py")))
PROVIDER = "openai-luna"
CONTROLS = {"EMBABEL", "SPRING_AI", "LANGCHAIN4J"}
CASES = {
    "sql": ("ORIGINAL", "ORDER_PENDING", "EMPTY", "QUERY_ONLY"),
    "recovery": tuple(f"{job}_{portfolio}" for job in ("RECOVERY", "REGIONAL", "CAPACITY")
                      for portfolio in ("BASE", "SHIFT")),
}


def check_raw_usage(raw, usage):
    details = raw.get("prompt_tokens_details") or {}
    prompt, output = raw.get("prompt_tokens"), raw.get("completion_tokens")
    cached, written = details.get("cached_tokens"), details.get("cache_write_tokens")
    total = raw.get("total_tokens")
    for n in (prompt, output, cached, written, total):
        if n is not None and (type(n) is not int or n < 0):
            raise ValueError("Invalid raw token count")
    # Match pilotOpenAiUsage. An unreported cache write remains unknown for pricing.
    uncached = prompt - cached - (written or 0) if None not in (prompt, cached) else None
    expected = dict(input_tokens=uncached, output_tokens=output, provider_prompt_tokens=prompt,
                    cache_read_input_tokens=cached, cache_creation_input_tokens=written)
    if any(usage.get(k) != v for k, v in expected.items()):
        raise ValueError("Raw and normalized usage disagree")
    if None not in (prompt, output, total) and total != prompt + output:
        raise ValueError("Raw total tokens disagree with prompt and completion")


def check_turn(turn):
    if turn["model"] not in (None, PILOT["MODELS"][PROVIDER]):
        raise ValueError("Model does not match the Luna price schedule")
    if turn["usage"] is None:
        turn["usage"] = {}
    usage = turn["usage"]
    for key in (*PILOT["FIELDS"], "provider_prompt_tokens"):
        n = usage.get(key)
        if n is not None and (type(n) is not int or n < 0):
            raise ValueError(f"Invalid {key}")
    if "rawUsage" in turn:
        check_raw_usage(turn["rawUsage"] or {}, usage)
    prompt = usage.get("provider_prompt_tokens")
    parts = [usage.get(k) for k in PILOT["FIELDS"] if k != "output_tokens"]
    if prompt is not None and None not in parts and sum(parts) != prompt:
        raise ValueError("Prompt tokens disagree with cache accounting")


def check_trial(row):
    turns, outcome = row["modelTurns"], row["outcome"]
    if outcome not in ("correct", "wrong", "error", "refusal"):
        raise ValueError("Unknown outcome")
    if not turns:
        raise ValueError("Missing model requests")
    for turn in turns:
        check_turn(turn)
    if row["route"] in CONTROLS:
        if len(turns) > 6 or row.get("drafts") or row.get("source") is not None or row.get("worker") is not None:
            raise ValueError("Unexpected tool loop budget, draft or worker")
        if outcome in ("correct", "wrong") and (row["report"] is None or turns[-1]["stopReason"] != "stop"):
            raise ValueError("Tool loop grade without a final report")
        return
    drafts = row["drafts"]
    # A refusal or transport error can consume the final request without yielding source.
    if not len(drafts) <= len(turns) <= min(3, len(drafts) + 1):
        raise ValueError("Expected one author request per draft and at most two repairs")
    for i, draft in enumerate(drafts):
        if not isinstance(draft["source"], str) or draft["stage"] not in ("CHECK", "EXECUTION", "ANSWER"):
            raise ValueError("Invalid draft")
        if draft["stage"] == "ANSWER" and i + 1 != len(turns):
            raise ValueError("Repair after an answer")
    answered = bool(drafts) and drafts[-1]["stage"] == "ANSWER"
    if answered != (outcome in ("correct", "wrong")):
        raise ValueError("Answer and grade disagree")
    if drafts and all(d["stage"] == "CHECK" for d in drafts) and (
            row["attemptedServiceCalls"] or row["completedServiceCalls"]):
        raise ValueError("Service dispatch without a checked draft")


def summarize(rows):
    result = PILOT["summarize"](rows, PROVIDER)
    if any(row["elapsedMs"] is None for row in rows):
        result["median_trial_ms"] = None
    if any(turn["model"] is None for row in rows for turn in row["modelTurns"]):
        result["list_price_usd"] = result["list_price_usd_per_correct"] = None
    result["final_correct"] = result["outcomes"].get("correct", 0)
    if rows[0]["route"] in CONTROLS:
        return result
    return dict(result,
                first_check_passed=sum(bool(r["drafts"]) and r["drafts"][0]["stage"] != "CHECK" for r in rows),
                first_correct=sum(len(r["drafts"]) == 1 and r["outcome"] == "correct" for r in rows),
                repairs=sum(max(0, len(r["modelTurns"]) - 1) for r in rows),
                trials_repaired=sum(len(r["modelTurns"]) > 1 for r in rows),
                draft_stages=Counter(d["stage"] for r in rows for d in r["drafts"]),
                trials_without_draft=sum(not r["drafts"] for r in rows))


def analyze(rows):
    groups = defaultdict(lambda: defaultdict(list))
    routes = set()
    for row in rows:
        suite = next((name for name, cases in CASES.items() if row["case"] in cases), None)
        if suite is None or row["route"] not in {"CODE_MODE", "LISP"} | CONTROLS:
            raise ValueError("Unexpected case or route")
        check_trial(row)
        routes.add(row["route"])
        groups[suite][row["route"]].append(row)
    if "LISP" not in routes:
        raise ValueError("Missing Lisp trials")
    if routes & CONTROLS and not CONTROLS <= routes:
        raise ValueError(f"Missing control routes {sorted(CONTROLS - routes)}")
    for suite, arms in groups.items():
        expected = Counter(product(CASES[suite], (1, 2)))
        for route in routes:
            actual = Counter((r["case"], r["repeat"]) for r in arms[route])
            if actual != expected:
                raise ValueError(f"{suite}/{route} missing {list((expected - actual).elements())}, "
                                 f"extra {list((actual - expected).elements())}")
    return {suite: {route: summarize(arm) for route, arm in arms.items()} for suite, arms in groups.items()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ledgers", nargs="+", type=Path, help="SQL and/or recovery JSONL, optionally with all three tool loops")
    args = parser.parse_args()
    rows = []
    try:
        for path in args.ledgers:
            trials = [json.loads(line) for line in path.read_text().splitlines() if line.strip()]
            if not trials:
                parser.error(f"Empty ledger {path}")
            rows.extend(trials)
        print(json.dumps(analyze(rows), indent=2))
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
