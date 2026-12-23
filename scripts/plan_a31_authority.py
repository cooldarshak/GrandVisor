#!/usr/bin/env python3
"""Check the app's ownership manifest against source, APK symbols and runtime receipts."""
import argparse
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile, is_zipfile

ASSET = "assets/plan-a31-ownership.json"
PERMISSIONS = {"selection.restore", "session.reserve", "session.claim"}
MANIFEST = Path("app/src/main") / ASSET
ROOT = Path(__file__).resolve().parent.parent
AVC_ROUTES = {
    "archive.avc.timing": "AVC_GOP_PLAN",
    "archive.avc.phase_rows": "AVC_PHASE_ROWS",
    "archive.avc.stitch": "AVC_VIDEO_QUEUE",
    "archive.avc.planes": "AVC_I420_POOL",
}


def load_manifest(root=ROOT):
    manifest = json.loads((root / MANIFEST).read_text())
    if manifest.get("schema") != 1:
        raise ValueError("Unsupported ownership manifest")
    ids = [key for row in manifest["operations"] for key in row["ids"]]
    if not ids or len(ids) != len(set(ids)):
        raise ValueError("Duplicate or empty ownership inventory")
    return manifest


def check_source(manifest, root=ROOT):
    findings = []
    for row in manifest["operations"]:
        for field in ("entry", "consumer", "binding", "symbol"):
            if field not in row:
                continue
            source, anchor = row[field]
            base = manifest["nativeRoot" if field == "symbol" else "androidRoot"]
            path = root / base / source
            if not path.is_file() or anchor not in path.read_text():
                findings.append({"operation": row["ids"][0], "field": field, "source": f"{base}/{source}"})
    return {"status": "FAIL" if findings else "ANCHORS_PRESENT", "findings": findings}


def check_apk(manifest, apk, readelf="readelf"):
    expected = {row["symbol"][1] for row in manifest["operations"] if "symbol" in row}
    findings = []
    with ZipFile(apk) as archive, TemporaryDirectory(prefix="a31-authority-") as directory:
        if archive.namelist().count(ASSET) != 1 or json.loads(archive.read(ASSET)) != manifest:
            findings.append({"missingOrDifferent": ASSET})
        for abi in manifest["abis"]:
            entry = f"lib/{abi}/{manifest['library']}"
            if archive.namelist().count(entry) != 1:
                findings.append({"abi": abi, "missingOrDuplicate": entry})
                continue
            binary = Path(directory) / manifest["library"]
            binary.write_bytes(archive.read(entry))
            output = subprocess.run([readelf, "--wide", "--dyn-syms", binary],
                                    check=True, text=True, capture_output=True).stdout
            exported = {
                line.split()[-1] for line in output.splitlines()
                if " GLOBAL " in line and " UND " not in line
            }
            missing = sorted(expected - exported)
            if missing:
                findings.append({"abi": abi, "missingSymbols": missing})
    return {"status": "FAIL" if findings else "APK_ABI_SYMBOLS_PRESENT", "findings": findings}


def receipts(lines):
    for line in lines:
        if "A31_OWNER " not in line:
            continue
        suffix = line.split("A31_OWNER ", 1)[1].strip()
        yield dict(field.split("=", 1) for field in suffix.split() if "=" in field)


def ordered_receipts(lines):
    """Rebuild queue and permission order across rotated log segments."""
    admissions = []
    for event in receipts(lines):
        if event.get("operation") in ("archive.admit", "origin.admit") or event.get("operation") in PERMISSIONS:
            admissions.append(event)
        else:
            yield event
    # Sequence is a positive decimal per owner. Sorting by length then digits
    # preserves its numerical order without parsing malformed IDs as numbers.
    admissions.sort(key=lambda e: (len(e.get("sequence", "")), e.get("sequence", "")))
    yield from admissions


