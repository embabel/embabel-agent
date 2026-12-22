#!/usr/bin/env python3
"""Validate a language experiment JSONL file and print a Markdown comparison."""

import argparse
from collections import defaultdict
from decimal import Decimal
import json
from pathlib import Path
import runpy
from statistics import median


PILOT = runpy.run_path(str(Path(__file__).with_name("summarize-pilot.py")))
PROVIDER = "openai-luna"
MODEL = PILOT["MODELS"][PROVIDER]
ROUTES = ("JavaScript", "TypeScript", "Lisp", "Tools")
PROFILES = {"historical": ROUTES, "js-lisp": ("JavaScript", "Lisp", "Tools")}
SCENARIOS = ("clean", "invalid-minimum")


def check_counts(record, required, nullable=()):
    for key in (*required, *nullable):
        if key in nullable and key in record and record[key] is None:
            continue
        value = record.get(key)
        if type(value) is not int or value < 0:
            raise ValueError(f"invalid or missing {key}")


def validate(row, profile):
    if not isinstance(row, dict) or row.get("model") != MODEL:
        raise ValueError(f"expected a {MODEL} trial")
    if row.get("route") not in PROFILES[profile] or row.get("scenario") not in SCENARIOS:
        raise ValueError("invalid route or scenario")
    check_counts(row, ("round", "rejected", "reads", "elapsedMs", "checkMs"))
    if not row["round"]:
        raise ValueError("round must start at 1")
    for key in ("injected", "feedback", "passed"):
        if type(row.get(key)) is not bool:
            raise ValueError(f"invalid or missing {key}")
    if row["injected"] and row["scenario"] == "clean":
        raise ValueError("unexpected fault in clean trial")
    if not isinstance(row.get("turns"), list) or not row["turns"]:
        raise ValueError("expected one or more model turns")
    if profile == "js-lisp":
        if "firstDiagnostic" not in row or "originalCheck" not in row or type(row.get("retry")) is not bool:
            raise ValueError("missing diagnostic or retry evidence for js-lisp")
        if not isinstance(row.get("checks"), list):
            raise ValueError("missing draft checks")
        if row["route"] == "Tools":
            check_counts(row, ("sqlRequests",), ("sqlRetryTurn",))
    elif "firstDiagnostic" in row:
        raise ValueError("use --profile js-lisp for call-check trials")
    for turn in row["turns"]:
        if not isinstance(turn, dict):
            raise ValueError("invalid model turn")
        if profile == "js-lisp" and not row["passed"]:
            # Preserve a failed provider request. Missing usage makes the group estimate unavailable.
            check_counts(turn, ("elapsedMs",), ("status", "input", "cached", "output", "reasoning", "written"))
        else:
            check_counts(turn, ("status", "input", "cached", "output", "elapsedMs"), ("reasoning", "written"))
            if turn["status"] != 200:
                raise ValueError("expected a successful HTTP response")
        if turn["input"] is not None and (turn["cached"] or 0) + (turn["written"] or 0) > turn["input"]:
            raise ValueError("cache counts exceed input")
        if turn["reasoning"] is not None and turn["output"] is not None and turn["reasoning"] > turn["output"]:
            raise ValueError("reasoning exceeds output")


def read_trials(lines, rounds=None, profile="historical"):
    groups = defaultdict(list)
    seen = set()
    for number, line in enumerate(lines, 1):
        if not line.strip():
            continue
        try:
            row = json.loads(line)
            validate(row, profile)
            arm = (row["scenario"], row["route"], row["round"])
            if arm in seen:
                raise ValueError("duplicate scenario, route and round")
            if rounds is not None and row["round"] > rounds:
                raise ValueError("round exceeds requested count")
            seen.add(arm)
            groups[arm[:2]].append(row)
        except ValueError as exc:
            raise ValueError(f"line {number}: {exc}") from None
    if not seen:
        raise ValueError("no trials")
    expected = len(SCENARIOS) * len(PROFILES[profile]) * (rounds or max(arm[2] for arm in seen))
    missing = expected - len(seen)
    if rounds is not None and missing:
        raise ValueError(f"incomplete experiment, missing {missing} trials")
    return groups, missing


def as_pilot_turn(turn):
    # Pilot accounting takes uncached input. The experiment reports inclusive prompt tokens.
    written = turn["written"]
    uncached = None
    if None not in (turn["input"], turn["cached"], written):
        uncached = turn["input"] - turn["cached"] - written
    return {
        "httpStatus": turn["status"], "elapsedMs": turn["elapsedMs"],
        "usage": {
            "input_tokens": uncached, "output_tokens": turn["output"],
            "cache_read_input_tokens": turn["cached"], "cache_creation_input_tokens": written,
        },
    }


def summarize(rows):
    turns = [turn for row in rows for turn in row["turns"]]
    # Delegate tariff and missing-counter policy to the matched pilot.
    usage = PILOT["summarize"]([{
        "modelTurns": [as_pilot_turn(turn) for turn in turns],
        "outcome": "measured", "elapsedMs": None,
        "attemptedServiceCalls": [], "completedServiceCalls": [],
    }], PROVIDER)
    n = len(rows)
    tokens, cost = usage["total_tokens"], usage["list_price_usd"]

    def mean_counter(key):
        values = [turn[key] for turn in turns]
        return "unavailable" if None in values else f"{sum(values) / n:,.1f}"

    return [
        n, *(sum(row[key] for row in rows) for key in ("injected", "passed", "rejected", "feedback")),
        len(turns), sum(row["reads"] for row in rows),
        *(median(row[key] for row in rows) for key in ("elapsedMs", "checkMs")),
        *(mean_counter(key) for key in ("input", "cached", "output")),
        f'{tokens / n:,.1f}' if tokens is not None else "unavailable",
        f'${Decimal(cost) / n:.8f}' if cost is not None else "unavailable",
    ]


