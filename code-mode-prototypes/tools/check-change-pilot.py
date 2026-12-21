#!/usr/bin/env python3
"""Independently check change-pilot grades against a frozen fixture export."""
import argparse
from collections import Counter, defaultdict
from datetime import datetime
from decimal import Decimal
from fractions import Fraction
from itertools import combinations, product
import json
import runpy
from pathlib import Path

ROUTES = ("CODE_MODE", "EMBABEL", "SPRING_AI")
JOBS = ("RECOVERY", "REGIONAL", "CAPACITY")
CALLS = Counter(("accounts.history", "care.blocked", "stock.options"))
USAGE = ("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")


def solve(job, fixture):
    blocked = set(fixture["blocked"])
    candidates = {}
    for account in fixture["spending"]:
        customer = account["customer"]
        mean = Fraction(sum(account["prior"]), 6)
        loss = mean - account["current"]
        if customer in blocked or loss * 10 <= mean * 3:
            continue
        options = [o for o in fixture["options"] if o["customer"] == customer
                   and o["units"] > 0 and o["margin"] >= 20 and o["days"] <= account["deadline"]]
        if options:
            candidates[customer] = (account["region"], loss, options)

    def best(customer):
        return min(candidates[customer][2], key=lambda o: (-o["margin"], o["sku"]))["sku"]

    def row(customer, sku):
        loss = candidates[customer][1]
        if loss.denominator != 1:
            raise ValueError("nonintegral loss")
        return {"customer": customer, "score": int(loss), "route": sku}

    if job == "RECOVERY":
        return [row(c, best(c)) for c in sorted(candidates, key=lambda c: (-candidates[c][1], c))]
    if job == "REGIONAL":
        regions = defaultdict(list)
        for customer, (region, loss, _) in candidates.items():
            regions[region].append(customer)
        rows = []
        for region in sorted(regions):
            members = regions[region]
            losses = sorted(candidates[c][1] for c in members)
            n = len(losses)
            middle = (losses[(n - 1) // 2] + losses[n // 2]) / 2
            selected = min(members, key=lambda c: (abs(candidates[c][1] - middle), c))
            rows.append(row(selected, best(selected)))
        return rows
    if job == "CAPACITY":
        choices = []
        for a, b in combinations(sorted(candidates), 2):
            if candidates[a][0] == candidates[b][0]:
                continue
            for x, y in product(candidates[a][2], candidates[b][2]):
                if x["sku"] == y["sku"]:
                    continue
                key = (-(candidates[a][1] + candidates[b][1]), -(x["margin"] + y["margin"]),
                       a, x["sku"], b, y["sku"])
                choices.append((key, [row(a, x["sku"]), row(b, y["sku"])]))
        return min(choices, key=lambda item: item[0])[1] if choices else []
    raise ValueError(f"unknown job {job}")


def check(trials, fixtures, routes=ROUTES):
    errors = []
    seen = Counter()
    pairs = defaultdict(list)
    for t in trials:
        case = t["case"]
        job, portfolio = case.split("_", 1)
        route, repeat = t["route"], t["repeat"]
        key = (case, repeat, route)
        seen[key] += 1
        expected = solve(job, fixtures[portfolio])
        attempted = Counter(t["attemptedServiceCalls"])
        completed = Counter(t["completedServiceCalls"])
        correct = t.get("report") is not None and t["report"].get("rows") == expected and attempted == CALLS and completed == CALLS
        if (t["outcome"] == "correct") != correct:
            errors.append(f"{key}: grade disagrees with oracle or calls")
        if t["outcome"] not in {"correct", "wrong", "error", "refusal"}:
            errors.append(f"{key}: unknown outcome")
        if t["outcome"] == "wrong" and t.get("report") is None:
            errors.append(f"{key}: wrong outcome without a report")
        if any(n > attempted[k] for k, n in completed.items()):
            errors.append(f"{key}: completed calls exceed attempts")
        cap = 1 if route in {"CODE_MODE", "PREFETCH"} else 6
        if not 1 <= len(t["modelTurns"]) <= cap:
            errors.append(f"{key}: invalid request count")
        for turn in t["modelTurns"]:
            if turn["model"] != "gpt-6-luna" or turn["httpStatus"] != 200:
                errors.append(f"{key}: wrong model or incomplete response")
            for field in USAGE:
                v = turn["usage"].get(field)
                if type(v) is not int or v < 0:
                    errors.append(f"{key}: invalid {field}")
            usage = turn["usage"]
            prompt = usage.get("provider_prompt_tokens")
            parts = [usage.get(field) for field in (USAGE[0], USAGE[2], USAGE[3])]
            if prompt is not None and all(type(v) is int for v in parts) and sum(parts) != prompt:
                errors.append(f"{key}: prompt usage does not equal its components")
            if prompt is not None and all(type(v) is int for v in parts[:2]) and parts[0] + parts[1] > prompt:
                errors.append(f"{key}: prompt usage smaller than known components")
        pairs[(job, portfolio, route)].append((repeat, t["outcome"] == "correct", len(t["modelTurns"])))
    expected_keys = {(f"{j}_{p}", n, r) for j in JOBS for p in fixtures for n in (1, 2) for r in routes}
    for key in sorted(expected_keys | set(seen)):
        if seen[key] != (1 if key in expected_keys else 0):
            errors.append(f"{key}: count {seen[key]}")
    return errors, pairs


def replays(directory, trials):
    cases = {case["name"]: case for case in json.loads((directory / "holdout.json").read_text())}
    if len(cases) != 6:
        raise ValueError("Expected six additional portfolios")
    drafts = [(row["case"], row["repeat"]) for row in trials if row["source"] is not None]
    for file in ("holdout-results.json", "on-time-results.json"):
        rows = json.loads((directory / file).read_text())["trials"]
        keys = Counter((r["job"] + "_" + r["origin"], r["repeat"], r["holdout"]) for r in rows)
        if keys != Counter((origin, repeat, name) for origin, repeat in drafts for name in cases):
            raise ValueError("Missing or duplicated replay")
        for row in rows:
            case, job = cases[row["holdout"]], row["job"]
            expected = {"rows": solve(job, case)}
            if expected != case["expected"][job]:
                raise ValueError("Stale holdout oracle")
            if any(Counter(row[field]) != CALLS for field in ("attemptedServiceCalls", "completedServiceCalls")):
                raise ValueError("Unexpected replay calls")
            if row["outcome"] != ("correct" if row["report"] == expected else "wrong_report"):
                raise ValueError("Incorrect replay grade")
        print(file, Counter((row["job"], row["outcome"]) for row in rows))


def development(directory):
    records = list(map(json.loads, (directory / "development.jsonl").read_text().splitlines()))
    build = json.loads((directory / "build.jsonl").read_text())
    if [r["job"] for r in records] != ["ELIGIBILITY", *JOBS, "RECOVERY", "CAPACITY"] or build["exit"]:
        raise ValueError("Unexpected coding exercise")
    source = (directory.parents[1] / "examples/scenarios/FixedRecoveryTest.kt").read_text()
    accepted = {record["job"]: record["source"].strip() for record in records}
    if not all(function in source for function in accepted.values()):
        raise ValueError("Fixed implementation differs from accepted drafts")
    usage = [r["usage"] for r in records]
    if any(u["prompt_tokens_details"][k] != 0 for u in usage for k in ("cached_tokens", "cache_write_tokens")):
        raise ValueError("Development pricing needs cache accounting")
    inputs = sum(u["prompt_tokens"] for u in usage)
    outputs = sum(u["completion_tokens"] for u in usage)
    usd = (inputs + 5 * outputs) / Decimal(10000000)
    start = datetime.fromisoformat(records[0]["startedAt"])
    elapsed = (datetime.fromisoformat(build["startedAt"]) - start).total_seconds() + build["elapsedMs"] / 1000
    def lines(text):
        return sum(bool(line.strip()) for line in text.splitlines())
    print("Fixed Kotlin lines:", lines(source[source.index("@Agent("):]),
          "including", {key: lines(text) for key, text in accepted.items()})
    print(f"Development: {inputs} input, {outputs} output, USD {usd}, {elapsed:.3f} seconds elapsed,",
          sum(r["elapsedMs"] for r in records), "ms HTTP,", build["elapsedMs"], "ms build and test")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, nargs="?",
                        default=Path(__file__).resolve().parents[1] / "services/flows/recovery")
    directory = parser.parse_args().directory
    fixtures = json.loads((directory / "fixtures.json").read_text())
    if set(fixtures) != {"BASE", "SHIFT"}:
        raise ValueError("Incomplete fixtures")
    groups = defaultdict(list)
    for filename, routes in (("live.jsonl", ROUTES), ("prefetch.jsonl", ("PREFETCH",))):
        trials = list(map(json.loads, (directory / filename).read_text().splitlines()))
        errors, pairs = check(trials, fixtures, routes)
        if errors:
            raise SystemExit("\n".join(errors))
        for key, values in sorted(pairs.items()):
            print(f"{'/'.join(key)}: {sorted(values)}")
        for row in trials:
            groups[row["route"]].append(row)
    pilot = runpy.run_path(str(Path(__file__).with_name("summarize-pilot.py")))
    print(pilot["markdown"](groups, "openai-luna"))
    for route, trials in groups.items():
        summary = pilot["summarize"](trials, "openai-luna")
        print(route, summary["outcomes"], summary["total_tokens"], "tokens, USD",
              summary["list_price_usd"], "USD per correct", summary["list_price_usd_per_correct"])
    replays(directory, groups["CODE_MODE"])
    development(directory)


if __name__ == "__main__":
    main()