def avc_receipt(event):
    """Validate what was actually emitted, without requiring adjacent frame samples."""
    operation = event["operation"]
    if "effect" in event:
        return "INVALID_AVC_EFFECT"
    if "route" in event and event["route"] != AVC_ROUTES[operation]:
        return "INVALID_AVC_ROUTE"
    # Timing tickets start at one, with zero allowed for an unknown network
    # epoch. Codec tokens start at zero, but their generation starts at one.
    for field in ("owner", "sequence", "generation", "ticket"):
        if field not in event:
            continue
        value = event[field]
        if (not re.fullmatch(r"0|[1-9][0-9]{0,18}", value) or int(value) >= 2**63
                or value == "0" and field in ("owner", "sequence")):
            return "INVALID_AVC_IDENTITY"
    flags = [event.get(k) for k in ("invoked", "accepted", "consumed", "reference")]
    invoked, accepted, consumed, reference = flags
    if (any(v not in (None, "true", "false") for v in flags) or reference == "true"
            or {accepted, consumed} == {"true", "false"}
            or "true" in (accepted, consumed) and (invoked == "false" or event.get("reason", "NONE") != "NONE")):
        return "INVALID_AVC_DECISION"
    if "session" in event and not event["session"]:
        return "INVALID_AVC_IDENTITY"
    if (flags != ["true", "true", "true", "false"]
            or any(k not in event for k in ("session", "owner", "sequence", "generation", "ticket", "route", "reason"))):
        return "UNVERIFIED"
    if event["ticket" if operation == "archive.avc.timing" else "generation"] == "0":
        return "INVALID_AVC_IDENTITY"
    return None


