"""Synthetic usage only. Run with python3 -m unittest test_language_services."""

import json
from pathlib import Path
import runpy
import unittest


tool = runpy.run_path(str(Path(__file__).with_name("summarize-language-services.py")))


def turn(**changes):
    return dict({"input": 200, "output": 10, "cached": 80, "written": 20,
                 "reasoning": 4, "status": 200, "elapsedMs": 50}, **changes)


def trial(**changes):
    return dict({"model": "gpt-6-luna", "round": 1, "scenario": "invalid-minimum",
                 "route": "TypeScript", "injected": True, "rejected": 1, "feedback": True,
                 "passed": True, "reads": 2, "elapsedMs": 110, "checkMs": 10, "turns": [turn()]}, **changes)


def render(rows, rounds=None, profile="historical"):
    groups, missing = tool["read_trials"](map(json.dumps, rows), rounds, profile)
    return tool["markdown"](groups, missing, profile)


def checked_trial(route="JavaScript", **changes):
    tools = route == "Tools"
    original = {"JavaScript": "CallsChecked", "Lisp": "TypeChecked", "Tools": None}[route]
    data = trial(route=route, retry=True, turns=[turn(), turn(output=25)],
                 checks=[] if tools else ["rejected", original], originalCheck=original,
                 firstDiagnostic="minimum_type" if tools else "string_for_integer",
                 sqlRequests=2 if tools else None, sqlRetryTurn=2 if tools else None)
    data.update(changes)
    return data


class ExperimentTest(unittest.TestCase):
    def test_repairs_and_failures_count_once_per_trial(self):
        failed = trial(round=2, passed=False, injected=False, feedback=False, rejected=0,
                       reads=0, checkMs=12, elapsedMs=220, turns=[turn(), turn(reasoning=None)])
        summary = render([trial(), failed])
        # Per turn, 100 uncached + 80 read + 20 written + 10 output, for $0.00001830.
        self.assertIn("| TypeScript | 2 | 1 | 1 | 1 | 1 | 3 | 2 | 165.0 | 11.0 | "
                      "300.0 | 120.0 | 15.0 | 315.0 | $0.00002745 |", summary)

    def test_a_missing_write_counter_only_affects_its_group(self):
        summary = render([trial(turns=[turn(), turn(written=None)]), trial(route="Lisp")])
        self.assertIn("| 400.0 | 160.0 | 20.0 | unavailable | unavailable |", summary)
        self.assertIn("| 210.0 | $0.00001830 |", summary)
        self.assertIn("Cache writes unreported", summary)

    def test_zero_writes_are_observed(self):
        self.assertIn("| 210.0 | $0.00001780 |", render([trial(turns=[turn(written=0)])]))

    def test_turn_two_excludes_preexisting_draft_failures_but_preserves_their_cost(self):
        rows = [trial(originalCheck="TypeChecked", retry=True, turns=[turn(), turn(output=25)]),
                trial(round=2, originalCheck="Rejected", retry=True, turns=[turn(), turn(output=500)])]
        report = render(rows)
        self.assertIn("| TypeScript | 1 | 1 | 225.0 |", report)
        self.assertIn("| invalid-minimum | TypeScript | 2 | 2 | 2 |", report)

    def test_timings_exclude_first_use_and_require_one_read(self):
        rows = [dict(route=name, sample=i, reads=1, prepareNs=1_000_000 if i else 2_000_000,
                     invalidNs=300_000, executionNs=4_000_000)
                for name in ("JAVASCRIPT", "TYPESCRIPT", "LISP") for i in range(7)]
        self.assertIn("| Lisp | 2.000 | 1.000 | 0.300 | 4.000 |", tool["timing_table"](map(json.dumps, rows)))
        with self.assertRaisesRegex(ValueError, "expected samples"):
            tool["timing_table"](map(json.dumps, rows[:-1]))
        rows[0]["reads"] = 0
        with self.assertRaisesRegex(ValueError, "read count"):
            tool["timing_table"](map(json.dumps, rows))

    def test_incomplete_matrices_are_visible_and_strict_rounds_reject_them(self):
        rows = [trial(route=route, scenario=scenario, injected=False)
                for route in tool["ROUTES"] for scenario in tool["SCENARIOS"]]
        self.assertNotIn("Incomplete", render(rows, rounds=1))
        self.assertIn("1 missing", render(rows[:-1]))
        with self.assertRaisesRegex(ValueError, "missing 8"):
            render(rows, rounds=2)
        with self.assertRaisesRegex(ValueError, "exceeds"):
            render([trial(round=2)], rounds=1)
        with self.assertRaisesRegex(ValueError, "line 2: duplicate"):
            render([trial(), trial()])

    def test_rejects_malformed_counts_contracts_and_rows(self):
        missing = turn()
        del missing["written"]
        for record in (None, trial(route="other"), trial(scenario="other"), trial(model="other"),
                       trial(round=0), trial(scenario="clean"), trial(reads=-1), trial(checkMs=True),
                       trial(passed=1), trial(turns=[]), trial(turns=[missing]), trial(turns=[turn(status=401)]),
                       trial(turns=[turn(cached=181)]), trial(turns=[turn(reasoning=11)]),
                       trial(turns=[turn(input=None)]), trial(turns=[turn(output=10.1)])):
            with self.subTest(record=record), self.assertRaisesRegex(ValueError, "line 1"):
                render([record])
        with self.assertRaisesRegex(ValueError, "line 2"):
            tool["read_trials"](["", "{"])
        with self.assertRaisesRegex(ValueError, "no trials"):
            render([])



