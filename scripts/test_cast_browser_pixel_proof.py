"""Test the real browser gate's process, restricted HTTP scope and fail-closed result."""
import contextlib
import io
import pathlib
import subprocess
import sys
import tempfile
import unittest
import urllib.error
import urllib.request
from unittest.mock import patch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "tools"))
from run_cast_browser_pixel_proof import FIXTURE_FILES, PASS, run_proof


class BrowserPixelProofGateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = pathlib.Path(self.tmp.name)
        for path in FIXTURE_FILES:
            f = self.root / path
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(path)
        (self.root / "keystore.properties").write_text("fixture-private")

    def test_explicit_ci_flag_and_only_allowlisted_files_are_served(self):
        def browser(cmd, **kwargs):
            self.assertIn("--no-sandbox",cmd)
            self.assertEqual(60,kwargs["timeout"])
            self.assertIn("--disable-background-networking",cmd)
            url = cmd[-1]
            with urllib.request.urlopen(url,timeout=5) as response:
                self.assertEqual(FIXTURE_FILES[0],response.read().decode())
                self.assertIn("connect-src 'none'",response.headers["Content-Security-Policy"])
            with self.assertRaises(urllib.error.HTTPError) as denied:
                urllib.request.urlopen(url.rsplit("/tools/",1)[0]+"/keystore.properties",timeout=5)
            self.assertEqual(404,denied.exception.code)
            return subprocess.CompletedProcess(cmd,0,f'<pre id="result">{PASS}</pre>',"")
        with patch("run_cast_browser_pixel_proof.subprocess.run",side_effect=browser), contextlib.redirect_stdout(io.StringIO()) as out:
            run_proof("chrome",self.root,ci_offline_no_sandbox=True)
        self.assertEqual(PASS,out.getvalue().strip())

    def test_cdp_mode_still_uses_same_allowlisted_offline_fixture(self):
        def cdp(cmd,profile,url):
            self.assertNotIn("--no-sandbox",cmd)
            self.assertNotIn("--dump-dom",cmd)
            with urllib.request.urlopen(url,timeout=5) as response:
                self.assertEqual(FIXTURE_FILES[0],response.read().decode())
                self.assertIn("connect-src 'none'",response.headers["Content-Security-Policy"])
            with self.assertRaises(urllib.error.HTTPError):
                urllib.request.urlopen(url.rsplit("/tools/",1)[0]+"/keystore.properties",timeout=5)
        with patch("run_cast_browser_pixel_proof.run_cdp_proof",side_effect=cdp) as proof:
            run_proof("chrome",self.root,local_cdp=True)
            proof.assert_called_once()

    def test_default_retains_sandbox_and_negative_results_fail(self):
        for code,dom in (
            (1,f'<pre id="result">{PASS}</pre>'),
            (0,f'<script>const marker="{PASS}"</script><pre id="result">PENDING</pre>'),
            (0,f'<pre id="result">{PASS}</pre><pre id="result">{PASS}</pre>'),
            (0,'<pre id="result">PITWALL_BROWSER_CANVAS_FAIL</pre>'),
        ):
            with self.subTest(code=code,dom=dom):
                def browser(cmd,**kwargs):
                    self.assertNotIn("--no-sandbox",cmd)
                    return subprocess.CompletedProcess(cmd,code,dom,"browser diagnostic")
                with patch("run_cast_browser_pixel_proof.subprocess.run",side_effect=browser):
                    with self.assertRaisesRegex(SystemExit,"Browser proof failed"):
                        run_proof("chrome",self.root)

    def test_timeout_fails(self):
        with patch("run_cast_browser_pixel_proof.subprocess.run",side_effect=subprocess.TimeoutExpired("chrome",60)):
            with self.assertRaisesRegex(SystemExit,"timed out"):
                run_proof("chrome",self.root)