def reconcile(manifest, lines, *, exclude_avc=False):
    operations = {key: row for row in manifest["operations"] for key in row["ids"]}
    counts = defaultdict(Counter)
    seen = set()
    by_generation = defaultdict(Counter)
    terminal_selection = {}
    applied_selection = set()
    reference_selection = set()
    seen_controls = set()
    publications = set()
    starts = {}
    ends = {}
    reservations = {}
    grants = set()
    unmatched_permissions = 0
    metadata_lookups = set()
    avc_consumed = set()
    unverified_avc = Counter()
    archive_admissions = {}
    orphaned = set()
    unmatched_claims = 0
    # Only credit a matched ordinary selection in the same process, owner,
    # generation and ticket. Log exports can arrive out of sequence.
    ordinary = defaultdict(set)
    native_routes = defaultdict(set)
    fallbacks = Counter()
    schedule_skips = Counter()
    origin_probes = {}
    native_origin_progress = Counter()
    unmatched_origin_probes = 0
    findings = []
    for event in ordered_receipts(lines):
        operation = event.get("operation")
        reasons = []
        key = tuple(event.get(field) for field in ("session", "owner", "sequence"))
        if operation in AVC_ROUTES:
            problem = avc_receipt(event)
            if problem == "UNVERIFIED" or (problem is None and operation not in operations):
                # Older inventories and partial or idle receipts cannot witness
                # native work. A missing frame sample alone is not a failure.
                unverified_avc[operation] += 1
                continue
            if problem:
                reasons.append(problem)
            else:
                decision = (*key[:2], operation, event["generation"], event["ticket"])
                if decision in avc_consumed:
                    reasons.append("DUPLICATE_AVC_CONSUMPTION")
                avc_consumed.add(decision)
        if operation not in operations:
            reasons.append("UNKNOWN_OPERATION")
        if (not key[0] or not all(re.fullmatch(r"[1-9][0-9]*", x or "") for x in key[1:])
                or not all(re.fullmatch(r"[0-9]+", event.get(field, "")) for field in ("generation", "ticket"))):
            reasons.append("INVALID_IDENTITY")
        if key in seen:
            reasons.append("DUPLICATE_RECEIPT")
        seen.add(key)
        invoked, accepted, consumed, reference = (event.get(field) for field in
                                                   ("invoked", "accepted", "consumed", "reference"))
        if any(value not in ("true", "false") for value in (invoked, accepted, consumed, reference)):
            reasons.append("INVALID_FLAGS")
        if consumed == "true" and accepted != "true" or accepted == "true" and invoked != "true":
            reasons.append("UNRECONCILED_DECISION")
        if accepted == reference == "true":
            reasons.append("DUPLICATE_REFERENCE_WORK")
        if reference == "true" and event.get("reason") not in operations.get(operation, {}).get("fallback", []):
            reasons.append("UNAUTHORIZED_FALLBACK")
        if consumed == "true" and event.get("reason") == "STALE":
            reasons.append("STALE_CONSUMPTION")
        effect = event.get("effect")
        route = event.get("route", "UNKNOWN")
        if operation in PERMISSIONS and not reasons:
            restore = operation == "selection.restore"
            grant = effect == "GRANTED"
            authority, _, kind = route.partition("_")
            platform = authority == "PLATFORM"
            identity = (*key[:2], event["generation"], event["ticket"])
            flags = invoked, accepted, consumed, reference
            reason = event.get("reason")
            valid = (
                reason == "PLATFORM_ROUTE" and platform and flags == ("false", "false", "false", "true")
                or reason == "NONE" and grant and not platform and flags == ("true", "true", "true", "false")
                or reason == "STALE" and not grant and (not platform or invoked == "false")
                and flags[1:] == ("false", "false", "false")
                or reason == "NATIVE_REFUSED" and not platform and not grant
                and flags == ("true", "false", "false", "false")
            )
            if (not valid or effect not in ("GRANTED", "DENIED") or authority not in ("ORDINARY", "CANDIDATE", "PLATFORM")
                    or (route != authority or identity[2] != identity[3] if restore else kind not in ("QUALITY", "COMMENTARY"))
                    or any(not re.fullmatch(r"0|[1-9][0-9]{0,18}", value) or int(value) >= 2**63
                           for value in (*identity[1:], key[2])) or identity[3] == "0"):
                reasons.append("INVALID_PERMISSION")
            elif grant and (operation, identity) in grants:
                reasons.append("DUPLICATE_PERMISSION_GRANT")
            elif operation == "session.reserve":
                if identity in reservations:
                    reasons.append("DUPLICATE_RESERVATION")
                else:
                    reservations[identity] = (route, grant)
            elif grant:
                source = starts.get(identity) if restore else reservations.get(identity)
                if source is None:
                    unmatched_permissions += 1
                    grants.add((operation, identity))
                    continue
                if restore:
                    start_route, native, sequence = source
                    if (int(key[2]) <= sequence or int(key[2]) >= ends.get(identity, 2**63)
                            or not platform and (not native or start_route != ("ORDINARY" if authority == "ORDINARY" else "OTHER"))):
                        reasons.append("INVALID_RESTORE_SOURCE")
                elif source != (route, True):
                    reasons.append("INVALID_CLAIM_SOURCE")
            if grant and not reasons:
                grants.add((operation, identity))
        if operation == "platform.media":
            if (effect != "COMPLETED" or event.get("route") not in ("MEDIA3_DIRECT_FRAME","MEDIA3_COMPOSED_FRAME")
                    or any(v != "false" for v in (invoked,accepted,consumed,reference))):
                reasons.append("INVALID_MEDIA_EFFECT")
        if operation in ("archive.stitch", "archive.schedule", "archive.avc.stitch", "archive.avc.planes",
                         "archive.avc.timing",
                         "hud.draw") and accepted != consumed:
            reasons.append("UNUSED_ARCHIVE_OR_DRAW_DECISION")
        schedule_skip = operation == "archive.schedule" and event.get("reason") in (
            "NO_OPTIONAL_CAPACITY", "ONE_GROUP_LIMIT", "NONLOCAL_ROUTE", "CLOCK_UNAVAILABLE"
        )
        if schedule_skip and (
            (invoked, accepted, consumed, reference) != ("false", "false", "false", "false")
            or effect is not None
        ):
            reasons.append("INVALID_ARCHIVE_SCHEDULE_SKIP")
        if operation == "origin.admit" and effect is not None and "INVALID_IDENTITY" not in reasons:
            probe_key = (*key[:2], event["generation"], event["ticket"])
            prior = origin_probes.get(probe_key)
            terminal = effect in ("BODY_PROGRESS", "RESPONSE_ONLY", "FAILED", "CANCELLED")
            authority = (invoked, accepted, consumed, reference, event.get("reason"))
            native = authority == ("true", "true", "true", "false", "NONE")
            reference_decision = authority in (
                ("true", "false", "false", "true", "NATIVE_REFUSED"),
                ("false", "false", "false", "true", "NATIVE_UNAVAILABLE"),
                ("false", "false", "false", "true", "PLATFORM_ROUTE"),
            )
            valid = route in ("PROGRAMME", "PREPARATION") and int(event["ticket"]) > 0
            if terminal:
                terminal_reason = authority[-1] == "NONE" or effect == "CANCELLED" and (
                    authority[-1] == "NETWORK_CHANGED" or authority[-1] == "SUPERSEDED" and route == "PREPARATION"
                )
                valid = valid and authority[:4] == ("false", "false", "false", "false") and terminal_reason
                valid = valid and (prior is None or (prior[0] == route and not prior[2]))
            else:
                valid = valid and prior is None and (native or reference_decision)
                valid = valid and effect in ("GRANTED", "QUEUED", "WAIT", "FULL")
            if not valid:
                reasons.append("INVALID_ORIGIN_PROBE")
            elif effect == "GRANTED":
                origin_probes[probe_key] = (route, native, False)
            elif terminal:
                origin_probes[probe_key] = (route, False, True)
                if prior is None:
                    unmatched_origin_probes += 1
                elif prior[1] and effect == "BODY_PROGRESS" and not reasons:
                    native_origin_progress[route] += 1
                    native_routes[operation].add(route)
        if operation == "selection.publish" and "INVALID_IDENTITY" not in reasons:
            publication = (*key[:2], event["generation"], event["ticket"])
            if publication in publications:
                reasons.append("DUPLICATE_PUBLICATION")
            publications.add(publication)
            outcome = (invoked, accepted, consumed, reference, event.get("reason"))
            valid = (
                route in ("ORDINARY", "CANDIDATE") and outcome in (
                    ("true", "true", "true", "false", "NONE"),
                    ("true", "true", "false", "false", "STALE"),
                    ("true", "false", "false", "false", "STALE"),
                    ("true", "false", "false", "true", "NATIVE_REFUSED"))
                or route == "PLATFORM" and outcome == ("false", "false", "false", "true", "PLATFORM_ROUTE")
                or route == "SHADOW" and outcome == ("true", "false", "false", "true", "SHADOW")
            )
            if (not valid or effect is not None
                    or not re.fullmatch(r"[1-9][0-9]{0,18}", event["ticket"])
                    or not re.fullmatch(r"0|[1-9][0-9]{0,18}", event["generation"])
                    or max(int(event["ticket"]), int(event["generation"])) >= 2**63):
                reasons.append("INVALID_PUBLICATION")
        if operation == "metadata.lookup" and "INVALID_IDENTITY" not in reasons:
            lookup = (*key[:2], event["generation"], event["ticket"])
            kind, _, outcome = route.partition("_")
            if lookup in metadata_lookups:
                reasons.append("DUPLICATE_METADATA_LOOKUP")
            metadata_lookups.add(lookup)
            reason = event.get("reason")
            if outcome == "PAYLOAD_MISMATCH":
                reasons.append("METADATA_PAYLOAD_MISMATCH")
            elif outcome in ("KNOWN_MISS", "COLD_MISS", "HIT"):
                if (invoked, accepted, consumed, reference, reason) != ("true", "true", "true", "false", "NONE"):
                    reasons.append("INVALID_METADATA_DECISION")
            elif outcome == "REFERENCE":
                if ((accepted, consumed, reference) != ("false", "false", "true")
                        or reason in ("NATIVE_UNAVAILABLE", "PLATFORM_ROUTE") and invoked != "false"
                        or reason == "NATIVE_REFUSED" and invoked != "true"):
                    reasons.append("INVALID_METADATA_REFERENCE")
            else:
                reasons.append("UNKNOWN_METADATA_OUTCOME")
            if kind not in ("PLAYLIST", "INIT") or int(event["ticket"]) <= 0 or effect is not None:
                reasons.append("INVALID_METADATA_LOOKUP")
        if operation == "archive.admit" and "INVALID_IDENTITY" not in reasons:
            enter = route in ("FOREGROUND_ENTER", "PREFETCH_ENTER")
            claim = route in ("FOREGROUND_TRY_CLAIM", "PREFETCH_TRY_CLAIM")
            outcomes = ("ACTIVE", "QUEUED", "FULL", "CLOSED") if enter else ("ACTIVE", "WAIT", "CLOSED")
            admission = (*key[:2], event["generation"], event["ticket"])
            if (not (enter or claim) or effect not in outcomes or accepted != consumed
                    or accepted == reference or int(event["ticket"]) <= 0):
                reasons.append("INVALID_ARCHIVE_ADMISSION")
            lane = route.partition("_")[0]
            earlier = archive_admissions.get(admission)
            if effect == "ACTIVE" and earlier is not None and earlier[1] == "ACTIVE":
                reasons.append("DUPLICATE_ARCHIVE_GRANT")
            if enter and earlier is not None:
                reasons.append("ARCHIVE_CLAIM_BEFORE_ENTER" if admission in orphaned else "DUPLICATE_ARCHIVE_ADMISSION")
            if claim and earlier is not None:
                if earlier[0] != lane:
                    reasons.append("ARCHIVE_CLAIM_LANE_MISMATCH")
                if earlier[1] != "QUEUED":
                    reasons.append("ARCHIVE_CLAIM_WITHOUT_QUEUE")
                # Native admission can retire while waiting, but cannot
                # reattach until the local queue and its incumbent drain.
                if earlier[2] != "true" and accepted == "true":
                    reasons.append("ARCHIVE_CLAIM_AUTHORITY_CHANGED")
            if not reasons:
                archive_admissions[admission] = (lane, "QUEUED" if effect == "WAIT" else effect, accepted)
                if claim and earlier is None:
                    orphaned.add(admission)
                if admission in orphaned:
                    # A capture can start in the middle of an existing wait.
                    # Do not infer a grant or native route from that fragment.
                    unmatched_claims += 1
                    counts[operation]["unmatchedClaims"] += 1
                    counts[operation].setdefault("nativeGrants", 0)
                    continue
        if operation == "session.control" and "INVALID_IDENTITY" not in reasons:
            command = (*key[:2], event["generation"], event["ticket"])
            if command in seen_controls:
                reasons.append("DUPLICATE_CONTROL_OUTCOME")
            seen_controls.add(command)
            if effect is not None and (effect not in ("COMPLETED", "FAILED", "SKIPPED")
                    or (effect == "FAILED" and consumed == "true")
                    or (effect == "COMPLETED" and consumed != accepted)
                    or (effect != "SKIPPED" and accepted != "true" and reference != "true")):
                reasons.append("UNRECONCILED_CONTROL_EFFECT")
        if operation in ("selection.begin", "selection.accept", "selection.cancel") and "INVALID_IDENTITY" not in reasons:
            decision = (*key[:2], operation, event["generation"], event["ticket"])
            if accepted == "true" and consumed != "true" and event.get("reason") != "STALE":
                reasons.append("UNUSED_SELECTION_DECISION")
            if consumed == "true":
                if operation != "selection.begin":
                    terminal = (*key[:2], event["generation"], event["ticket"])
                    if terminal_selection.setdefault(terminal, operation) != operation:
                        reasons.append("CONFLICTING_SELECTION_OUTCOMES")
                if decision in applied_selection:
                    reasons.append("DUPLICATE_SELECTION_CONSUMPTION")
                if decision in reference_selection:
                    reasons.append("DUPLICATE_REFERENCE_WORK")
                applied_selection.add(decision)
            if reference == "true":
                if decision in applied_selection and "DUPLICATE_REFERENCE_WORK" not in reasons:
                    reasons.append("DUPLICATE_REFERENCE_WORK")
                reference_selection.add(decision)
        if reasons:
            findings.append({"operation": operation, "identity": key, "findings": reasons})
        else:
            if operation in ("selection.begin", "selection.accept", "selection.cancel") and (
                    consumed == "true" or reference == "true") and len(key[2]) <= 19:
                identity = (*key[:2], event["generation"], event["ticket"])
                if operation == "selection.begin":
                    starts[identity] = (route, consumed == "true", int(key[2]))
                elif consumed == "true":
                    ends[identity] = int(key[2])
            if reference == "true":
                fallbacks[(operation, route, event["reason"])] += 1
            if schedule_skip:
                schedule_skips[(route, event["reason"])] += 1
            if (consumed == "true" and (operation != "session.control" or effect == "COMPLETED")
                    and operation != "origin.admit"
                    and (operation != "archive.admit" or effect in ("ACTIVE", "QUEUED"))):
                native_routes[operation].add(route)
                if operation in ("selection.begin", "selection.accept", "selection.cancel") and route == "ORDINARY":
                    ordinary[(*key[:2],event["generation"],event["ticket"])].add(operation)
            scope = counts[operation]
            group = by_generation[(*key[:2], event["generation"], operation, event.get("route", "UNKNOWN"))]
            group["records"] += 1
            group["rejected"] += invoked == "true" and accepted == "false"
            group["acceptedUnused"] += accepted == "true" and consumed != "true"
            if reference == "true":
                group["fallback_" + event["reason"]] += 1
            for label, value in (("invoked", invoked), ("accepted", accepted),
                                 ("consumed", consumed), ("reference", reference)):
                scope[label] += value == "true"
                group[label] += value == "true"
            if operation == "metadata.lookup":
                scope[route] += 1
            if operation == "platform.media":
                scope["platformFrameCallbacks"] += 1
            if operation == "session.control":
                scope[{"COMPLETED": "effectCompleted", "FAILED": "effectFailed",
                       "SKIPPED": "effectSkipped"}.get(effect, "effectUnreported")] += 1
                if effect == "COMPLETED" and consumed == "true":
                    scope["nativeEffectCompleted"] += 1
            if operation == "archive.admit":
                scope["nativeGrants"] += effect == "ACTIVE" and consumed == "true"
                group["nativeGrants"] += effect == "ACTIVE" and consumed == "true"
            scope["records"] += 1
    required = {
        "selection.begin": ("ORDINARY",), "selection.accept": ("ORDINARY",),
        "selection.cancel": ("ORDINARY",), "selection.publish": ("ORDINARY",), "session.control": ("ORDINARY",),
        "selection.restore": ("ORDINARY",),
        "session.reserve": ("ORDINARY_QUALITY", "ORDINARY_COMMENTARY"),
        "session.claim": ("ORDINARY_QUALITY", "ORDINARY_COMMENTARY"),
        "session.seek": ("BOUND_SESSION",), "map.pose": ("SCREEN_RENDER_SAMPLE",),
        "tower.rank": ("SCREEN_RENDER_SAMPLE",), "hud.draw": ("SCREEN_RENDER_SAMPLE",),
        "archive.schedule": ("WARM_LIMIT","MEMORY_LIMIT"), "archive.stitch": ("CACHE_PUBLICATION",),
        "archive.admit": ("FOREGROUND_ENTER","FOREGROUND_TRY_CLAIM","PREFETCH_ENTER","PREFETCH_TRY_CLAIM"),
        **{op: (route,) for op, route in AVC_ROUTES.items()},
        "metadata.lookup": ("PLAYLIST_HIT", "PLAYLIST_KNOWN_MISS", "PLAYLIST_COLD_MISS",
                            "INIT_HIT", "INIT_KNOWN_MISS", "INIT_COLD_MISS"),
        "metadata.mutate": ("BOUND_CACHE",), "origin.admit": ("PROGRAMME","PREPARATION"),
    }
    held = sorted(f"{op}/{route}" for op, route in AVC_ROUTES.items() if exclude_avc and op in operations)
    missing = sorted(f"{op}/{route}" for op in operations if op != "platform.media"
                     and not (exclude_avc and op in AVC_ROUTES)
                     for route in required.get(op, ("UNCLASSIFIED",)) if route not in native_routes[op])
    paired = {op: sum("selection.begin" in group and op in group for group in ordinary.values())
              for op in ("selection.accept", "selection.cancel")}
    return {"status": "FAIL" if findings else "UNVERIFIED" if unmatched_claims or unmatched_permissions or unverified_avc or not seen else "OBSERVED_RECEIPTS_ONLY",
            "coverage": {"scope": "OBSERVATIONS_ONLY", "missingNativeRoutes": missing, "heldNativeRoutes": held,
                         "unmatchedArchiveClaims": unmatched_claims,
                         "unmatchedPermissions": unmatched_permissions,
                         "unmatchedOriginProbes": unmatched_origin_probes,
                         "unfinishedOriginProbes": sum(not ended for _, _, ended in origin_probes.values()),
                         "nativeOriginBodyProgressByRoute": dict(native_origin_progress),
                         "unverifiedAvcReceipts": dict(unverified_avc),
                         "matchedOrdinarySelections": paired,
                         "archiveScheduleSkips": [dict(route=route, reason=reason, records=n)
                                                  for (route, reason), n in sorted(schedule_skips.items())],
                         "fallbacks": [dict(operation=op,route=route,reason=reason,records=n)
                                       for (op,route,reason),n in sorted(fallbacks.items())]},
            "generations": [dict(session=session, owner=owner, generation=generation,
                                 operation=operation, route=route, **values)
                            for (session, owner, generation, operation, route), values in by_generation.items()],
            "findings": findings, "operations": {
                key: dict(counts[key]) if key in counts else {"status": "UNEXERCISED"} for key in operations}}


