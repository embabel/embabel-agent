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


def render(rows, rounds=None):
    return tool["markdown"](*tool["read_trials"](map(json.dumps, rows), rounds))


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


if __name__ == "__main__":
    unittest.main()
