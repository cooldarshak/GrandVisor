"""Offline browser fixture must include every relative static module dependency.

Keep the server allowlist explicit rather than exposing the repository. A new
receiver module must be added deliberately, with no production files or secrets
served by accident.
"""
import importlib.util
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "cast_browser_pixel_proof_runner", ROOT / "tools/run_cast_browser_pixel_proof.py"
)
RUNNER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RUNNER)
IMPORTS = re.compile(r"""(?m)^\s*(?:import|export)\s+(?:[^\n;]*?\bfrom\s*)?['"]([^'"]+)['"]""")


class CastBrowserFixtureTest(unittest.TestCase):
    def test_static_module_dependencies_are_allowlisted(self):
        allowed = {str((ROOT / name).resolve()) for name in RUNNER.FIXTURE_FILES}
        self.assertEqual(len(allowed), len(RUNNER.FIXTURE_FILES))
        for name in RUNNER.FIXTURE_FILES:
            path = ROOT / name
            self.assertTrue(path.is_file(), name)
            for dep in IMPORTS.findall(path.read_text(encoding="utf-8")):
                self.assertTrue(dep.startswith(("./", "../")), (name, dep))
                target = str((path.parent / dep).resolve())
                self.assertIn(target, allowed, f"{name} imports unserved module {dep}")

    def test_plan_o_module_and_offline_security(self):
        self.assertIn("web/cast/overtake-receiver.mjs", RUNNER.FIXTURE_FILES)
        self.assertIn("connect-src 'none'", (ROOT / "tools/run_cast_browser_pixel_proof.py").read_text())
        self.assertTrue(all(name == "tools/cast_browser_pixel_proof.html" or
                            name.startswith("web/cast/") and name.endswith(".mjs")
                            for name in RUNNER.FIXTURE_FILES))


if __name__ == "__main__":
    unittest.main()