def standalone_a4_binding(archive, manifest, apk_sha256):
    """A manually zipped benchmark can mix unrelated runs. Require evidence in every log."""
    unknown = {"status": "UNVERIFIED", "reason": "NO_EXPORTED_BUILD_IDENTITY"}
    entries = archive.infolist()
    summaries = [e for e in entries if e.filename.endswith(("-a401-summary.json", "-a4-resources.json"))]
    logs = [e for e in entries if e.filename.endswith((".log", ".log.txt"))]
    if not summaries or not logs:
        return unknown
    captures, identities = set(), set()
    for summary in summaries:
        if summary.file_size > 32 * 1024 * 1024:
            return unknown
        try:
            data = json.loads(archive.read(summary))
        except (ValueError, RecursionError):
            return unknown
        if not isinstance(data, dict) or data.get("kind") not in ("A4_01_SWITCHING", "A4_RESOURCES"):
            return unknown
        capture, source, digest = (data.get(k) for k in ("captureId", "sourceSha", "apkSha256"))
        if not all(isinstance(v, str) and re.fullmatch(pattern, v) for v, pattern in (
                (capture, "[0-9]{1,10}-[0-9]{1,19}"), (source, "[a-f0-9]{40}"), (digest, "[a-f0-9]{64}"))):
            return unknown
        if data.get("authorityManifest") != manifest:
            return {"status": "FAIL", "reason": "EXPORTED_OWNERSHIP_MANIFEST_MISMATCH"}
        captures.add(capture)
        identities.add((source, digest))
    if len(identities) != 1:
        return {"status": "FAIL", "reason": "MIXED_EXPORTED_BUILD_IDENTITIES"}
    source, digest = next(iter(identities))
    if apk_sha256 and digest != apk_sha256:
        return {"status": "FAIL", "reason": "EXPORTED_APK_MISMATCH"}
    segments = set()
    for log in logs:
        if log.file_size > 256 * 1024 * 1024:
            return unknown
        with archive.open(log) as stream:
            header = stream.read(512).decode(errors="replace")
        match = re.match(r"^\s*=== PITWALL_CAPTURE id=(\d+-\d+) segment=(\d+) [^\n]*===\r?\n"
                         r"PITWALL_SOURCE sha=([0-9a-f]{40})\r?\n", header)
        if not match or match[1] not in captures or match[3] != source or (match[1], match[2]) in segments:
            return {"status": "FAIL", "reason": "CAPTURE_SEGMENT_MISMATCH"}
        segments.add((match[1], match[2]))
    if {capture for capture, _ in segments} != captures:
        return {"status": "FAIL", "reason": "CAPTURE_SEGMENT_MISMATCH"}
    capture_identity = ({"captureId": next(iter(captures))} if len(captures) == 1
                        else {"captureIds": sorted(captures)})
    return {"sourceSha": source, "apkSha256": digest, **capture_identity,
            "status": "APK_HASH_MATCHES_EXPORT" if apk_sha256 else "DECLARED_APK_ONLY"}


