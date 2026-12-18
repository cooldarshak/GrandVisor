#!/usr/bin/env python3
"""Replay the owner-reviewed physical memory bundle before official signing.

The closed labelled issue pins the baseline run and repository asset digest.
The workflow independently downloads both successful debug APK artifacts.
This is an additional gate, never a replacement for the existing 16 gates.
"""
import argparse
import hashlib
import json
import re
import stat
import sys
import tempfile
import zipfile
from pathlib import Path, PurePosixPath

from pitwall_memory_gate import evaluate, evaluate_run, inspect_atlas_log, require, SHA, DIGEST, SIZE, LOWER, artifact, read_samples

MAX_BUNDLE_BYTES = 512 * 1024 * 1024
MAX_FILES = 4096


def metadata(body):
    def field(label, pattern):
        rows = re.findall(r"^" + re.escape(label) + r":\s*([^\r\n]+)$", body, re.M)
        require(len(rows) == 1 and re.fullmatch(pattern, rows[0].strip()),
                "Missing or invalid " + label)
        return rows[0].strip()
    return {
        "baseline_run": field("Memory baseline debug run", r"[1-9][0-9]*"),
        "baseline_commit": field("Memory baseline commit", r"[0-9a-f]{40}"),
        "asset_id": field("Memory evidence asset ID", r"[1-9][0-9]*"),
        "bundle_sha256": field("Memory evidence SHA256", r"[0-9a-f]{64}"),
    }


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def apk_digest(folder):
    apks = list(folder.rglob("*.apk"))
    require(len(apks) == 1 and apks[0].is_file(), "Expected one exact debug APK")
    return digest(apks[0])


def extract_bundle(bundle, root):
    require(0 < bundle.stat().st_size <= MAX_BUNDLE_BYTES, "Invalid compressed evidence size")
    with zipfile.ZipFile(bundle) as archive:
        infos = archive.infolist()
        require(0 < len(infos) <= MAX_FILES and
                sum(i.file_size for i in infos) <= MAX_BUNDLE_BYTES,
                "Evidence bundle exceeds bounded extraction budget")
        names = set()
        for item in infos:
            path = PurePosixPath(item.filename)
            mode = item.external_attr >> 16
            require(not path.is_absolute() and ".." not in path.parts and
                    "\\" not in item.filename and path.parts and
                    not stat.S_ISLNK(mode) and not item.flag_bits & 1,
                    "Unsafe evidence archive member")
            name = str(path)
            require(name not in names, "Duplicate evidence member")
            names.add(name)
            dest = root.joinpath(*path.parts)
            if item.is_dir():
                dest.mkdir(parents=True, exist_ok=True)
            else:
                dest.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(item) as source, dest.open("xb") as target:
                    while chunk := source.read(1024 * 1024):
                        target.write(chunk)


