import importlib.util
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec=importlib.util.spec_from_file_location("overlay_fixture",Path(__file__).resolve().parents[1]/"tools/generate_overlay_50fps_fixture.py")
fixture=importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)

class OverlayCacheTests(unittest.TestCase):
    def test_cache_requires_matching_revalidated_metadata(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/"pitwall_overlay_50fps.mp4"
            meta={"fps":50,"sha256":"exact","packets":2600}
            path.with_suffix(".mp4.json").write_text(json.dumps(meta))
            with patch.object(fixture,"verify",return_value=meta) as verify:
                fixture.verify_cached(path,50)
                verify.assert_called_once_with(path,50)
            with patch.object(fixture,"verify",return_value=dict(meta,sha256="changed")):
                with self.assertRaisesRegex(ValueError,"identity mismatch"):
                    fixture.verify_cached(path,50)
            path.with_suffix(".mp4.json").unlink()
            with self.assertRaises(FileNotFoundError):
                fixture.verify_cached(path,50)
