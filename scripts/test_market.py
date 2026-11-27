import hashlib
import shutil
import tempfile
import unittest
from pathlib import Path

from eval import EVAL, TRACKER, comparison_decision, read_json, write_json
from market import Market


class MarketTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name).resolve()
        self.config = self.path / "market.json"
        self.registry = self.path / "registry"
        shutil.copytree(TRACKER / "market", self.registry)
        self.evaluations = []
        self.settings = {"state": "state", "source": {"name": "test", "root": "registry", "catalog": "v1/catalog.json",
                                                        "check": True, "auto_update": True}}
        self.market = self.configure()
        self.assertEqual(self.market.refresh()["new_skills"], ["open-task-report"])
        self.assertEqual(self.market.search("трекера")["items"][0]["name"], "open-task-report")
        self.previous = self.market.install("open-task-report")["skill"]["revision"]
        self.assertEqual(self.market.install("open-task-report")["status"], "already_installed")

    def configure(self, **overrides):
        self.settings["source"].update(overrides)
        write_json(self.config, self.settings)
        return Market(self.config, self.evaluate)

    def evaluate(self, old, candidate, report):
        self.evaluations.append((old, candidate))
        self.assertEqual(self.active_revision(), old["revision"], "candidate must not be active during evaluation")
        self.assertNotEqual(Path(old["path"]).read_bytes(), Path(candidate["path"]).read_bytes())
        rows = fake_rows()
        if getattr(self, "regression", False):
            rows[1]["outcome_pass"] = False
        report.mkdir(parents=True)
        write_json(report / "summary.json", {"trials": rows})
        return comparison_decision(rows, read_json(EVAL / "eval-plan.json"))

    def active_revision(self):
        return self.market.installed()["items"][0]["revision"]

    def test_gate_accepts_and_rollback_does_not_reinstall(self):
        self.market = self.configure(catalog="v2/catalog.json")
        refresh = self.market.refresh()
        decision, = refresh["updates"]
        self.assertEqual(refresh["new_skills"], ["owner-directory"])
        self.assertTrue(decision["accepted"])
        self.assertEqual(decision["new_revision"], self.active_revision())
        self.assertEqual(self.market.refresh()["updates"], [])
        self.assertEqual(self.market.rollback("open-task-report")["new_revision"], self.previous)
        self.assertEqual(self.market.refresh()["updates"], [])
        self.assertEqual(self.active_revision(), self.previous)
        self.assertEqual(len(self.evaluations), 1)

    def test_gate_rejects_quality_regression(self):
        self.regression = True
        self.market = self.configure(catalog="v2/catalog.json")
        decision, = self.market.refresh()["updates"]
        self.assertFalse(decision["accepted"])
        self.assertIn("Outcome regression: case-0", decision["reasons"])
        self.assertEqual(self.active_revision(), self.previous)
        self.assertEqual(self.market.refresh()["updates"], [])
        self.assertEqual(len(self.evaluations), 1)

    def test_disabling_auto_update_still_checks_catalog_and_unavailable_catalog_leaves_skill(self):
        market = self.configure(catalog="v2/catalog.json", auto_update=False)
        found = market.refresh()
        self.assertEqual(found["new_skills"], ["owner-directory"])
        self.assertEqual(found["updates"][0]["status"], "auto_update_disabled")
        self.assertFalse(self.evaluations)
        self.assertEqual(self.active_revision(), self.previous)
        market = self.configure(catalog="missing.json", check=False)
        self.assertEqual(market.refresh(), {"status": "check_disabled"})
        self.assertEqual(market.refresh(force=True)["status"], "check_error")
        self.assertEqual(self.active_revision(), self.previous)

    def test_explicit_comparison_evaluates_when_automatic_updates_are_disabled(self):
        market = self.configure(catalog="v2/catalog.json", auto_update=False)
        pending, = market.refresh()["updates"]
        self.assertEqual(pending["status"], "auto_update_disabled")
        self.assertFalse(self.evaluations)
        decision, = market.refresh(force=True, evaluate=True)["updates"]
        self.assertEqual(decision["status"], "applied")
        self.assertEqual(len(self.evaluations), 1)

    def test_malformed_candidate_does_not_change_active_version(self):
        market = self.configure(catalog="v2/catalog.json")
        catalog_path = self.registry / "v2/catalog.json"
        catalog = read_json(catalog_path)
        skill = catalog["skills"][0]
        data = b"missing skill metadata"
        (self.registry / skill["address"]).write_bytes(data)
        skill["revision"] = hashlib.sha256(data).hexdigest()
        write_json(catalog_path, catalog)
        self.assertEqual(market.refresh()["updates"][0]["status"], "invalid_candidate")
        self.assertFalse(self.evaluations)
        self.assertEqual(self.active_revision(), self.previous)

    def test_gate_rejects_candidate_that_misses_a_required_tool(self):
        rows = fake_rows()
        rows[1]["tools_pass"] = False
        decision = comparison_decision(rows, read_json(EVAL / "eval-plan.json"))
        self.assertFalse(decision["accepted"])
        self.assertEqual(decision["reasons"], ["Candidate tool checks failed: case-0"])

    def test_unknown_usage_cannot_pass_gate(self):
        rows = fake_rows()
        rows[1]["usage"] = "partial"
        decision = comparison_decision(rows, read_json(EVAL / "eval-plan.json"))
        self.assertFalse(decision["accepted"])
        self.assertIn("Incomplete usage; token threshold cannot be verified", decision["reasons"])


def fake_rows():
    return [{"version": version, "case_id": f"case-{number}", "outcome_pass": True,
             "routing_pass_or_na": True, "tools_pass": True, "constraints_pass": True, "error": None, "usage": "complete",
             "input_tokens": 100, "output_tokens": 20} for number in range(5)
            for _ in range(3) for version in ("old", "candidate")]


if __name__ == "__main__":
    unittest.main()
