"""Validate the four-way ledgers and reproduce the tables without a model or worker."""
from collections import Counter
from decimal import Decimal
from itertools import product
import json
from pathlib import Path
import runpy

ROOT = Path(__file__).resolve().parents[1]
FLOWS = ROOT / "services/flows"
SQL = FLOWS / "follow-up/pilot"
RECOVERY = FLOWS / "recovery"
PILOT = runpy.run_path(str(ROOT / "tools/summarize-pilot.py"))
ORACLE = runpy.run_path(str(ROOT / "tools/check-change-pilot.py"))
ROUTES = (*ORACLE["ROUTES"], "LANGCHAIN4J")
CASES = ("ORIGINAL", "ORDER_PENDING", "EMPTY", "QUERY_ONLY")
LABELS = dict(zip(ROUTES, ("Code Mode (GraalVM)", "Embabel tools", "Spring AI tools", "LangChain4j tools")))


def require(ok, message):
    if not ok:
        raise ValueError(message)


def read(path, cases, variant, provider="openai-luna", routes=ROUTES):
    rows = [json.loads(line) for line in path.read_text().splitlines()]
    actual = Counter((r["route"], r["case"], r["repeat"]) for r in rows)
    require(actual == Counter(product(routes, cases, (1, 2))), f"Unbalanced matrix {path.name}")
    for row in rows:
        guest = row["route"] == "CODE_MODE"
        require(row["worker"] == ("graal-js-worker" if guest else None), "Wrong worker")
        require(row["variant"] == variant, "Wrong prompt")
        require(row["outcome"] in {"correct", "error", "wrong", "refusal"}, "Unknown grade")
        require(1 <= len(row["modelTurns"]) <= (1 if guest else 6), "Turn budget")
        for turn in row["modelTurns"]:
            usage = turn["usage"]
            require(turn["httpStatus"] == 200 and turn["model"] == PILOT["MODELS"][provider], "Model or HTTP status")
            fields = PILOT["FIELDS"] if provider == "openai-luna" else PILOT["FIELDS"][:3]
            require(all(type(usage[k]) is int and usage[k] >= 0 for k in fields), "Missing usage")
            require(usage["output_tokens"] <= 1024, "Output budget")
            require(usage["provider_prompt_tokens"] == sum(usage[k] for k in fields if k != "output_tokens"),
                    "Cache accounting mismatch")
    return {route: [r for r in rows if r["route"] == route] for route in routes}


