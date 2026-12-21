"""Exercise the language accounting with adapted fixtures, without making model calls."""
from collections import Counter
from copy import deepcopy
from decimal import Decimal
import json
from pathlib import Path
import runpy
import unittest

ROOT = Path(__file__).resolve().parents[1]
analyze = runpy.run_path(str(ROOT / "tools/check-language-pilot.py"))["analyze"]


def trials(name="follow-up/pilot/four-sql", route="LISP"):
    rows = []
    for line in (ROOT / f"services/flows/{name}.jsonl").read_text().splitlines():
        row = json.loads(line)
        if row["route"] == "CODE_MODE":
            row.update(route=route, drafts=[dict(source=row["source"], stage="ANSWER")])
            rows.append(row)
    return rows


def controls(name="follow-up/pilot/four-sql"):
    path = ROOT / f"services/flows/{name}.jsonl"
    return [r for r in map(json.loads, path.read_text().splitlines()) if r["route"] != "CODE_MODE"]


class LanguagePilotTest(unittest.TestCase):
    def test_complete_tool_loops_without_draft_metrics(self):
        rows = []
        for name in ("follow-up/pilot/four-sql", "recovery/four-recovery"):
            rows += trials(name) + trials(name, "CODE_MODE") + controls(name)
        report = analyze(rows)
        self.assertEqual(report["sql"]["EMBABEL"]["model_requests"], 24)
        self.assertEqual(report["recovery"]["EMBABEL"]["outcomes"]["error"], 5)
        spring = report["recovery"]["SPRING_AI"]
        self.assertEqual((spring["total_tokens"], spring["final_correct"]), (43689, 3))
        self.assertFalse({"first_check_passed", "first_correct", "repairs", "draft_stages"} & spring.keys())

    def test_control_coverage_and_request_limits(self):
        tools = controls()
        for invalid in (tools[:-1], tools + tools[:1], [r for r in tools if r["route"] != "EMBABEL"]):
            with self.assertRaises(ValueError):
                analyze(trials() + invalid)
        for n in (0, 7):
            tools[0]["modelTurns"] = tools[1]["modelTurns"][-1:] * n
            with self.assertRaises(ValueError):
                analyze(trials() + tools)

    def test_cross_check_raw_counters_for_authors_and_tools(self):
        rows = trials() + controls()
        for row in (rows[0], rows[-1]):
            turn = row["modelTurns"][-1]
            turn["usage"] = dict(input_tokens=10, output_tokens=20, cache_read_input_tokens=30,
                                 cache_creation_input_tokens=40, provider_prompt_tokens=80)
            turn["rawUsage"] = dict(prompt_tokens=80, completion_tokens=20, total_tokens=100,
                                    prompt_tokens_details=dict(cached_tokens=30, cache_write_tokens=40))
            analyze(rows)
            for field in ("completion_tokens", "total_tokens"):
                turn["rawUsage"][field] += 1
                with self.assertRaises(ValueError):
                    analyze(rows)
                turn["rawUsage"][field] -= 1
            turn["rawUsage"]["prompt_tokens_details"].update(cached_tokens=40, cache_write_tokens=30)
            with self.assertRaises(ValueError):
                analyze(rows)
            turn["rawUsage"]["prompt_tokens_details"].update(cached_tokens=30, cache_write_tokens=40)

    def test_two_complete_suites(self):
        rows = [r for name in ("follow-up/pilot/four-sql", "recovery/four-recovery")
                for route in ("LISP", "CODE_MODE") for r in trials(name, route)]
        report = analyze(rows)
        self.assertEqual(report["sql"]["CODE_MODE"]["total_tokens"], 6994)
        self.assertEqual(report["recovery"]["LISP"]["total_tokens"], 14539)
        self.assertEqual(report["recovery"]["CODE_MODE"]["first_correct"], 12)

    def test_repairs_include_failed_requests_and_all_token_classes(self):
        rows = trials()
        for row in rows:
            row["modelTurns"][0]["usage"] = dict(input_tokens=100, output_tokens=10,
                cache_read_input_tokens=80, cache_creation_input_tokens=20, provider_prompt_tokens=200)
        rows[0]["drafts"][:0] = [dict(source="a", stage="CHECK"), dict(source="b", stage="EXECUTION")]
        rows[0]["modelTurns"] *= 3
        rows[1]["outcome"] = "wrong"
        rows[2]["drafts"][0]["stage"] = "EXECUTION"
        rows[2]["modelTurns"].append(dict(rows[2]["modelTurns"][0], stopReason="refusal"))
        rows[2]["outcome"] = "refusal"
        result = analyze(rows)["sql"]["LISP"]
        self.assertEqual((result["first_check_passed"], result["first_correct"], result["final_correct"]), (7, 5, 6))
        self.assertEqual((result["repairs"], result["trials_repaired"], result["model_requests"]), (3, 2, 11))
        self.assertEqual((result["total_tokens"], result["tokens_per_correct"]), (2310, 385))
        self.assertEqual(Decimal(result["list_price_usd_per_correct"]), Decimal("0.00003355"))

    def test_missing_usage_and_no_correct_answers(self):
        rows = trials()
        for row in rows:
            row["outcome"] = "wrong"
        result = analyze(rows)["sql"]["LISP"]
        self.assertIsNone(result["tokens_per_correct"])
        self.assertIsNone(result["list_price_usd_per_correct"])
        rows[0].update(drafts=[], outcome="error", elapsedMs=None, attemptedServiceCalls=[], completedServiceCalls=[])
        rows[0]["modelTurns"][0].update(httpStatus=429, model=None, usage=None)
        result = analyze(rows)["sql"]["LISP"]
        self.assertEqual(result["tokens"]["output_tokens"]["missing_turns"], 1)
        self.assertEqual(result["trials_without_draft"], 1)
        for field in ("list_price_usd", "total_tokens", "median_trial_ms"):
            self.assertIsNone(result[field])

    def test_reject_partial_duplicate_over_budget_or_oracle_repairs(self):
        rows = trials()
        for invalid in (rows[1:], rows + rows[:1], rows + trials(route="CODE_MODE")[:-1]):
            with self.assertRaises(ValueError):
                analyze(invalid)
        for n in (2, 4):
            invalid = deepcopy(rows)
            invalid[0]["modelTurns"] *= n
            invalid[0]["drafts"] *= n
            with self.assertRaises(ValueError):
                analyze(invalid)


