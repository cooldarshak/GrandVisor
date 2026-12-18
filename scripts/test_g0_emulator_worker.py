import os
import signal
import subprocess
import sys
import unittest
from unittest.mock import patch

from run_g0_emulator_worker import group_alive, retire


@unittest.skipUnless(sys.platform.startswith("linux"), "Linux CI process groups")
class EmulatorRetirementTest(unittest.TestCase):
    def test_acknowledged_shutdown_with_live_process_is_reaped(self):
        proc = subprocess.Popen(
            [sys.executable, "-c",
             "import signal,time;signal.signal(signal.SIGTERM,signal.SIG_IGN);print('ready',flush=True);time.sleep(60)"],
            start_new_session=True, stdout=subprocess.PIPE, text=True)
        try:
            self.assertEqual(proc.stdout.readline().strip(), "ready")
            with patch("run_g0_emulator_worker.run"):
                retire(proc, "unused-adb", os.environ.copy(), grace=0.2)
            self.assertFalse(group_alive(proc.pid))
            self.assertEqual(proc.returncode, -signal.SIGKILL)
        finally:
            if group_alive(proc.pid):
                os.killpg(proc.pid, signal.SIGKILL)
            proc.wait(timeout=5)
            proc.stdout.close()


if __name__ == "__main__":
    unittest.main()