def accounting(groups, provider="openai-luna"):
    print(PILOT["markdown"](groups, provider))
    print()
    print("| Route | Wrong / errors / refusals | Model calls | Completed / attempted reads | Uncached input | Cache reads | Cache writes | Output | Tokens / pass | USD / pass |")
    print("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    for route, rows in groups.items():
        summary = PILOT["summarize"](rows, provider)
        grades = summary["outcomes"]
        counts = " / ".join(str(grades.get(k, 0)) for k in ("wrong", "error", "refusal"))
        usage = summary["tokens"]
        def total(field):
            n = usage[field]["observed"]
            return f"{n:,}" if n is not None else "unreported"
        cost = summary["list_price_usd_per_correct"]
        usd = f"${Decimal(cost):.8f}" if cost else "n/a"
        tokens = summary["tokens_per_correct"]
        per_pass = f"{tokens:,.1f}" if tokens is not None else "n/a"
        print(f"| {LABELS[route]} | {counts} | {summary['model_requests']} | "
              f"{summary['completed_service_calls']} / {summary['attempted_service_calls']} | "
              f"{total('input_tokens')} | {total('cache_read_input_tokens')} | "
              f"{total('cache_creation_input_tokens')} | {total('output_tokens')} | {per_pass} | {usd} |")


def sql_sensitivity(groups):
    print("| Route | Cross-service passes | Tokens / cross-service attempt | Tokens / empty attempt | Tokens / query-only attempt |")
    print("| --- | ---: | ---: | ---: | ---: |")
    for route, rows in groups.items():
        buckets = [[r for r in rows if r["case"] in cases] for cases in (CASES[:2], CASES[2:3], CASES[3:])]
        hits = sum(row["outcome"] == "correct" for row in buckets[0])
        means = [PILOT["summarize"](part, "openai-luna")["total_tokens"] / len(part) for part in buckets]
        print(f"| {LABELS[route]} | {hits}/4 | " + " | ".join(f"{m:,.2f}" for m in means) + " |")


def changes(groups):
    print("| Route | Recovery | Regional median | Constrained pair | Changed jobs passed | New jobs passing all four trials |")
    print("| --- | ---: | ---: | ---: | ---: | ---: |")
    for route, rows in groups.items():
        hits = Counter(r["case"].split("_")[0] for r in rows if r["outcome"] == "correct")
        base, regional, pair = (hits[j] for j in ORACLE["JOBS"])
        print(f"| {LABELS[route]} | {base}/4 | {regional}/4 | {pair}/4 | {regional + pair}/8 | "
              f"{sum(n == 4 for n in (regional, pair))}/2 |")


def changed_job_usage(groups):
    print("| Route | Trials | Model requests | Total tokens | Completed service reads |")
    print("| --- | ---: | ---: | ---: | ---: |")
    for route, rows in groups.items():
        changed = [r for r in rows if r["case"].split("_")[0] in ("REGIONAL", "CAPACITY")]
        summary = PILOT["summarize"](changed, "openai-luna")
        print(f"| {LABELS[route]} | {len(changed)} | {summary['model_requests']} | "
              f"{summary['total_tokens']:,} | {summary['completed_service_calls']} |")


def check_replay(code):
    portfolios = {case["name"]: case for case in json.loads((RECOVERY / "holdout.json").read_text())}
    trials = json.loads((RECOVERY / "graal-results.json").read_text())["trials"]
    sources = [(t["case"], t["repeat"]) for t in code if t["source"] is not None]
    expected = Counter((case, repeat, name) for case, repeat in sources for name in portfolios)
    actual = Counter((t["job"] + "_" + t["origin"], t["repeat"], t["holdout"]) for t in trials)
    require(len(portfolios) == 6 and actual == expected, "Missing or duplicated replay")
    passed = Counter()
    for t in trials:
        report = {"rows": ORACLE["solve"](t["job"], portfolios[t["holdout"]])}
        calls = all(Counter(t[k]) == ORACLE["CALLS"] for k in ("attemptedServiceCalls", "completedServiceCalls"))
        require((t["outcome"] == "correct") == (calls and t["report"] == report), "Replay grade mismatch")
        if t["outcome"] == "correct":
            passed[(t["job"], t["origin"], t["repeat"])] += 1
    print("| Job | Completed drafts | Correct replays | Drafts passing all six portfolios |")
    print("| --- | ---: | ---: | ---: |")
    for job in ORACLE["JOBS"]:
        drafts = sum(case.startswith(job + "_") for case, _ in sources)
        scores = [n for (name, _, _), n in passed.items() if job == name]
        print(f"| {job} | {drafts}/4 | {sum(scores)}/{6 * drafts} | {scores.count(6)}/{drafts} |")


def main():
    sql = read(SQL / "four-sql.jsonl", CASES, "structured_with_sql_hint")
    fixtures = json.loads((RECOVERY / "fixtures.json").read_text())
    cases = [job + "_" + portfolio for job, portfolio in product(ORACLE["JOBS"], fixtures)]
    recovery = read(RECOVERY / "four-recovery.jsonl", cases, "structured")
    errors, _ = ORACLE["check"]([r for rows in recovery.values() for r in rows], fixtures, ROUTES)
    require(not errors, errors)
    for label, groups in (("SQL", sql), ("Recovery", recovery)):
        print(f"\n### {label}\n")
        accounting(groups)
    print()
    sql_sensitivity(sql)
    print()
    changes(recovery)
    print()
    changed_job_usage(recovery)
    print()
    check_replay(recovery["CODE_MODE"])
    for index, variant in enumerate(("original", "structured_with_sql_hint")):
        print(f"\n### GPT-4.1 mini · {variant}\n")
        accounting(read(SQL / f"mini-lc-{index}.jsonl", CASES, variant, "openai", ("LANGCHAIN4J",)), "openai")


if __name__ == "__main__":
    main()
