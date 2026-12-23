"""Install the requested Android SDK packages with bounded download retries."""

import os
import subprocess
import sys
import time


def run_install(args, env, timeout):
    return subprocess.run(args, env=env, timeout=timeout, check=True)


def install_sdk(packages, env, runner=run_install, pause=time.sleep):
    """Retry package acquisition only. Leave build and test failures visible."""
    for attempt in range(1, 4):
        try:
            runner(["sdkmanager", "--install", *packages], env, 240)
            return
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            if attempt == 3:
                raise
            print(f"ANDROID_SDK_INSTALL_RETRY attempt={attempt + 1}", flush=True)
            pause(5 * attempt)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit("Supply at least one Android SDK package name")
    install_sdk(sys.argv[1:], os.environ)
