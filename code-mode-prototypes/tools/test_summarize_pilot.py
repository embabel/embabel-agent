"""Check the published per-question table against the complete matched ledger."""

import contextlib
import io
import json
from pathlib import Path
import runpy
import unittest

ROOT = Path(__file__).resolve().parents[1]
PILOT = runpy.run_path(str(ROOT / "tools/summarize-pilot.py"))
LEDGER = ROOT / "services/flows/follow-up/pilot/openai-luna.jsonl"


class SummaryTest(unittest.TestCase):
    def setUp(self):
        self.rows = [json.loads(line) for line in LEDGER.read_text().splitlines()]

    def test_published_table(self):
        groups = {}
        for row in self.rows:
            groups.setdefault(row["route"], []).append(row)
        self.assertEqual(set(groups), {"CODE_MODE", "EMBABEL", "SPRING_AI"})
        for rows in groups.values():
            self.assertCountEqual([(r["case"], r["repeat"]) for r in rows],
                                  [(case, repeat) for case in ("ORIGINAL", "ORDER_PENDING", "EMPTY", "QUERY_ONLY")
                                   for repeat in (1, 2)])
        table = PILOT["markdown"](groups, "openai-luna")
        for doc in ("README.md", "docs/matched-pilot.md"):
            self.assertIn(table, (ROOT / doc).read_text())

    def test_four_way_tables(self):
        check = runpy.run_path(str(ROOT / "tools/check-four-way.py"))
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            check["main"]()
        report = (ROOT / "docs/four-way-pilot.md").read_text()
        tables = [part for part in output.getvalue().strip().split("\n\n") if part.startswith("|")]
        self.assertEqual(12, len(tables))
        for table in tables:
            self.assertIn(table, report)
        for index, name in [(0, "matched-pilot"), (2, "recovery-pilot")]:
            self.assertIn(tables[index], (ROOT / "README.md").read_text())
            self.assertIn(tables[index], (ROOT / f"docs/{name}.md").read_text())

    def test_other_model_tables(self):
        report = (ROOT / "docs/matched-pilot.md").read_text()
        for variant in ("original", "structured"):
            groups = {}
            for line in LEDGER.with_name(f"openai-{variant}.jsonl").read_text().splitlines():
                row = json.loads(line)
                groups.setdefault(row["route"], []).append(row)
            self.assertIn(PILOT["markdown"](groups, "openai"), report)

    def test_include_failed_trials_and_count_cache_once(self):
        rows = self.rows[:2]
        for row, outcome in zip(rows, ("correct", "wrong")):
            row["outcome"] = outcome
            row["modelTurns"] = row["modelTurns"][:1]
            row["modelTurns"][0]["usage"] = dict(input_tokens=100, provider_prompt_tokens=200,
                output_tokens=10, cache_read_input_tokens=80, cache_creation_input_tokens=20)
        table = PILOT["markdown"]({"CODE_MODE": rows}, "openai-luna")
        self.assertIn("1/2 (50%) | 1.0 | 210 | $0.00001830", table)

    def test_missing_usage_and_timing(self):
        row = self.rows[0]
        row["elapsedMs"] = None
        row["modelTurns"][0]["usage"]["output_tokens"] = None
        table = PILOT["markdown"]({"CODE_MODE": [row]}, "openai-luna")
        self.assertIn("1.0 | unavailable | unavailable | unavailable", table)


if __name__ == "__main__":
    unittest.main()
