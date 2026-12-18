"""Regression tests for provisioning on a fresh runner without FFmpeg."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().with_name("ci_ffmpeg.sh")


class FfmpegProvisioningTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.env = dict(os.environ, RUNNER_TEMP=str(self.root),
                        GITHUB_PATH=str(self.root / "github-path"),
                        PATH=f"{self.bin}:/usr/bin:/bin")
        self.env.pop("FFMPEG_TEST_FAIL", None)
        self.env.pop("FFMPEG_TEST_SHADOW", None)
        self.tool("ffmpeg", """#!/bin/bash
[[ -f "$RUNNER_TEMP/ready" ]] || exit 127
case "$*" in
  *-decoders*) echo 'hevc' ;;
  *-encoders*) printf 'libx264\\nlibx265\\n' ;;
  *-filters*) echo 'drawtext' ;;
  *-version*) echo 'fixture ffmpeg version' ;;
esac
""")
        self.tool("ffprobe", """#!/bin/bash
[[ -f "$RUNNER_TEMP/ready" ]] && echo 'fixture ffprobe version'
""")
        self.tool("sudo", """#!/bin/bash
printf '%s\\n' "$*" >> "$RUNNER_TEMP/apt.log"
[[ -z "${FFMPEG_TEST_FAIL:-}" ]] || exit 23
if [[ "$*" == *" install "* && -z "${FFMPEG_TEST_SHADOW:-}" ]]; then touch "$RUNNER_TEMP/ready"; fi
""")

    def tool(self, name, contents):
        p = self.bin / name
        p.write_text(contents)
        p.chmod(0o755)

    def run_script(self):
        return subprocess.run(["/bin/bash", str(SCRIPT)], env=self.env,
                              capture_output=True, text=True, timeout=15)

    def test_fresh_runner_uses_signed_package_install(self):
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = (self.root / "apt.log").read_text().splitlines()
        self.assertEqual(len(calls), 2)
        self.assertIn("Acquire::Retries=3", calls[0])
        self.assertTrue(calls[0].endswith(" update"))
        self.assertTrue(calls[1].endswith(" install -y --no-install-recommends ffmpeg"))
        self.assertEqual((self.root / "ffmpeg-version.txt").read_text(),
                         "fixture ffmpeg version\n")

    def test_ready_runner_does_not_access_package_network(self):
        (self.root / "ready").touch()
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse((self.root / "apt.log").exists())

    @unittest.skipUnless(Path("/usr/bin/ffmpeg").is_file() and Path("/usr/bin/ffprobe").is_file(),
                         "distribution binaries not available on this host")
    def test_shadowed_distribution_binaries_add_only_tool_directory(self):
        self.env["FFMPEG_TEST_SHADOW"] = "1"
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        tools_dir = self.root / "pitwall-ffmpeg-bin"
        self.assertEqual((self.root / "github-path").read_text(), f"{tools_dir}\n")
        self.assertEqual((tools_dir / "ffmpeg").resolve(), Path("/usr/bin/ffmpeg").resolve())
        self.assertEqual((tools_dir / "ffprobe").resolve(), Path("/usr/bin/ffprobe").resolve())

    def test_package_repository_failure_is_not_reported_as_success(self):
        self.env["FFMPEG_TEST_FAIL"] = "1"
        result = self.run_script()
        self.assertEqual(result.returncode, 23)
        self.assertFalse((self.root / "ffmpeg-version.txt").exists())


if __name__ == "__main__":
    unittest.main()