class RecordedPilotTests(unittest.TestCase):
    def test_ledgers_reconcile_to_reference_reports_and_usage(self):
        data = ROOT / "services/flows/languages"
        oracle = runpy.run_path(str(ROOT / "tools/check-change-pilot.py"))
        fixtures = json.loads((data.parent / "recovery/fixtures.json").read_text())
        holdouts = json.loads((data.parent / "recovery/holdout.json").read_text())
        expected = {(case["name"], job): oracle["solve"](job, case)
                    for case in holdouts for job in oracle["JOBS"]}
        for guided in (False, True):
            prefix = "guided-" if guided else ""
            arms = ("guided",) if guided else ("language", "tools")
            rows = [json.loads(line) for arm in arms for suite in ("sql", "recovery")
                    for line in (data / f"{arm}-{suite}.jsonl").read_text().splitlines()]
            self.assertEqual(analyze(rows), json.loads((data / f"{prefix}summary.json").read_text()))
            for r in rows:
                self.assertEqual(r.get("guided", False), guided)
                self.assertTrue(all(t["rawUsage"] and t["httpStatus"] == 200 for t in r["modelTurns"]))
                job, _, portfolio = r["case"].partition("_")
                if job not in oracle["JOBS"]:
                    continue
                valid = r["report"] == {"rows": oracle["solve"](job, fixtures[portfolio])}
                reads = all(Counter(r[k]) == oracle["CALLS"]
                            for k in ("attemptedServiceCalls", "completedServiceCalls"))
                self.assertEqual(valid and reads, r["outcome"] == "correct")
            replay = json.loads((data / f"{prefix or 'language-'}replay.json").read_text())["trials"]
            self.assertEqual(len(replay), 72 if guided else 144)
            for r in replay:
                valid = r["report"] == {"rows": expected[r["holdout"], r["job"]]}
                reads = all(Counter(r[k]) == oracle["CALLS"]
                            for k in ("attemptedServiceCalls", "completedServiceCalls"))
                self.assertEqual(valid and reads, r["outcome"] == "correct")


class MatchedLanguageTest(unittest.TestCase):
    def setUp(self):
        self.check = runpy.run_path(str(ROOT / "tools/check-matched-languages.py"))["validate"]
        path = ROOT / "services/flows/languages/matched.jsonl"
        self.rows = [json.loads(line, parse_float=Decimal) for line in path.read_text().splitlines()]

    def test_matched_trials_require_failures_and_consistent_prompts(self):
        self.check(self.rows)
        with self.assertRaisesRegex(ValueError, "Missing"):
            self.check([r for r in self.rows if r["outcome"] != "CHECK"])
        next(r for r in self.rows if r["group"] == "nor")["systemSHA256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "changed system"):
            self.check(self.rows)

    def test_no_credit_for_an_extra_read_or_an_oracle_repair(self):
        row = next(r for r in self.rows if r["outcome"] == "WRONG")
        row["attempts"].append(deepcopy(row["attempts"][0]))
        with self.assertRaisesRegex(ValueError, "repair after answer"):
            self.check(self.rows)
        row["attempts"].pop()
        passed = next(r for r in self.rows if r["outcome"] == "CORRECT")
        passed["attempts"][-1]["attempts"].append("incidentDesk.active")
        with self.assertRaisesRegex(ValueError, "grade mismatch"):
            self.check(self.rows)

    def test_diagnostic_rechecks_keep_the_original_results(self):
        replay = next(r["holdouts"] for r in self.rows if any("recheck" in h for h in r["holdouts"]))
        failed = next(h for h in replay if h.get("status") == "TIMED_OUT")
        failed.update(failed["recheck"])
        with self.assertRaisesRegex(ValueError, "invalid timeout"):
            self.check(self.rows)


if __name__ == "__main__":
    unittest.main()
