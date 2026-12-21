#!/usr/bin/env python3
"""Independently check change-pilot grades against a frozen fixture export."""
import argparse
from collections import Counter, defaultdict
from fractions import Fraction
from itertools import combinations, product
import json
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


def check(trials, fixtures):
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
        for turn in t["modelTurns"]:
            for field in USAGE:
                v = turn["usage"].get(field)
                if v is not None and (type(v) is not int or v < 0):
                    errors.append(f"{key}: invalid {field}")
            usage = turn["usage"]
            prompt = usage.get("provider_prompt_tokens")
            parts = [usage.get(field) for field in (USAGE[0], USAGE[2], USAGE[3])]
            if prompt is not None and all(type(v) is int for v in parts) and sum(parts) != prompt:
                errors.append(f"{key}: prompt usage does not equal its components")
            if prompt is not None and all(type(v) is int for v in parts[:2]) and parts[0] + parts[1] > prompt:
                errors.append(f"{key}: prompt usage smaller than known components")
        pairs[(job, portfolio, route)].append((repeat, t["outcome"] == "correct", len(t["modelTurns"])))
    expected_keys = {(f"{j}_{p}", n, r) for j in JOBS for p in fixtures for n in (1, 2) for r in ROUTES}
    for key in sorted(expected_keys | set(seen)):
        if seen[key] != (1 if key in expected_keys else 0):
            errors.append(f"{key}: count {seen[key]}")
    return errors, pairs


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ledger", type=Path)
    parser.add_argument("--fixtures", required=True, type=Path, help="JSON mapping portfolio to spending, blocked, options")
    args = parser.parse_args()
    fixtures = json.loads(args.fixtures.read_text())
    trials = [json.loads(line) for line in args.ledger.read_text().splitlines() if line.strip()]
    errors, pairs = check(trials, fixtures)
    for key, values in sorted(pairs.items()):
        print(f"{'/'.join(key)}: {sorted(values)}")
    for error in errors:
        print("ERROR", error)
    if errors:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
