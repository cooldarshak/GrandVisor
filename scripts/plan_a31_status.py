#!/usr/bin/env python3
"""Reconcile A3.1 with its original sources. This tool never dispatches or promotes."""
import argparse
import json
import subprocess
from pathlib import Path
import re

from plan_a1_gate import coding_inventory

DOCS = Path(__file__).resolve().parents[1] / "docs"
SOURCES = {
    "PLAN_A2_CODING_STATUS.json": "items", "PLAN_A2_1_CODING_STATUS.json": "items",
    "PLAN_A2_2_CODING_STATUS.json": "items", "PLAN_A2_3_CODING_STATUS.json": "coding",
    "GRANDVISOR_PLAN_A2_4.md": None, "PLAN_A2_5_CODING_STATUS.json": "items",
    "PLAN_A2_6_CODING_STATUS.json": "checkpoints", "PLAN_A3_CODING_STATUS.json": "items",
}
CHECKS = {f"A3.1-{n:02d}" for n in range(1, 14)}
AXES = ("coding", "localVerification", "packagedActivation", "phone", "tv", "independentReview")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def read(path):
    def unique(pairs):
        require(len(pairs) == len(dict(pairs)), f"duplicate key in {path.name}")
        return dict(pairs)
    return json.loads(path.read_text(), object_pairs_hook=unique)


def history(data, root=DOCS.parent):
    """Match the ledger to committed history. This is attribution only."""
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=root, text=True).strip()

    base = data["baseline"]["commit"]
    require(re.fullmatch("[0-9a-f]{40}", base), "invalid history baseline")
    head = git("rev-parse", "HEAD")
    require(git("merge-base", base, head) == base, "baseline is not an ancestor")
    span = f"{base}..{head}"
    all_changes = set(git("rev-list", span).splitlines())
    code = set(git("rev-list", span, "--", ".", ":(exclude)docs/**").splitlines())
    owners = {}
    for key, row in data["checkpoints"].items():
        for commit in row.get("commits", []):
            require(re.fullmatch("[0-9a-f]{40}", commit), "invalid implementation commit")
            owners.setdefault(commit, []).append(key)
    return dict(head=head, baseline=base, committedChanges=len(all_changes),
                outsideDocs=len(code), attributedOutsideDocs=len(code.intersection(owners)),
                changesWithoutCheckpoint=sorted(code.difference(owners)),
                referencesOutsideHistory=sorted(set(owners).difference(all_changes)),
                scope="COMMITTED_HISTORY_ONLY")