class CallCheckProfileTest(unittest.TestCase):
    def test_eighteen_trials_require_the_right_panel(self):
        rows = []
        for i in range(1, 4):
            for route in ("JavaScript", "Lisp", "Tools"):
                rows.append(checked_trial(route, round=i))
                rows.append(checked_trial(route, round=i, scenario="clean", injected=False,
                                          originalCheck=None, retry=False, rejected=0, firstDiagnostic=None,
                                          feedback=False, sqlRetryTurn=None))
        report = render(rows, 3, "js-lisp")
        self.assertNotIn("Incomplete", report)
        self.assertNotIn("TypeScript", report)
        self.assertIn("| clean | JavaScript | 3 | 0 | 3 |", report)
        self.assertIn("1 missing", render(rows[:-1], profile="js-lisp"))
        with self.assertRaisesRegex(ValueError, "missing 1"):
            render(rows[:-1], 3, "js-lisp")
        with self.assertRaisesRegex(ValueError, "profile js-lisp"):
            render(rows)
        with self.assertRaisesRegex(ValueError, "route"):
            render([trial()], profile="js-lisp")
        with self.assertRaisesRegex(ValueError, "diagnostic"):
            render([trial(route="Lisp")], profile="js-lisp")

    def test_only_matching_turn_two_repairs_enter_the_secondary_table(self):
        expensive = [turn(), turn(output=500)]
        rows = [
            checked_trial(), checked_trial(round=2, originalCheck="Rejected", turns=expensive),
            checked_trial(round=3, firstDiagnostic="other", turns=expensive),
            checked_trial("Lisp", passed=False, rejected=2, checks=["rejected", "rejected"]),
            checked_trial("Lisp", round=2, firstDiagnostic="unclosed_form", turns=expensive),
            checked_trial("Lisp", round=3, injected=False, originalCheck=None, turns=expensive),
            checked_trial("Tools", passed=False),
            checked_trial("Tools", round=2, sqlRetryTurn=3, turns=expensive + [turn()]),
            checked_trial("Tools", round=3, retry=False, sqlRetryTurn=None, sqlRequests=1, turns=expensive),
        ]
        primary, recovery = render(rows, profile="js-lisp").split("Turn two follows")
        self.assertIn("| invalid-minimum | JavaScript | 3 | 3 | 3 |", primary)
        self.assertIn("| invalid-minimum | Lisp | 3 | 2 | 2 |", primary)
        self.assertIn("| invalid-minimum | Tools | 3 | 3 | 2 |", primary)
        self.assertIn("| JavaScript | 1 | 1 | 225.0 |", recovery)
        self.assertIn("| Lisp | 1 | 0 | 225.0 |", recovery)
        self.assertIn("| Tools | 1 | 0 | 225.0 |", recovery)

    def test_failed_request_is_counted_without_imputing_usage(self):
        failure = turn(status=429, input=None, cached=None, written=None, output=None, reasoning=None)
        rows = [checked_trial("Tools", passed=False, turns=[turn(), failure],
                              retry=False, sqlRetryTurn=None, sqlRequests=1)]
        report = render(rows, profile="js-lisp")
        self.assertIn("| invalid-minimum | Tools | 1 | 1 | 0 |", report)
        self.assertIn("| unavailable | unavailable | unavailable | unavailable | unavailable |", report)
        self.assertIn("| Tools | 0 | 0 | unavailable |", report)

    def test_timings_require_fourteen_check_samples(self):
        rows = [dict(route=route, sample=i, reads=1, checkNs=2_000_000 if i == 0 else 1_000_000,
                     invalidNs=300_000, executionNs=4_000_000)
                for route in ("JAVASCRIPT", "LISP") for i in range(7)]

        def timings(samples):
            return tool["timing_table"](map(json.dumps, samples), "js-lisp")

        report = timings(rows)
        self.assertIn("| First check | Check |", report)
        self.assertIn("| JavaScript | 2.000 | 1.000 | 0.300 | 4.000 |", report)
        self.assertNotIn("TypeScript", report)
        for wrong in (rows[:-1], rows + rows[:1], rows + [dict(rows[0], route="TYPESCRIPT")],
                      rows + [dict(rows[0], sample=7)], [dict(rows[0], reads=0)] + rows[1:]):
            with self.assertRaises(ValueError):
                timings(wrong)
        rows[0]["prepareNs"] = rows[0].pop("checkNs")
        with self.assertRaisesRegex(ValueError, "checkNs"):
            timings(rows)


if __name__ == "__main__":
    unittest.main()
