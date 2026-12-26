"""Negative controls for the evaluator itself. No DB or model needed."""
from contextlib import redirect_stderr, redirect_stdout
from hashlib import md5
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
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
        self.data = dict(writes={k: dict(itemId=k, revision=1) for k in "abc"}, checks=dict.fromkeys(lab.required_checks([]), True),
                         reads=[self.read],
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

    def test_coverage_requires_exact_names_and_boolean_results(self):
        steps = [dict(query="fruit", terminal=False), dict(source="z", rollback=True),
                 dict(source="y", retry=True), dict(source="x", revoke="z")]
        names = lab.required_checks(steps)
        identity = {k for k in names if k.startswith("identity/")}
        self.assertEqual(len(identity), 8)
        checks = self.data["checks"] = dict.fromkeys(names, True)
        lab.verify_coverage(steps, self.data, True)
        for removed in (identity, {"recovery/exactly-once-y"}, {"recovery/atomic-z"},
                        {"withdrawn/operation-x"}, {"reader/narrowed"}):
            with self.subTest(removed=removed), self.assertRaisesRegex(RuntimeError, "checks"):
                lab.verify_coverage(steps, dict(self.data, checks=dict.fromkeys(names - removed, True)), True)
        checks["identity/split"] = 1
        with self.assertRaisesRegex(RuntimeError, "boolean"):
            lab.verify_coverage(steps, self.data, True)
        checks["identity/substitute"] = bool(checks.pop("identity/split"))
        with self.assertRaisesRegex(RuntimeError, "checks"):
            lab.verify_coverage(steps, self.data, True)
        with self.assertRaisesRegex(RuntimeError, "owner/http"):
            lab.verify_checks(lab.HTTP_CHECKS, dict.fromkeys(lab.HTTP_CHECKS - {"owner/http"}, True))

    def test_reject_invalid_latency(self):
        for value in (0, True, -1, float("nan"), float("inf")):
            self.read["historyMs"] = value
            with self.subTest(value=value), self.assertRaisesRegex(RuntimeError, "measurement"):
                lab.verify_coverage([dict(query="fruit", terminal=False)], self.data, True)

    def test_meter_requires_matching_batches_and_requests(self):
        with TemporaryDirectory() as temp:
            home = Path(temp)
            models = home / "models"
            models.mkdir()
            (models / "requests").write_text("embed 1\nrank 5\n")
            calls = models / "calls"
            embed = "embed 1 3\nembedRequest 1 0\n"
            rank = "rank 4 40\nrank 1 8\nrankRequest 5 0\n"
            calls.write_text(embed + rank)
            stats = lab.usage(home, True, 1, 24)
            self.assertEqual(stats["rank"], dict(requests=1, batches=2, samples=5, tokens=48))
            with self.assertRaisesRegex(RuntimeError, "Unexpected inference"):
                lab.usage(home, False, 1, 24)
            for journal in ("embedRequest 0 0\nembed 1 3\nrankRequest 0 0\n", embed + "rankRequest 5 0\n",
                            embed + rank.replace("4 40", "0 40"), embed + rank.replace("1 8", "1 0"),
                            embed + rank.replace("1 8", "1 513"), embed + rank.replace("rank 1", "embed 1"),
                            embed + rank.replace("5 0", "4 0"), embed + rank + "rank 1 2\n",
                            rank + embed, embed + rank + rank, rank, embed):
                calls.write_text(journal)
                with self.subTest(journal=journal), self.assertRaises(RuntimeError):
                    lab.usage(home, True, 1, 0)

    def test_seed_and_percentile(self):
        self.assertEqual(lab.inputs(["dev"], 1), lab.inputs(["dev"], 1))
        self.assertNotEqual(lab.source(1, "a"), lab.source(2, "a"))
        self.assertNotIn("p95_ms", latency([1] * 19))
        self.assertEqual(latency(range(1, 21))["p95_ms"], 19)
