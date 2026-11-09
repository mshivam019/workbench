from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "assets"))
from opencode_chat import _applied_matches


class AppliedModelTest(unittest.TestCase):
    def test_cli_default_accepts_opencodes_own_default_variant(self):
        applied = {"providerID": "opencode", "id": "flint", "variant": "default"}
        self.assertTrue(_applied_matches(applied, "opencode", "flint", ""))

    def test_cli_default_rejects_a_leftover_explicit_variant(self):
        applied = {"providerID": "opencode", "id": "flint", "variant": "high"}
        self.assertFalse(_applied_matches(applied, "opencode", "flint", ""))

    def test_explicit_variant_must_match(self):
        self.assertTrue(_applied_matches({"providerID": "opencode", "id": "flint", "variant": "low"}, "opencode", "flint", "low"))
        self.assertFalse(_applied_matches({"providerID": "opencode", "id": "flint", "variant": "default"}, "opencode", "flint", "low"))

    def test_other_model_is_rejected(self):
        self.assertFalse(_applied_matches({"providerID": "opencode", "id": "other"}, "opencode", "flint", ""))


if __name__ == "__main__":
    unittest.main()