def verify_capture_binding(run, root):
    """Require actual shell capture files in addition to operator manifest.
    This is integrity/provenance validation, not cryptographic device attestation.
    An unprofiled interval cannot prove physical frame identity by itself.
    """
    binding = run.get("capture_binding")
    require(isinstance(binding, dict) and binding.get("version") == 1,
            "Missing versioned raw Android capture binding")
    def read(name):
        return artifact(root, binding[name]).read_text(encoding="utf-8")
    manifest = read("shell_manifest")
    fields = {}
    for line in manifest.splitlines():
        key, sep, value = line.partition("=")
        require(sep and key and key not in fields, "Malformed or duplicate shell capture field")
        fields[key] = value
    pid = str(run["pid"])
    required = {"mode": "memory", "package": "app.grandvisor",
                "pid": pid, "end_pid": pid, "start_status": "UNPROFILED",
                "stop_status": "UNPROFILED", "export_status": "0"}
    require(all(fields.get(k) == v for k, v in required.items()),
            "Capture is not a successful same-process unprofiled export")
    label = fields.get("label", "")
    require(re.fullmatch(r"[a-zA-Z0-9_-]+", label) and fields.get("key") == f"pitwall-{label}-{pid}",
            "Invalid shell capture identity")
    def uint(key):
        value = fields.get(key, "")
        require(re.fullmatch(r"[0-9]+", value), "Missing raw capture clock: " + key)
        return int(value)
    begin, end = uint("start_uptime_ms"), uint("end_uptime_ms")
    require(uint("end_epoch") >= uint("start_epoch") and begin < end,
            "Invalid capture clock interval")
    # Verify the actual raw /proc/uptime files rather than trust a typed integer.
    def uptime(name, expected):
        raw = read(name).split()
        require(len(raw) == 2 and all(re.fullmatch(r"[0-9]+\.[0-9]+", x) for x in raw),
                "Invalid raw uptime observation")
        from decimal import Decimal
        require(abs(Decimal(raw[0])*1000 - expected) <= 1,
                "Raw uptime does not match capture manifest")
    uptime("uptime_start", begin)
    uptime("uptime_end", end)
    require(begin <= run["idle_ms"][0] < run["active_ms"][0] and
            run["terminal_stop_ms"] + 150000 <= end,
            "Measured intervals are outside the actual capture")
    require(read("firmware").strip() == run["scenario"]["firmware"] and
            read("device_model").strip() == run["scenario"]["device"],
            "Capture hardware/firmware mismatch")
    def apk(name):
        value = read(name).strip()
        match = re.fullmatch(r"([0-9a-f]{64})[ \t]+(\S+)", value)
        require(match is not None, "Missing installed APK hash")
        return match.groups()
    first, last = apk("apk_start"), apk("apk_end")
    require(first == last and first[0] == run["apk_sha256"],
            "Installed APK differs from measured build or changed during capture")
    rows = read_samples(artifact(root, run["memory_log"]), run["pid"])
    # App exports may contain earlier history; require actual observed rows
    # inside this shell capture, not a PID-only claim or synthetic sample count.
    inside = [r for r in rows if begin <= r["uptimeMs"] <= end]
    require(inside and inside[0]["uptimeMs"] <= run["idle_ms"][0] + 10000 and
            inside[-1]["uptimeMs"] >= run["terminal_stop_ms"] + 140000,
            "Raw app memory samples do not cover capture interval")
    return binding["shell_manifest"]["sha256"]


def require_capture_bindings(manifest, root):
    seen = set()
    for pair in manifest["pairs"]:
        for run in (pair["baseline"], pair["candidate"]):
            identity = verify_capture_binding(run, root)
            require(identity not in seen, "Reused raw capture manifest")
            seen.add(identity)