def archive_binding(archive, manifest, apk_sha256):
    identities = [entry for entry in archive.infolist() if entry.filename == "build-identity.json"]
    if not identities:
        return standalone_a4_binding(archive, manifest, apk_sha256)
    if len(identities) != 1 or identities[0].file_size > 4096:
        return {"status": "FAIL", "reason": "INVALID_EXPORTED_BUILD_IDENTITY"}
    try:
        identity = json.loads(archive.read(identities[0]))
    except ValueError:
        return {"status": "FAIL", "reason": "INVALID_EXPORTED_BUILD_IDENTITY"}
    if not isinstance(identity, dict) or any(
        not isinstance(identity.get(key), str) or not re.fullmatch(f"[0-9a-f]{{{length}}}", identity[key])
        for key, length in (("sourceSha", 40), ("apkSha256", 64))
    ):
        return {"status": "FAIL", "reason": "INVALID_EXPORTED_BUILD_IDENTITY"}
    exported = {key: identity[key] for key in ("sourceSha", "apkSha256")}
    if apk_sha256 is not None and identity["apkSha256"] != apk_sha256:
        return {**exported, "status": "FAIL", "reason": "EXPORTED_APK_MISMATCH"}
    manifests = [entry for entry in archive.infolist() if entry.filename == "a31-ownership-manifest.json"]
    if not manifests:
        return {**exported, "status": "UNVERIFIED", "reason": "NO_EXPORTED_OWNERSHIP_MANIFEST"}
    try:
        valid = (len(manifests) == 1 and manifests[0].file_size <= 128 * 1024
                 and json.loads(archive.read(manifests[0])) == manifest)
    except ValueError:
        valid = False
    if not valid:
        return {**exported, "status": "FAIL", "reason": "EXPORTED_OWNERSHIP_MANIFEST_MISMATCH"}
    return {**exported, "status": "APK_HASH_MATCHES_EXPORT" if apk_sha256 else "DECLARED_APK_ONLY"}


