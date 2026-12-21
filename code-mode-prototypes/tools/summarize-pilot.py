#!/usr/bin/env python3
"""Summarize the matched pilot JSONL without imputing missing usage."""

import argparse
from collections import Counter, defaultdict
from decimal import Decimal, ROUND_HALF_UP
import json
from statistics import median


FIELDS = ("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")


MODELS = {
    "anthropic": "claude-haiku-4-5-20251001",
    "openai": "gpt-4.1-mini-2025-04-14",
    "openai-luna": "gpt-6-luna",
}
PRICES = {
    "anthropic": (Decimal("1"), Decimal("5"), Decimal("0.10")),
    "openai": (Decimal("0.40"), Decimal("1.60"), Decimal("0.10")),
    "openai-luna": (Decimal("0.10"), Decimal("0.50"), Decimal("0.01"), Decimal("0.125")),
}


def summarize(trials, provider="anthropic"):
    turns = [turn for trial in trials for turn in trial["modelTurns"]]
    usage = {}
    for field in FIELDS:
        values = [turn["usage"].get(field) for turn in turns]
        missing = values.count(None)
        usage[field] = {
            "observed": sum(value for value in values if value is not None) if missing < len(values) else None,
            "missing_turns": missing,
        }

    outcomes = Counter(trial["outcome"] for trial in trials)
    required = FIELDS[:3] if provider == "openai" else FIELDS
    known = bool(turns) and all(turn["usage"].get(field) is not None for turn in turns for field in required)
    totals = {field: usage[field]["observed"] for field in FIELDS}
    cost = None
    total_tokens = None
    if known:
        total_tokens = sum(totals[field] for field in required)
        # Anthropic cache writes need a billing TTL, which the pilot does not set.
        if provider != "anthropic" or totals["cache_creation_input_tokens"] == 0:
            cost = sum(totals[field] * price for field, price in zip(FIELDS, PRICES[provider])) / 1_000_000
    correct = outcomes["correct"]
    return {
        "trials": len(trials),
        "outcomes": dict(outcomes),
        "model_requests": len(turns),
        "http_statuses": dict(Counter(str(turn["httpStatus"]) for turn in turns)),
        "tokens": usage,
        "list_price_usd": str(cost) if cost is not None else None,
        "list_price_usd_per_correct": str(cost / correct) if cost is not None and correct else None,
        "total_tokens": total_tokens,
        "tokens_per_correct": total_tokens / correct if total_tokens is not None and correct else None,
        "model_elapsed_ms": sum(turn["elapsedMs"] for turn in turns),
        "median_trial_ms": median(trial["elapsedMs"] for trial in trials if trial["elapsedMs"] is not None)
        if any(trial["elapsedMs"] is not None for trial in trials) else None,
        "attempted_service_calls": sum(len(trial["attemptedServiceCalls"]) for trial in trials),
        "completed_service_calls": sum(len(trial["completedServiceCalls"]) for trial in trials),
    }


def markdown(groups, provider):
    labels = {"CODE_MODE": "Embabel Code Mode", "EMBABEL": "Embabel tools", "SPRING_AI": "Spring AI tools",
              "LANGCHAIN4J": "LangChain4j tools"}
    lines = [
        "| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |",
        "| --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for route, trials in groups.items():
        summary = summarize(trials, provider)
        count = len(trials)
        right = summary["outcomes"].get("correct", 0)
        percent = f"{100 * right / count:.1f}".removesuffix(".0")
        calls = summary["model_requests"] / count
        tokens = summary["total_tokens"]
        cost = summary["list_price_usd"]
        elapsed = summary["median_trial_ms"]
        # Missing trials would change the denominator of the reported median.
        time = "unavailable"
        if all(t["elapsedMs"] is not None for t in trials):
            seconds = (Decimal(str(elapsed)) / 1000).quantize(Decimal("0.001"), rounding=ROUND_HALF_UP)
            time = f"{seconds} s"
        mean_tokens = f"{tokens / count:,.0f}" if tokens is not None else "unavailable"
        mean_usd = f"${Decimal(cost) / count:.8f}" if cost is not None else "unavailable"
        label = labels.get(route, route)
        if route == "CODE_MODE" and all(t.get("worker") == "graal-js-worker" for t in trials):
            label += " (GraalVM)"
        lines.append(f"| {label} | {right}/{count} ({percent}%) | "
                     f"{calls:.1f} | {mean_tokens} | {mean_usd} | {time} |")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("usage_jsonl", type=argparse.FileType())
    parser.add_argument("--provider", choices=PRICES, default="anthropic")
    parser.add_argument("--by-case", action="store_true")
    parser.add_argument("--markdown", action="store_true", help="Render per-question results including failures")
    args = parser.parse_args()
    groups = defaultdict(list)
    for line in args.usage_jsonl:
        if line.strip():
            trial = json.loads(line)
            if any(turn["model"] not in (None, MODELS[args.provider]) for turn in trial["modelTurns"]):
                parser.error("The recorded model does not match the selected pricing schedule")
            group = f'{trial["case"]}/{trial["route"]}' if args.by_case else trial["route"]
            groups[group].append(trial)
    if args.markdown:
        print(markdown(groups, args.provider))
        return
    print(json.dumps({group: summarize(trials, args.provider) for group, trials in groups.items()}, indent=2))


if __name__ == "__main__":
    main()