def retry_on_turn_two(row, profile):
    if not (row["injected"] and row["feedback"] and row.get("retry") and row["rejected"] and len(row["turns"]) >= 2):
        return False
    route = row["route"]
    if profile == "historical":
        return route == "Tools" or row["originalCheck"] == "TypeChecked"
    if route == "Tools":
        return row["firstDiagnostic"] == "minimum_type" and row["sqlRequests"] >= 2 and row["sqlRetryTurn"] == 2
    expected = "CallsChecked" if route == "JavaScript" else "TypeChecked"
    return (row["originalCheck"] == expected and row["firstDiagnostic"] == "string_for_integer"
            and len(row["checks"]) >= 2 and row["checks"][0] == "rejected")


def markdown(groups, missing, profile="historical"):
    routes = PROFILES[profile]
    lines = [
        f"Model `{MODEL}`. Counts include failures and repairs. Times are medians in ms. "
        "Tokens and estimated list USD are means per trial. Cached input and reasoning output are already included.",
        "",
        "| Scenario | Route | Trials | Injected | Passed | Rejects | Feedback | Turns | Reads | Wall | Check | "
        "In | Cached | Out | Tokens | USD |",
        "| --- | --- |" + " ---: |" * 14,
    ]
    if missing:
        lines[0:0] = [f"**Incomplete comparison** ({missing} missing trial{'s' if missing != 1 else ''} through the last observed round).", ""]
    for scenario in SCENARIOS:
        for route in routes:
            rows = groups.get((scenario, route))
            if rows:
                cells = (scenario, route, *summarize(rows))
                lines.append("| " + " | ".join(map(str, cells)) + " |")
    unknown = sum(turn["written"] is None for rows in groups.values() for row in rows for turn in row["turns"])
    if unknown:
        lines.extend(["", f"Cache writes unreported on {unknown} model turn{'s' if unknown != 1 else ''}. "
                      "The pilot withholds total tokens and cost for affected groups."])
    # Keep recovery separate from business correctness and from unmodified drafts that already failed.
    fault_rows = [r for (scenario, _), rows in groups.items() if scenario == "invalid-minimum" for r in rows]
    if fault_rows and all("originalCheck" in row for row in fault_rows):
        note = ("Injected trials with feedback and a retry. Typed drafts had to pass before mutation."
                if profile == "historical" else
                "Turn two follows an injected minimum type rejection. Code required a passing original draft "
                "and a second check. Tools required an SQL retry on turn two. Failed tasks still count.")
        lines += ["", note, "", "| Route | Trials | Correct tasks | Mean turn two tokens |",
                  "| --- | ---: | ---: | ---: |"]
        for route in routes:
            eligible = [r for r in fault_rows if r["route"] == route and retry_on_turn_two(r, profile)]
            if not eligible:
                if profile == "js-lisp":
                    lines.append(f"| {route} | 0 | 0 | unavailable |")
                continue
            second = [r["turns"][1] for r in eligible]
            mean = "unavailable"
            if all(t["input"] is not None and t["output"] is not None for t in second):
                mean = f'{sum(t["input"] + t["output"] for t in second) / len(second):,.1f}'
            lines.append(f"| {route} | {len(eligible)} | {sum(r['passed'] for r in eligible)} | {mean} |")
    return "\n".join(lines)


def timing_table(lines, profile="historical"):
    routes = [route for route in PROFILES[profile] if route != "Tools"]
    label = "check" if profile == "js-lisp" else "prepare"
    metric_name = label + "Ns"
    samples = defaultdict(dict)
    for line in lines:
        row = json.loads(line)
        if not isinstance(row, dict):
            raise ValueError("invalid timing sample")
        route = row.get("route")
        check_counts(row, ("sample", metric_name, "invalidNs", "executionNs", "reads"))
        if route not in [r.upper() for r in routes] or row["sample"] in samples[route] or row["reads"] != 1:
            raise ValueError("invalid timing route, sample or read count")
        samples[route][row["sample"]] = row
    table = [f"| Route | First {label} | {label.title()} | Reject | Execute |", "| --- | ---: | ---: | ---: | ---: |"]
    for route in routes:
        rows = samples[route.upper()]
        if set(rows) != set(range(7)):
            raise ValueError("expected samples 0 through 6 for " + route)
        values = [rows[0][metric_name]]
        for metric in (metric_name, "invalidNs", "executionNs"):
            values.append(median(rows[i][metric] for i in range(1, 7)))
        table.append("| " + route + " | " + " | ".join(f"{v/1_000_000:.3f}" for v in values) + " |")
    return "\n".join(table)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jsonl", type=Path)
    parser.add_argument("--profile", choices=PROFILES, default="historical",
                        help="historical includes TypeScript. js-lisp compares JavaScript, Lisp and Tools")
    parser.add_argument("--rounds", type=int, help="require all routes and conditions for each round from 1 to N")
    parser.add_argument("--timings", type=Path, help="report seven fixed samples per language in ms")
    args = parser.parse_args()
    if args.rounds is not None and args.rounds < 1:
        parser.error("rounds must be positive")
    try:
        with args.jsonl.open(encoding="utf-8") as lines:
            report = markdown(*read_trials(lines, args.rounds, args.profile), profile=args.profile)
        if args.timings:
            with args.timings.open(encoding="utf-8") as lines:
                report += "\n\n" + timing_table(lines, args.profile)
        print(report)
    except (KeyError, OSError, ValueError) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