def log_lines(paths, manifest, apk_sha256, inputs):
    # An export can contain a copy of an existing log segment. Keep the largest
    # multiplicity of each exact timestamped line in any one input, so duplicate
    # emission within a log or a conflicting receipt still fails reconciliation.
    seen = Counter()
    timestamped = re.compile(r"^\s*(?:\d{4}-)?\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d+\s+\d+\s+\d+\s+")

    def records(stream, scope=None):
        local = Counter()
        for line in stream:
            if "A31_OWNER " not in line:
                continue
            line = line.rstrip("\r\n")
            if scope is None or not timestamped.match(line):
                yield line
                continue
            key = (*scope, line)
            local[line] += 1
            if local[line] > seen[key]:
                seen[key] = local[line]
                yield line

    for path in paths:
        if is_zipfile(path):
            with ZipFile(path) as archive:
                binding = archive_binding(archive, manifest, apk_sha256)
                inputs.append({"name": path.name, **binding})
                if binding["status"] == "FAIL":
                    continue
                scope = (binding["sourceSha"], binding["apkSha256"]) if binding["status"] in (
                    "APK_HASH_MATCHES_EXPORT", "DECLARED_APK_ONLY") else None
                for entry in archive.infolist():
                    if entry.filename.endswith((".log", ".log.txt")) and entry.file_size <= 256 * 1024 * 1024:
                        with archive.open(entry) as stream:
                            yield from records((line.decode(errors="replace") for line in stream), scope)
        else:
            inputs.append({"name": path.name, "status": "UNVERIFIED", "reason": "RAW_LOG_WITHOUT_BUILD_IDENTITY"})
            with open(path, errors="replace") as stream:
                yield from records(stream)