def evaluate_atlas_trial(manifest, root):
    """Strict separate M75 paired comparison. Never grants release/promotion:
    actual frame presentation and whole-device allocation remain independent.
    Only clear, local, single-decoder trials with a smaller coded atlas.
    """
    require(manifest.get("schema_version") == 1 and manifest.get("evidence_scope") == "PHYSICAL_ANDROID"
            and manifest.get("atlas_experiment") == {"variable":"coded_geometry","scope":"CLEAR_LOCAL_ONLY"},
            "Explicit physical clear-local coded-geometry experiment required")
    pairs = manifest["pairs"]
    require(isinstance(pairs,list) and pairs, "No geometry trial pairs")
    identities = tuple(manifest.get(k,"") for k in
        ("baseline_commit","baseline_apk_sha256","candidate_commit","candidate_apk_sha256"))
    require(all(isinstance(x,str) for x in identities) and SHA.fullmatch(identities[0])
            and DIGEST.fullmatch(identities[1]) and SHA.fullmatch(identities[2])
            and DIGEST.fullmatch(identities[3]), "Missing exact trial APK identities")
    same_apk = identities[:2] == identities[2:]
    require(same_apk or (identities[0] != identities[2] and identities[1] != identities[3]),
            "Inconsistent trial commit/APK identity")
    require_capture_bindings(manifest,root)
    used_logs, used_presentations, used_atlas = set(), set(), set()
    groups = {}

    def actual(run, candidate):
        scenario = run["scenario"]
        require(scenario["delivery"] in ("PHONE","ANDROID_TV") and scenario["protection"] == "CLEAR_HEVC"
                and scenario["decoder_mode"] == "SINGLE" and scenario["feed_count"] in (4,8),
                "Geometry trial is only four/eight local clear single-decoder")
        ids, qualities = scenario.get("selected_feed_ids"),scenario.get("selected_qualities")
        require(isinstance(ids,list) and isinstance(qualities,list)
                and len(ids)==len(qualities)==scenario["feed_count"]
                and all(isinstance(x,str) and x for x in ids+qualities)
                and len(set(ids))==len(ids), "Exact operator-selected feed and quality identities required")
        require(type(run.get("atlas_session")) is int and run["atlas_session"]>0
                and isinstance(run.get("coded_geometry"),str) and SIZE.fullmatch(run["coded_geometry"]),
                "Missing declared per-run atlas session/geometry")
        logs=run.get("atlas_logs")
        require(isinstance(logs,list) and 1<=len(logs)<=64, "Missing raw atlas diagnostic logs")
        for log in logs:
            require(log["sha256"] not in used_atlas, "Reused atlas evidence")
            used_atlas.add(log["sha256"])
        inventory=inspect_atlas_log([artifact(root,x) for x in logs],run["pid"])
        publications=[x for x in inventory["observations"] if x["event"]=="ARCHIVE_VOD_ATLAS"]
        codec_events=[x for x in inventory["observations"] if x["event"]=="CODEC_ATLAS_CONFIGURED"]
        bindings=inventory["clear_codec_bindings"]
        # A same-APK experiment starts with a verified ordinary atlas on BOTH
        # sides, then restarts via the explicit A/B action. Exactly two
        # publications/adapter creations, no unbound third restart or reuse.
        count=2 if same_apk else 1
        require(len(publications)==len(bindings)==len(codec_events)==count
                and all(x["count"]==1 for x in publications+codec_events),
                "No unambiguous actual codec/atlas binding")
        begin,end=run["idle_ms"][1],run["active_ms"][0]
        def bound(publication):
            pub=publication["fields"]
            session=pub["publication"]["session"]
            matches=[x for x in bindings if x["session"]==session]
            codecs=[x["fields"] for x in codec_events if int(x["fields"]["atlasSession"])==session]
            require(len(matches)==len(codecs)==1, "No unambiguous actual codec/atlas binding")
            match,codec=matches[0],codecs[0]
            require(pub["atlasCoded"]==match["coded"]
                    and int(pub["feeds"])==scenario["feed_count"]
                    and codec["hardware"]=="true" and codec["codec"]==scenario["codec"],
                    "Declared trial does not match actual selected hardware codec/atlas")
            require(begin<=match["publication_elapsed_ms"]<=match["codec_elapsed_ms"]<=end,
                    "Atlas/codec creation not bound to this raw trial startup interval")
            source_sets=pub.get("sourceParameterSets","").split(",")
            require(len(source_sets)==scenario["feed_count"] and all(DIGEST.fullmatch(x) for x in source_sets)
                    and pub.get("sourceCoding"), "Missing exact clear source parameter-set/coding identities")
            return ({"coded":pub["atlasCoded"],"area":int(pub["decodedPixels"]),
                    "source_geometry":pub["sourceGeometry"],"source_parameter_sets":source_sets,
                    "source_coding":pub["sourceCoding"],"rate":pub["atlasRate"],"codec":codec["codec"],
                    "canonical":codec["canonical"],"output_parameter_sets":pub["atlasParameterSets"]},
                    pub,match)
        ordered=sorted((bound(x) for x in publications),key=lambda x:x[2]["publication_elapsed_ms"])
        final,pub,match=ordered[-1]
        require(match["session"]==run["atlas_session"] and final["coded"]==run["coded_geometry"],
                "Declared trial does not match actual selected hardware codec/atlas")
        if same_apk:
            warm,warm_pub,warm_match=ordered[0]
            require(warm_match["session"]!=match["session"] and
                    warm_match["codec_elapsed_ms"]<match["publication_elapsed_ms"],
                    "Trial replacement did not follow the ordinary codec startup")
            require(warm_pub.get("compactTrial")=="false" and
                    pub.get("compactTrial")==str(candidate).lower(),
                    "Actual compact A/B setting not verified")
            for field in ("source_geometry","source_parameter_sets","source_coding","rate","codec","canonical"):
                require(warm[field]==final[field], "Warm baseline changed actual "+field)
            if candidate:
                require(warm["area"]>final["area"] and warm["output_parameter_sets"]!=final["output_parameter_sets"],
                        "Compact trial did not reduce the warm baseline")
            else:
                require(warm==final, "Ordinary A/B restart changed the baseline atlas")
            return final,warm
        return final,None

    for pair in pairs:
        a,b=pair["baseline"],pair["candidate"]
        require(a["scenario"]==b["scenario"], "Geometry trial changed a nonexperimental scenario field")
        require((a["commit"],a["apk_sha256"],b["commit"],b["apk_sha256"])==identities,
                "Geometry trial APK identity mismatch")
        for run in (a,b):
            for key,seen in (("memory_log",used_logs),("presentation_evidence",used_presentations)):
                digest=run[key]["sha256"]
                require(digest not in seen,"Reused geometry trial "+key)
                seen.add(digest)
        before,warm_a=actual(a,False)
        after,warm_b=actual(b,True)
        if same_apk:
            require(warm_a==warm_b==before, "Same-APK trials used different warm baselines")
        for field in ("source_geometry","source_parameter_sets","source_coding","rate","codec","canonical"):
            require(before[field]==after[field], "Geometry trial changed actual "+field)
        require(after["area"]<before["area"] and after["coded"]!=before["coded"]
                and before["output_parameter_sets"]!=after["output_parameter_sets"],
                "No actual smaller atlas with distinct coded parameter sets")
        baseline,candidate=evaluate_run(a,root),evaluate_run(b,root,candidate=True)
        key=json.dumps({"scenario":a["scenario"],"actual_baseline":before,"actual_candidate":after},
                       sort_keys=True,separators=(",",":"),allow_nan=False)
        group=groups.setdefault(key,[])
        group.append({"baseline":baseline,"candidate":candidate})
    reports=[]
    import statistics
    for key,rows in groups.items():
        require(len(rows)>=3,"Three independent matched geometry pairs required")
        identity=json.loads(key)
        issues=[]
        for row in rows:
            a,b=row["baseline"],row["candidate"]
            for metric in (*LOWER,"pss_peak_mib","graphics_peak_mib","graphics_residual_mib"):
                if b[metric]>a[metric]+max(5,a[metric]*.02):
                    issues.append(metric+" paired repetition regressed")
            # Do not promote a coded-area-only win: every pair must show
            # measured total PSS improvement beyond the existing noise band.
            if a["pss_peak_mib"]-b["pss_peak_mib"]<=max(5,a["pss_peak_mib"]*.02):
                issues.append("No repeatable total PSS peak benefit beyond noise")
        reports.append({**identity,"pairs":len(rows),"paired_results":rows,
                        "median_pss_peak_delta_mib":statistics.median(
                            x["candidate"]["pss_peak_mib"]-x["baseline"]["pss_peak_mib"] for x in rows),
                        "issues":sorted(set(issues))})
    return {"scope":"GEOMETRY_EXPERIMENT_DIAGNOSTIC_COMPARISON","physical_release":"NOT_ELIGIBLE",
            "promotion":"PHYSICAL_PRESENTATION_AND_OWNER_ACCEPTANCE_REQUIRED",
            "trial_mode":"SAME_APK_AB" if same_apk else "DISTINCT_APK",
            "routes":reports,"issues":sum(bool(x["issues"]) for x in reports)}


