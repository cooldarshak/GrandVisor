"""Activate a visible GrandVisor Diagnostics action once on a selected debug device.

Use a fresh private output directory. The app stays in charge of playback,
credentials and exit. No retries, settings changes or log clearing.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET
import zipfile

import plan_a31_authority as authority
import plan_a31_evidence as campaign
import plan_a31_ownership as ownership
import plan_a31_player as player
from plan_a31_taps import launches

PACKAGE = "app.grandvisor"
PUBLIC = "/sdcard/Download/Pitwall/Benchmark/PlanR/"
LABELS = {"COMPLETE":"Run complete Plan A2.6 benchmark (20 min)",
          "REMAINING":"Run remaining benchmark tests",
          "QUALIFICATION":"Run A3.1 qualification (up to 10 min)",
          "QUALIFICATION_REMAINING":"Run remaining A3.1 tests",
          "PLAYER":"Compare Media3 and Rust NDK playback"}
SHORT_ACTIONS = {"QUALIFICATION", "QUALIFICATION_REMAINING"}


def campaign_prefix(action):
    return "GrandVisor-A31" if action in SHORT_ACTIONS else "GrandVisor-A22"


def journal_prefix(action):
    return "plan-a31" if action in SHORT_ACTIONS else "plan-a22"


def button(xml, action, *, require_focus=False):
    root = ET.fromstring(xml[xml.index("<hierarchy"):xml.index("</hierarchy>")+12])
    nodes = list(root.iter("node"))
    if require_focus and sum(n.get("focused") == "true" for n in nodes) != 1:
        raise ValueError("Focus the requested GrandVisor Diagnostics action with the TV remote")
    hits = set()
    for node in nodes:
        if (node.get("package") != PACKAGE or node.get("enabled") != "true" or
                (require_focus and node.get("focused") != "true") or
                LABELS[action].casefold() not in
                (node.get("text","").casefold(),node.get("content-desc","").casefold())):
            continue
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",node.get("bounds",""))
        if bounds:
            x,y,r,b = map(int,bounds.groups())
            if x < r and y < b:
                hits.add(((x+r)//2,(y+b)//2))
    if len(hits)!=1:
        if require_focus:
            raise ValueError("Focus the requested GrandVisor Diagnostics action with the TV remote")
        raise ValueError("Open Diagnostics with exactly one enabled requested action visible")
    return hits.pop()


def new_request(events, old_ids, action):
    fresh = [e for e in events if e.get("request") not in old_ids]
    if not fresh:
        return None
    state = launches(fresh)
    if state["requests"]!=1 or state["missingId"] or fresh[0].get("action")!=action:
        raise ValueError("Ambiguous or unrelated admission")
    attempt = state["attempts"][0]
    if attempt["state"]=="INVALID_SEQUENCE":
        raise ValueError("Invalid or incomplete admission history")
    attempt["run"] = fresh[0]["tapElapsedMs"]
    return attempt


def inspect_campaign(directory, attempt, prior, *, installed_apk_sha256=None):
    stem = campaign_prefix(attempt["action"])+"-"+str(attempt["run"])
    path = directory/(stem+".zip")
    report = campaign.read(path)
    if installed_apk_sha256 is not None and report.get("apkSha256") != installed_apk_sha256:
        raise ValueError("Campaign APK differs from installed package")
    if (report.get("run")!=attempt["run"] or report.get("admissionRequest")!=attempt["request"]
            or attempt["state"]!="FINISHED"):
        raise ValueError("ZIP does not belong to this finished request")
    action = attempt["action"]
    if (action in SHORT_ACTIONS) != (report.get("campaignMode") == "QUALIFICATION"):
        raise ValueError("Campaign type mismatch")
    if action in ("COMPLETE", "QUALIFICATION") and (report.get("campaignMode")!=action or
                                                   report.get("originalRun") is not None):
        raise ValueError("A fresh test must not inherit another campaign")
    focused = report.get("focusedFollowUp") is True
    parent = report.get("originalRun")
    if focused and (action != "QUALIFICATION_REMAINING" or
                    report.get("scheduledPairs") != ["A3_METADATA_PAYLOAD_4"] or
                    report.get("plannedContinuityArms") != 2):
        raise ValueError("Focused A3.1 case inventory differs from the requested scope")
    if action in ("REMAINING", "QUALIFICATION_REMAINING") and not (focused and parent is None):
        if type(parent) is not int or not 0 < parent < attempt["run"]:
            raise ValueError("Missing or invalid parent campaign")
    receipt = campaign.read(directory/(stem+"-receipt.json"))
    if report.get("terminalAttempt") != receipt.get("terminalAttempt"):
        raise ValueError("Wrong publication attempt")
    report["terminalArchiveReceipt"] = receipt
    campaign.bind_completion(report,campaign.read(directory/(stem+"-completion.json")))
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream,"sha256").hexdigest()
    result = campaign.audit(report,archive_sha256=digest,prior=prior)
    checked = dict(launch=attempt,publicationAndExit=all(result["gates"][k] for k in
                   ("publication","cleanupReturnAndNotification","stopped")),audit=result)
    if action in SHORT_ACTIONS:
        checked["ownershipAudit"] = {
            "receiptAudit": authority.check_runtime(authority.load_manifest(), [path],
                                                    apk_sha256=installed_apk_sha256),
            "windowAudit": ownership.audit(report),
        }
    return checked


def recovery_state(checkpoint, terminal, attempt, digest):
    report = checkpoint.get("report") or {}
    same = (isinstance(report.get("sourceSha"),str) and
            re.fullmatch("[a-f0-9]{40}",report["sourceSha"]) is not None and
            type(report.get("run")) is int and report.get("admissionRequest")==attempt["request"] and
            report.get("run")==attempt["run"] and report.get("apkSha256")==digest)
    state = dict(currentCheckpoint=same, canInspectResume=False, publicationConfirmed=False)
    if not same:
        return state
    scope = report.get("resumeScope") or {}
    state.update(lastStage=report.get("lastStage"),checkpointResult=report.get("result"),
                 savedPairCount=len(report.get("sealedPairReceipts") or []),
                 canInspectResume=report.get("resumeSchema")==31 and scope.get("apkSha256")==digest and
                 scope.get("sourceSha")==report.get("sourceSha") and bool(scope.get("sourceSha")))
    if (report.get("terminalAttempt") and terminal.get("terminalAttempt")==report["terminalAttempt"] and
            all(terminal.get(k)==report[k] for k in ("run","apkSha256","sourceSha")) and
            terminal.get("terminalPhase")=="FINISHED"):
        state.update(terminalResult=terminal.get("result"),
                     publicationConfirmed=all(terminal.get(k) is True for k in
                        ("checkpointSaved","zipPublished","archiveReadbackVerified","terminalReceiptSaved",
                         "publicReceiptSaved","publicCompletionSaved")))
    return state


class Device:
    def __init__(self, serial):
        if not serial.strip():
            raise ValueError("Select one Android serial")
        self.command = ["adb","-s",serial]

    def shell(self,*args):
        tty = "-tt" if args[0]=="uiautomator" else "-T"
        return subprocess.run(self.command+["shell",tty,*args],check=True,capture_output=True,
                              timeout=20,text=True).stdout.strip()

    def process(self):
        result = self.shell("pidof",PACKAGE,"||","true")
        return int(result) if result.isdigit() and int(result)>0 else None

    def apk(self):
        path = self.shell("pm","path",PACKAGE)
        match = re.fullmatch(r"package:(/data/app/[a-zA-Z0-9_+=./~-]+/base[.]apk)",path)
        if not match:
            raise ValueError("Expected a single installed GrandVisor APK")
        digest = self.shell("sha256sum",match[1]).split()[0]
        if not re.fullmatch("[0-9a-f]{64}",digest):
            raise ValueError("Missing package digest")
        return digest

    def journal(self, action):
        name = "a23-last" if action=="PLAYER" else "plan-a22-admission"
        return self.private_json(name)

    def private_json(self,name):
        if name not in ("a23-last","plan-a22-admission","plan-a22-terminal","plan-a22-last",
                        "plan-a31-terminal","plan-a31-last"):
            raise ValueError("Unsupported diagnostic file")
        path = "files/"+name+".json"
        if self.shell("run-as",PACKAGE,"ls","files").splitlines().count(name+".json")==0:
            return {}
        return json.loads(self.shell("run-as",PACKAGE,"cat",path))

    def recovery(self,attempt,digest):
        try:
            prefix = journal_prefix(attempt["action"])
            checkpoint = self.private_json(prefix+"-last")
            terminal = self.private_json(prefix+"-terminal")
            return recovery_state(checkpoint,terminal,attempt,digest)
        except (ValueError,TypeError,AttributeError,subprocess.SubprocessError):
            return dict(currentCheckpoint=False,publicationConfirmed=False,reason="UNREADABLE_JOURNAL")

    def files(self):
        # Missing directory on a new installation is normal.
        root = PUBLIC.rstrip("/")
        return set(self.shell("if","[","-d",root,"];","then","ls","-1",root,";","fi").splitlines())

    def pull(self,name,directory):
        path = directory/name
        subprocess.run(self.command+["pull",PUBLIC+name,str(path)],timeout=90,check=True,capture_output=True)
        if name.endswith(".zip"):
            with zipfile.ZipFile(path) as archive:
                if archive.testzip() is not None:
                    raise ValueError("Damaged result archive")
        return path


def run(device, action, directory, prior, *, dpad=False, expected_apk_sha256=None):
    if expected_apk_sha256 is not None and not re.fullmatch("[0-9a-f]{64}", expected_apk_sha256):
        raise ValueError("Expected APK SHA-256 must be 64 lowercase hexadecimal characters")
    digest = device.apk()
    if expected_apk_sha256 is not None and digest != expected_apk_sha256:
        raise ValueError("Installed GrandVisor APK differs from the requested candidate")
    old = device.journal(action)
    previous = device.files()
    xy = button(device.shell("uiautomator","dump","/dev/tty"), action, require_focus=dpad)
    focus = device.shell("dumpsys","window","windows")
    if not re.search(r"mCurrentFocus=.*\sapp\.grandvisor/",focus):
        raise ValueError("GrandVisor lost foreground before input")
    process = device.process()
    if process is None:
        raise ValueError("No single foreground GrandVisor process")
    start = time.monotonic()
    if dpad:
        device.shell("input", "keyevent", "KEYCODE_DPAD_CENTER")
    else:
        device.shell("input","tap",*map(str,xy))
    old_ids = {e["request"] for e in old.get("events",[])}
    attempt = None
    token = None
    timeout = 1800 if action == "PLAYER" else 640 if action in SHORT_ACTIONS else 1240
    while time.monotonic()-start < timeout:
        record = device.journal(action)
        if action=="PLAYER":
            candidate = record.get("token")
            if candidate and candidate!=old.get("token"):
                if token and token!=candidate:
                    raise ValueError("Another player comparison replaced the active request")
                token = candidate
                if record.get("result") in ("INCOMPLETE","COMPLETE_SCREEN_ONLY","COMPLETE_WITH_UNVERIFIED_PAIRS"):
                    names = [n for n in device.files()-previous if re.fullmatch(r"GrandVisor-A23-player-\d+\.zip",n)]
                    if len(names)>1:
                        raise ValueError("Multiple new comparison archives")
                    if names:
                        report = campaign.read(device.pull(names[0],directory))
                        if (report.get("token")!=token or report.get("apkSha256")!=digest or
                                report.get("result")!=record.get("result")):
                            raise ValueError("Stale player archive or changed APK")
                        result = player.audit(report,prior)
                        return dict(publicationAndExit=result["principalVideoCoverage"]["released"],
                                    workerResult=record.get("result"),audit=result)
        else:
            attempt = new_request(record.get("events",[]),old_ids,action)
            if (not attempt or attempt["state"]=="NO_TERMINAL_EVENT") and device.process()!=process:
                return dict(launch=attempt,publicationAndExit=False,reason="PROCESS_EXIT_OR_REPLACEMENT",
                            recovery=device.recovery(attempt,digest) if attempt else None)
            if attempt:
                if attempt["state"]=="BLOCKED":
                    return dict(launch=attempt,publicationAndExit=False)
                if attempt["state"]=="FINISHED":
                    stem = campaign_prefix(action)+"-"+str(attempt["run"])
                    recovery = device.recovery(attempt,digest)
                    files = device.files()-previous
                    for suffix in (".zip","-receipt.json","-completion.json"):
                        if stem+suffix not in files:
                            return dict(launch=attempt,publicationAndExit=False,missing=stem+suffix,recovery=recovery)
                        try:
                            device.pull(stem+suffix,directory)
                        except (ValueError,zipfile.BadZipFile,subprocess.SubprocessError):
                            return dict(launch=attempt,publicationAndExit=False,unreadable=stem+suffix,recovery=recovery)
                    final = campaign.read(directory/(stem+"-completion.json"))
                    result = inspect_campaign(directory,attempt,prior,installed_apk_sha256=digest)
                    result["recovery"] = recovery
                    result["publicationAndExit"] &= (recovery["publicationConfirmed"] and
                        recovery.get("terminalResult")==final.get("result") and
                        device.private_json(journal_prefix(action)+"-terminal")==dict(final,publicCompletionSaved=True))
                    return result
            elif time.monotonic()-start > 12:
                return dict(publicationAndExit=False,reason="NO_SAVED_ADMISSION")
        time.sleep(2)
    return dict(publicationAndExit=False,reason="WATCH_TIMEOUT",launch=attempt,
                recovery=device.recovery(attempt,digest) if attempt else None)


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial",required=True)
    parser.add_argument("--action",required=True,choices=LABELS)
    parser.add_argument("--output",required=True,type=Path)
    parser.add_argument("--prior",action="append",default=[])
    parser.add_argument("--dpad", action="store_true", help="Send D-pad Center to the focused Diagnostics action")
    parser.add_argument("--apk-sha256", help="Check the installed APK against this candidate digest before input")
    args=parser.parse_args()
    args.output.mkdir(mode=0o700,parents=True,exist_ok=False)
    result=run(Device(args.serial),args.action,args.output,[campaign.read(path) for path in args.prior],
               dpad=args.dpad, expected_apk_sha256=args.apk_sha256)
    result["hostLaunchInput"] = "ADB_DPAD_CENTER" if args.dpad else "ADB_TOUCH_TAP"
    (args.output/"audit.json").write_text(json.dumps(result,indent=2,allow_nan=False))
    print("Publication and exit observed" if result["publicationAndExit"] else "Publication or exit unverified",
          "— see audit.json for coverage and verdicts")
    raise SystemExit(0 if result["publicationAndExit"] else 1)