def check_runtime(manifest, paths, *, apk_sha256=None, exclude_avc=False):
    inputs = []
    result = reconcile(manifest, log_lines(paths, manifest, apk_sha256, inputs), exclude_avc=exclude_avc)
    states = {entry["status"] for entry in inputs}
    if "FAIL" in states:
        result["status"] = "FAIL"
    result["evidenceInputs"] = inputs
    result["packageBinding"] = (
        "FAIL" if "FAIL" in states else
        "APK_HASH_MATCHES_EXPORTS" if states == {"APK_HASH_MATCHES_EXPORT"} else "UNVERIFIED"
    )
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--readelf", default="readelf")
    parser.add_argument("--logs", nargs="*", type=Path, default=[])
    parser.add_argument("--exclude-avc", action="store_true",
                        help="List deferred AVC single-decoder routes separately from missing active routes.")
    args = parser.parse_args()
    manifest = load_manifest()
    apk_sha256 = None
    if args.apk is not None and args.logs:
        with args.apk.open("rb") as stream:
            apk_sha256 = hashlib.file_digest(stream, "sha256").hexdigest()
    result = {"source": check_source(manifest),
              "package": check_apk(manifest, args.apk, args.readelf) if args.apk else {"status": "UNVERIFIED"},
              "runtime": check_runtime(manifest, args.logs, apk_sha256=apk_sha256, exclude_avc=args.exclude_avc)}
    print(json.dumps(result, indent=2))
    return int(any(stage["status"] == "FAIL" for stage in result.values()))


if __name__ == "__main__":
    raise SystemExit(main())