def require_matrix(report):
    routes = [r["scenario"] for r in report["routes"]]
    for delivery in ("PHONE", "ANDROID_TV"):
        for mode in ("SINGLE", "MULTIPLE"):
            for protection in ("CLEAR_HEVC", "WIDEVINE_HEVC"):
                require(any(r["delivery"] == delivery and r["decoder_mode"] == mode
                            and r["protection"] == protection for r in routes),
                        f"Missing paired route {delivery}/{mode}/{protection}")
    for delivery in ("GOOGLE_CAST", "PITWALL_CAST"):
        for screen in ("ON", "OFF"):
            for multiple in (False, True):
                require(any(r["delivery"] == delivery and r["screen_state"] == screen
                            and (r["feed_count"] > 1) == multiple and r["overlay"] == "BOTH"
                            and r["protection"] == "CLEAR_HEVC" and r["speed"] == 1
                            for r in routes), f"Missing paired clear overlay Cast route {delivery}/{screen}/multi={multiple}")
    # Four-feed and eight-feed runs are distinct memory workloads. Do not
    # substitute a generic multi-feed route or apply the four-feed absolute
    # target to eight feeds. Each route must already pass its own paired gate.
    for feeds in (4, 8):
        require(any(r["delivery"] == "PHONE" and r["device"] == "SM-S908E" and
                    r["feed_count"] == feeds and r["decoder_mode"] == "SINGLE" and
                    r["protection"] == "CLEAR_HEVC" and r["overlay"] == "BOTH" and
                    r["speed"] == 1 for r in routes),
                f"Missing S22 separate paired {feeds}-feed workload")
    # Protected pixels never need to enter an unprotected baked encoder.
    require(any(r["delivery"] == "PITWALL_CAST" and r["protection"] == "WIDEVINE_HEVC"
                and r["overlay"] == "BOTH" for r in routes), "Missing protected native Pitwall Cast evidence")
    for delivery in ("PHONE", "ANDROID_TV"):
        for multiple in (False, True):
            for overlay in ("OFF", "BOTH"):
                require(any(r["delivery"] == delivery and (r["feed_count"] > 1) == multiple
                            and r["overlay"] == overlay and r["speed"] == 1 for r in routes),
                        f"Missing paired local route {delivery}/{overlay}/multi={multiple}")
    # Require the complete local TCL Software DRM ON cross-combinations,
    # not disjoint rows that individually satisfy a dimension of the matrix.
    for mode in ("SINGLE", "MULTIPLE"):
        for protection in ("CLEAR_HEVC", "WIDEVINE_HEVC"):
            for multiple in (False, True):
                for overlay in ("OFF", "MAP", "TOWER", "BOTH"):
                    require(any(r["delivery"] == "ANDROID_TV" and r["software_drm"] is True and
                                r["decoder_mode"] == mode and r["protection"] == protection and
                                (r["feed_count"] > 1) == multiple and r["overlay"] == overlay and
                                r["speed"] == 1 for r in routes),
                            f"Missing paired TV Software DRM ON {mode}/{protection}/multi={multiple}/{overlay}")
    for speed in (1, 1.5):
        for overlay in ("OFF", "MAP", "TOWER", "BOTH"):
            require(any(r["delivery"] == "PHONE" and r["device"] == "SM-S908E" and
                        r["speed"] == speed and r["overlay"] == overlay for r in routes),
                    f"Missing S22 paired speed/overlay {speed}/{overlay}")