def reconcile(data, docs=DOCS):
    require(data["revision"] == "A3.1" and data["branch"] == "native-rust", "revision or branch mismatch")
    rows = data["checkpoints"]
    require(set(rows) == CHECKS, "missing or unknown checkpoint")
    scope = data.get("activeScope")
    active = CHECKS
    if scope:
        active, on_hold = set(scope["open"]), set(scope["onHold"])
        require(active.isdisjoint(on_hold) and active | on_hold == CHECKS, "invalid active scope")
        require(scope["activeCheckpointCount"] == len(active), "wrong active count")
        require(set(scope.get("implementation", {})) <= active, "implementation outside active scope")
    topics = re.findall(r"^### (A3\.1-\d+) ", (docs/data["plan"]).read_text(), re.M)
    require(len(topics) == len(CHECKS) and set(topics) == CHECKS, "plan headings mismatch")
    links = data["inheritance"]
    require(set(links) == set(SOURCES), "missing or unexpected plan")
    covered = {k: [] for k in CHECKS}
    count = 0
    for name, section in SOURCES.items():
        if section:
            expected = set(read(docs/name)[section])
        else:
            expected = set(re.findall(r"^## (.+)$", (docs/name).read_text(), re.M)) - {"Build 1184 evidence"}
        require(set(links[name]) == expected, f"unmapped or outdated entries in {name}")
        for item, targets in links[name].items():
            require(isinstance(targets, list) and targets and len(targets) == len(set(targets))
                    and set(targets) <= CHECKS, f"invalid targets for {item}")
            for key in targets:
                covered[key].append(item)
        count += len(expected)
    require(count == data["inheritedItems"] == 156 and all(covered.values()), "incomplete inheritance")
    completed = {axis: [] for axis in AXES}
    for key, row in rows.items():
        for axis in AXES:
            state = row[axis]
            if state in ("COMPLETE", "PASSED"):
                require(state == ("COMPLETE" if axis == "coding" else "PASSED"), f"invalid verdict {axis}")
                proof = row["evidence"][axis]
                require(re.fullmatch("[0-9a-f]{40}", proof["source"]) and proof["receipt"].strip(),
                        f"unidentified evidence {key}/{axis}")
                if axis in ("phone", "tv", "packagedActivation"):
                    require(re.fullmatch("[0-9a-f]{64}", proof["apkSha256"]) and
                            proof["source"] != data["baseline"]["commit"], "unidentified or baseline APK")
                if axis in ("phone", "tv"):
                    apk = row["evidence"]["packagedActivation"]
                    require(row["packagedActivation"] == "PASSED" and proof["device"].strip()
                            and all(proof[k] == apk[k] for k in ("source", "apkSha256")), "stale device receipt")
                if axis == "coding":
                    require(row.get("remainingCode") == [], "open coding tasks")
                completed[axis].append(key)
            else:
                require(state in {"PENDING", "OPEN", "PARTIAL", "PARTIAL_REPAIR", "REPAIR_ONLY_PASSED",
                                  "AUDIT_STARTED", "FAILED", "SCOPED_CHECKS_PASSED"}, f"invalid {axis} for {key}")
        # A candidate can be checked in stages. Never combine device, package
        # or review receipts from different binaries to close a checkpoint.
        proof = row.get("evidence", {})
        if row["phone"] == row["tv"] == "PASSED":
            require(proof["phone"]["device"].strip().casefold() != proof["tv"]["device"].strip().casefold(),
                    f"same device used for phone and TV {key}")
        if row["independentReview"] == "PASSED":
            review = proof["independentReview"]
            require(row["packagedActivation"] == "PASSED" and all(
                review.get(k) == proof["packagedActivation"][k] for k in ("source", "apkSha256")),
                f"review of different package {key}")
        if row["coding"] == "COMPLETE" and row["localVerification"] == "PASSED":
            tests = proof["localVerification"]
            require(tests.get("implementationSource", tests["source"]) == proof["coding"]["source"],
                    f"verification of unrelated implementation {key}")
        if row["localVerification"] == row["packagedActivation"] == "PASSED":
            require(proof["localVerification"]["source"] == proof["packagedActivation"]["source"],
                    f"local verification of different source {key}")
        if row["promotion"] != "NONE":
            require(key in active, f"promotion of held checkpoint {key}")
            require(all(key in completed[a] for a in AXES) and row["authorization"].strip(),
                    f"unsupported promotion {key}")
    displayed = completed
    completed = {axis: [key for key in keys if key in active] for axis, keys in displayed.items()}
    denominator = len(active)
    packages = {(rows[k]["evidence"]["packagedActivation"]["source"],
                 rows[k]["evidence"]["packagedActivation"]["apkSha256"])
                for k in completed["packagedActivation"]}
    current = sorted(set(completed["coding"]) & set(completed["localVerification"]))
    verified_sources = {rows[k]["evidence"]["localVerification"]["source"] for k in current}
    # Per-item history may legitimately span commits. Never derive an all-green
    # candidate from the union of several successful individual deliveries.
    checked_source=next(iter(verified_sources)) if len(verified_sources)==1 and len(current)==denominator else None
    closed=sorted(active.intersection(*(set(v) for v in completed.values())))
    one_package=len(packages)==1 and len(completed["packagedActivation"])==denominator
    return dict(verifiedCoding=current, candidateIdentities=len(packages),
                completionPct={axis:round(100*len(v)/denominator,2) for axis,v in completed.items()},
                verifiedCodingPct=round(100*len(current)/denominator,2),
                closedPct=round(100*len(closed)/denominator,2),
                localVerificationSources=sorted(verified_sources),allCodingVerifiedAt=checked_source,
                consolidatedAcceptance=bool(checked_source and one_package and len(closed)==denominator),
                singleCandidateCoverage=one_package,
                a1=coding_inventory(read(docs/"PLAN_A1_CODING_STATUS.json")),
                inherited=count, total=len(rows), activeTotal=denominator, completed=completed,
                displayedCompleted=displayed,
                remainingCode=sorted(active-set(completed["coding"])),
                fullyClosed=closed,
                activeScope=scope,
                dispatchPerformed=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--history", action="store_true", help="Check attribution using full local Git history")
    args = parser.parse_args()
    ledger = read(DOCS/"PLAN_A3_1_CODING_STATUS.json")
    report = reconcile(ledger)
    if args.history:
        report["history"] = history(ledger)
    print(json.dumps(report, indent=2))
