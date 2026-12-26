"""Negative controls for the evaluator itself. No DB or model needed."""
from contextlib import redirect_stderr, redirect_stdout
from hashlib import md5
from io import StringIO
import json
import unittest
from unittest.mock import patch

import budget
import lab
from score import judge, latency


class EvaluationTest(unittest.TestCase):
    def setUp(self):
        self.events = [["2025-01-01", "a", "one", "apple"], ["2025-01-01", "b", "two", "pear"],
                       ["2025-03-01", "c", "one", "plum"]]
        self.queries = [["2025-02-10", "q", "one", "fruit"]]
        self.key = dict(facts={k: [[t, None]] for t, k, *_ in self.events}, brief=[], withdrawn={},
                        questions={"q": ["direct", ["a"], []]})
        self.hit = dict(sourceId="a", sourceVersion=md5(b"apple").hexdigest(), occurredAt="2025-01-01",
                        quote="apple", quoteSpeaker="owner", itemId="a", revision=1, statement="apple")
        self.read = dict(state=[self.hit], revisions=[self.hit], history=[], revisionsMs=1, historyMs=2)
        self.data = dict(writes={k: dict(itemId=k, revision=1) for k in "abc"}, checks={}, reads=[self.read],
                         background={owner: dict(facts=[], prompt="[]") for owner in ("one", "two")},
                         scale=[], wallDate="2026-01-01")

    def score(self):
        with patch("pathlib.Path.read_text", return_value=json.dumps(self.key)):
            return judge(["dev"], self.events, self.queries, {k: k for k in "abc"}, self.data)

    def test_clean_miss_and_recall_are_distinct(self):
        result = self.score()
        self.assertFalse(result["errors"] or result["hardFailures"])
        self.assertEqual(result["scores"]["revisions/all"]["r3"], [1, 1])
        self.assertEqual(result["scores"]["history/all"]["r3"], [0, 1])

    def test_bad_quote_never_scores(self):
        self.hit["quote"] = "different"
        result = self.score()
        self.assertTrue(result["errors"])
        self.assertEqual(result["scores"]["revisions/all"]["r3"], [0, 1])

    def test_hidden_foreign_text_and_future_arrival(self):
        self.read["history"] = [dict(self.hit, laterApplicableRevisions=[dict(sourceId="c")])]
        self.data["background"]["one"]["prompt"] = '["pear"]'
        result = self.score()
        self.assertTrue(any(s.startswith("owner/") for s in result["hardFailures"]))
        self.assertTrue(any(s.startswith("future-arrival/") for s in result["hardFailures"]))

    def test_withdrawal_overrides_history(self):
        self.queries[0].append("2025-01-02")
        self.key["questions"]["q"] = ["withdrawn", [], []]
        self.key["withdrawn"]["a"] = "2025-02-01"
        self.assertTrue(any(s.startswith("withdrawn/") for s in self.score()["hardFailures"]))

    def test_budget_always_disabled_and_rejects_overrun(self):
        args = "--model dummy --provider OpenAI --requests 2 --input 100 --output 100 --input-rate 1 --output-rate 2 --ceiling".split()
        with redirect_stdout(StringIO()) as output, redirect_stderr(StringIO()):
            budget.main(args + ["0.001"])
            self.assertEqual(json.loads(output.getvalue())["execution"], "disabled")
            for ceiling in ("0.0001", "0", "NaN", "Infinity"):
                with self.assertRaises(SystemExit):
                    budget.main(args + [ceiling])

    def test_missing_measurements_fail_closed(self):
        steps = [dict(query="fruit", terminal=True)]
        with self.assertRaises(RuntimeError):
            lab.verify_coverage(steps, self.data, True)
        self.read["default"] = {}
        lab.verify_coverage(steps, self.data, True)
        with self.assertRaises(RuntimeError):
            lab.verify_coverage(steps, self.data, False)

    def test_seed_and_percentile(self):
        self.assertEqual(lab.inputs(["dev"], 1), lab.inputs(["dev"], 1))
        self.assertNotEqual(lab.source(1, "a"), lab.source(2, "a"))
        self.assertNotIn("p95_ms", latency([1] * 19))
        self.assertEqual(latency(range(1, 21))["p95_ms"], 19)