def verify(meta, bundle, baseline_dir, candidate_dir, candidate_commit):
    require(SHA.fullmatch(candidate_commit) and SHA.fullmatch(meta["baseline_commit"]) and
            DIGEST.fullmatch(meta["bundle_sha256"]), "Invalid pinned evidence identity")
    require(digest(bundle) == meta["bundle_sha256"], "Evidence archive digest mismatch")
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        extract_bundle(bundle, root)
        manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
        require(manifest["baseline_commit"] == meta["baseline_commit"] and
                manifest["candidate_commit"] == candidate_commit, "Wrong measured source commit")
        require(manifest["baseline_apk_sha256"] == apk_digest(baseline_dir) and
                manifest["candidate_apk_sha256"] == apk_digest(candidate_dir),
                "Measured APK does not match workflow artifact")
        report = evaluate(manifest, root)
        require_capture_bindings(manifest, root)
        require(report["issues"] == 0, "Paired physical memory regression or target failure")
        require_matrix(report)
        return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("metadata")
    trial = sub.add_parser("atlas-trial",help="Separate matched clear geometry comparison; never releases APK")
    trial.add_argument("--manifest",type=Path,required=True)
    check = sub.add_parser("verify")
    for name in ("metadata", "bundle", "baseline-dir", "candidate-dir"):
        check.add_argument("--" + name, type=Path, required=True)
    check.add_argument("--candidate-commit", required=True)
    args = parser.parse_args()
    try:
        if args.command == "metadata":
            result = metadata(json.load(sys.stdin).get("body") or "")
        elif args.command == "atlas-trial":
            result = evaluate_atlas_trial(json.loads(args.manifest.read_text()),args.manifest.parent)
        else:
            result = verify(json.loads(args.metadata.read_text()), args.bundle,
                            args.baseline_dir, args.candidate_dir, args.candidate_commit)
    except (ValueError, TypeError, KeyError, OSError, zipfile.BadZipFile) as error:
        parser.error(str(error))
    print(json.dumps(result, sort_keys=True))
    return int(bool(result.get("issues",0))) if args.command=="atlas-trial" else 0


if __name__ == "__main__":
    raise SystemExit(main())
