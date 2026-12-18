#!/usr/bin/env python3
"""Run the offline receiver proof in real Chromium. No Cast device or F1 login."""
import argparse
import functools
import http.server
import pathlib
import json
import os
import time
import urllib.request
import re
import shutil
import subprocess
import tempfile
import threading

# Never serve the repository, Gradle files, credentials, or user media.
FIXTURE_FILES = (
    "tools/cast_browser_pixel_proof.html",
    "web/cast/cast-scene-controller.mjs",
    "web/cast/receiver-model.mjs",
    "web/cast/timing-receiver.mjs",
    "web/cast/overtake-receiver.mjs",
)
PASS = "PITWALL_BROWSER_CANVAS_PASS"


class OfflineFixtureHandler(http.server.SimpleHTTPRequestHandler):
    def end_headers(self):
        self.send_header("Content-Security-Policy",
                         "default-src 'none'; script-src 'self' 'unsafe-inline'; "
                         "connect-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'; "
                         "base-uri 'none'; form-action 'none'")
        super().end_headers()


def run_cdp_proof(cmd, profile, url):
    """Use local CDP to observe the actual DOM result without waiting for
    Chromium's virtual-time/dump-dom shutdown on repeating receiver tasks."""
    try:
        from websockets.sync.client import connect
    except ImportError as error:
        raise SystemExit("CDP mode requires Python websockets>=14") from error
    # Isolate the fixture browser from the user's profile and network.
    cmd = cmd + ["--disable-gpu", "--remote-debugging-address=127.0.0.1",
                 "--remote-debugging-port=0",
                 "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1", url]
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with tempfile.TemporaryFile(mode="w+t") as logs:
        proc = subprocess.Popen(cmd, stdout=logs, stderr=logs, env={**os.environ,"HOME":profile})
        try:
            until = time.monotonic()+45
            portfile = pathlib.Path(profile)/"DevToolsActivePort"
            while not portfile.exists() and time.monotonic()<until:
                if proc.poll() is not None:
                    raise RuntimeError("browser exited before fixture")
                time.sleep(.1)
            port = int(portfile.read_text().splitlines()[0])
            target = None
            while time.monotonic()<until:
                with opener.open(f"http://127.0.0.1:{port}/json/list",timeout=2) as response:
                    targets=json.load(response)
                target=next((t for t in targets if t["type"]=="page" and t["url"]==url),None)
                if target:
                    break
                time.sleep(.1)
            if target is None:
                raise RuntimeError("offline fixture target not found")
            with connect(target["webSocketDebuggerUrl"],open_timeout=5,proxy=None) as ws:
                serial=0
                while time.monotonic()<until:
                    serial+=1
                    ws.send(json.dumps({"id":serial,"method":"Runtime.evaluate","params":{
                        "expression":'Array.from(document.querySelectorAll("pre#result"), n => n.textContent)',
                        "returnByValue":True}}))
                    response=json.loads(ws.recv(timeout=5))
                    if response.get("id")!=serial:
                        continue
                    values=response.get("result",{}).get("result",{}).get("value")
                    if isinstance(values,list) and values:
                        if len(values)!=1:
                            raise RuntimeError("ambiguous browser result element")
                        value=values[0]
                        if value!="PENDING":
                            if value!=PASS:
                                raise RuntimeError("actual browser result: "+str(value))
                            print(PASS)
                            return
                    time.sleep(.2)
                raise RuntimeError("offline fixture result timed out")
        except (OSError,ValueError,RuntimeError,TimeoutError) as error:
            logs.seek(0)
            raise SystemExit(f"Browser CDP proof failed: {error}\n"+logs.read()[-4000:]) from error
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill();proc.wait()


def run_proof(browser, root, *, ci_offline_no_sandbox=False, local_cdp=False):
    with tempfile.TemporaryDirectory(prefix="pitwall-offline-fixture-") as directory, \
         tempfile.TemporaryDirectory(prefix="pitwall-browser-profile-") as profile:
        served = pathlib.Path(directory)
        for path in FIXTURE_FILES:
            target = served / path
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(root / path, target)
        handler = functools.partial(OfflineFixtureHandler, directory=str(served))
        with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                cmd = [browser, "--headless", "--disable-dev-shm-usage", "--no-first-run",
                       "--disable-background-networking", "--disable-component-update",
                       "--disable-sync", "--no-default-browser-check",
                       "--user-data-dir=" + profile]
                if ci_offline_no_sandbox:
                    # Explicit CI-only opt-in for the hosted Ubuntu runner's
                    # restricted user namespaces. Only the allowlisted local
                    # fixture is served, with no media, secrets or credentials.
                    cmd.append("--no-sandbox")
                url=f"http://127.0.0.1:{server.server_port}/tools/cast_browser_pixel_proof.html"
                if local_cdp:
                    run_cdp_proof(cmd,profile,url)
                    return
                cmd.extend(["--virtual-time-budget=10000","--dump-dom",url])
                try:
                    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
                except subprocess.TimeoutExpired as error:
                    raise SystemExit("Browser proof timed out (60 seconds)") from error
                # Require exactly one actual result element AND a successful
                # exit. The marker in the module text never counts as proof.
                matches = re.findall(r'<pre id="result">(.*?)</pre>', proc.stdout, re.S)
                if proc.returncode != 0 or matches != [PASS]:
                    result = matches[0] if len(matches) == 1 else "missing/ambiguous result element"
                    raise SystemExit(f"Browser proof failed: exit={proc.returncode} result={result}\n"
                                     + proc.stderr[:4000] + "\n" + proc.stderr[-2000:])
                print(PASS)
            finally:
                server.shutdown()
                worker.join(timeout=5)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--browser", help="Path to an existing Chromium or Chrome executable")
    parser.add_argument("--ci-offline-no-sandbox", action="store_true",
                        help="Opt in only on isolated CI runners for the trusted offline fixture")
    parser.add_argument("--local-cdp",action="store_true",help="Observe actual fixture DOM via loopback CDP instead of virtual-time dump-dom")
    args = parser.parse_args()
    browser = args.browser or next((p for name in ("google-chrome", "chromium", "chromium-browser")
                                    if (p := shutil.which(name))), None)
    if not browser:
        raise SystemExit("Chromium/Chrome is required; proof not run")
    root = pathlib.Path(__file__).resolve().parents[1]
    run_proof(browser, root, ci_offline_no_sandbox=args.ci_offline_no_sandbox, local_cdp=args.local_cdp)


if __name__ == "__main__":
    main()
