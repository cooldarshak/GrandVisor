#!/usr/bin/env python3
"""M59 paired physical memory gate. Read actual GC_PROCESS_MEMORY samples.
Never treat missing vendor counters as zero or sum overlapping PSS categories.
The manifest is operator-observed metadata, not a substitute for human review.
"""
import argparse
import hashlib
import json
import math
import re
import statistics
from pathlib import Path

MIB = 1024 * 1024
FIELDS = ("pssKiB", "platformGraphicsKiB", "media3InUseBytes",
          "media3FreePoolBytes", "nativeFragmentCapacityBytes",
          "sceneGraphicsOwners", "sceneUnverifiedRetirements",
          "media3ParkedInUseBytes", "nativeOwnedOutputAllocations",
          "nativeOwnedOutputReuses")
CANDIDATE_TERMINAL_FIELDS = ("scenePendingRetirements", "sceneVirtualDisplays", "sceneImageReaders",
    "sceneEncoderInputs", "sceneCaptureTextures", "sceneCaptureQueues", "sceneEglPbuffers",
    "BAKED_QUEUEOwnedBytes", "RELAY_EXCLUSIVEOwnedBytes", "DASH_EXCLUSIVEOwnedBytes",
    "CLEAR_SOURCEOwnedBytes", "PROTECTED_SOURCEOwnedBytes", "ARCHIVE_CACHEOwnedBytes",
    "SHARED_FRAGMENTOwnedBytes", "media3FreePoolBytes", "media3PendingRetirements")
CANDIDATE_FAILURE_FIELDS = ("media3UnverifiedRetirements",)
MATCH = ("device", "firmware", "content_id", "source_profile", "decoder_mode",
         "protection", "delivery", "feed_count", "overlay", "speed",
         "display_policy", "display_hz", "cache_state", "network_profile",
         "renderer", "software_drm", "screen_state", "codec", "thermal_start",
         "output_geometry", "playback_start_ms")
SHA = re.compile(r"^[0-9a-f]{40}$")
DIGEST = re.compile(r"^[0-9a-f]{64}$")
FIELD = re.compile(r"\b(\w+)=([^\s]+)")
REF = {"pss_peak_mib": 550, "graphics_peak_mib": 226.9,
       "media3_peak_mib": 55, "graphics_residual_mib": 20,
       "native_reuse_pct": 85}
LOWER = ("pss_p95_mib", "graphics_p95_mib", "media3_peak_mib",
         "native_capacity_peak_mib", "media3_free_peak_mib")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def number(value):
    require(type(value) in (int, float) and math.isfinite(value) and value >= 0,
            "Invalid numeric evidence")
    return value


def artifact(root, item):
    require(isinstance(item, dict) and isinstance(item.get("path"), str) and
            DIGEST.fullmatch(str(item.get("sha256", ""))), "Invalid evidence artifact")
    path = (root / item["path"]).resolve()
    require(path.is_relative_to(root.resolve()) and path.is_file() and path.stat().st_size > 0,
            "Missing or outside-bundle evidence artifact")
    with path.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    require(digest == item["sha256"], "Evidence digest mismatch")
    return path


def read_samples(path, pid, candidate=False):
    required = tuple(dict.fromkeys((*FIELDS, *((*CANDIDATE_TERMINAL_FIELDS, *CANDIDATE_FAILURE_FIELDS) if candidate else ()))))
    rows = []
    with path.open(encoding="utf-8", errors="strict") as source:
        for line in source:
            if "GC_PROCESS_MEMORY " not in line:
                continue
            fields = dict(FIELD.findall(line.split("GC_PROCESS_MEMORY ", 1)[1]))
            if fields.get("pid") != str(pid):
                continue
            try:
                row = {key: int(fields[key]) for key in ("uptimeMs", *required)}
            except (KeyError, ValueError) as error:
                raise ValueError("Mandatory memory counter unavailable") from error
            require(all(v >= 0 for v in row.values()), "Negative memory counter")
            if rows:
                require(row["uptimeMs"] > rows[-1]["uptimeMs"], "Mixed or duplicate process samples")
            rows.append(row)
    require(rows, "No memory samples for specified process")
    return rows


# M75.1 diagnostic inventory only. Existing threadtime messages have wall
# clocks, not per-message monotonic timestamps. Do not infer a matched active
# interval, SPS conformance, device capability or actual allocation bytes.
THREADTIME = re.compile(r"^(\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+\d+\s+[VDIWEAF]\s+([^:]+):\s*(.*)$")
CAPTURE = re.compile(r"^=== PITWALL_CAPTURE id=(\d+-\d+) segment=(\d+) utc=(\S+) uptimeMs=(\d+) ===$")
SIZE = re.compile(r"^([1-9]\d*)x([1-9]\d*)$")
ATLAS_KEYS = ("feeds", "cells", "mixed", "sourceCoded", "sourceDisplay", "ctb",
              "decodedPixels", "uniqueSourcePixels", "atlasExtraPixels",
              "atlasShapesEvaluated", "atlasGridValidationsRejected",
              "atlasDecoderCandidatesRejected", "atlasMinimumAreaProven",
              "atlasSearchBudgetLimited", "atlasProofScope")
# Complete optional publication identity is deliberately separate from the
# selected codec/presentation binding. Legacy events remain readable.
ATLAS_PUBLICATION_KEYS = ("atlasSession", "atlasEpoch", "atlasPublicationElapsedMs",
                          "atlasCoded", "atlasDisplay", "atlasRate", "sourceGeometry")
ATLAS_RECTANGLE_KEYS = ("atlasRectBoundMax", "atlasRectBoundPixels", "atlasSearchNodes")
ATLAS_KEYS += ATLAS_PUBLICATION_KEYS + ATLAS_RECTANGLE_KEYS + ("sourceCoding", "atlasParameterSets", "sourceParameterSets", "compactTrial")
ATLAS_FILLER_KEYS = ("atlasSession", "epoch", "number", "elapsedMs", "durationMs", "scope",
                     "samples", "cells", "fillerCells", "uniqueVclBytes", "fillerVclBytes", "containerBytes", "mediaBytes")
CODEC_ATLAS_KEYS = ("atlasSession", "atlasParameterSets", "elapsedMs", "codec", "canonical", "hardware",
                    "coded", "configured", "formatRate", "surfaceId", "protected", "scope")


def rectangle_bound(publication, fields, unique, decoded):
    present = [k in fields for k in ATLAS_RECTANGLE_KEYS]
    if not any(present):
        return None
    require(all(present) and publication is not None, "Partial atlas rectangle bound evidence")
    require(SIZE.fullmatch(fields["atlasRectBoundMax"]), "Invalid rectangle envelope")
    max_w, max_h = map(int, fields["atlasRectBoundMax"].split("x"))
    require(0 < max_w <= 65535 and 0 < max_h <= 65535, "Invalid rectangle envelope")
    require(re.fullmatch(r"[0-9]{1,19}", fields["atlasRectBoundPixels"]) and
            re.fullmatch(r"[0-9]{1,19}", fields["atlasSearchNodes"]), "Invalid rectangle counters")
    reported = int(fields["atlasRectBoundPixels"])
    nodes = int(fields["atlasSearchNodes"])
    require(nodes <= 2**63 - 1, "Invalid rectangle search count")
    if reported == 0:
        return None
    require(fields.get("mixed") == "true" and nodes > 0, "Rectangle proof lacks mixed planner evidence")
    require(publication["coded"][0] <= max_w and publication["coded"][1] <= max_h,
            "Rectangle atlas exceeds envelope")
    widths, heights = zip(*(x["coded"] for x in publication["sources"]))
    unit_w, unit_h = math.gcd(*widths), math.gcd(*heights)
    unit_area = unit_w * unit_h
    unique_units = unique // unit_area
    lower = min((c * max(max(heights)//unit_h, (unique_units+c-1)//c) * unit_area
                 for c in range(max(widths)//unit_w, max_w//unit_w+1)
                 if max(max(heights)//unit_h, (unique_units+c-1)//c) <= max_h//unit_h),
                default=None)
    require(lower == reported and unique <= reported <= decoded, "Rectangle bound mismatch")
    return reported


def atlas_publication(fields, feeds, decoded, unique):
    present = [key in fields for key in ATLAS_PUBLICATION_KEYS]
    if not any(present):
        return None
    require(all(present), "Partial atlas publication identity")

    def positive_size(value):
        require(SIZE.fullmatch(value), "Invalid atlas publication dimensions")
        w, h = map(int, value.split("x"))
        require(w <= 65535 and h <= 65535, "Unreasonable atlas publication dimensions")
        return w, h

    def number(key, minimum):
        value = fields[key]
        require(re.fullmatch(r"[0-9]{1,19}", value), "Invalid atlas publication clock or identity")
        result = int(value)
        require(minimum <= result <= 2**63 - 1, "Invalid atlas publication clock or identity")
        return result

    session = number("atlasSession", 1)
    epoch = number("atlasEpoch", 0)
    elapsed = number("atlasPublicationElapsedMs", 0)
    w, h = positive_size(fields["atlasCoded"])
    dw, dh = positive_size(fields["atlasDisplay"])
    require(w*h == decoded and dw <= w and dh <= h, "Atlas publication area mismatch")
    rate = fields["atlasRate"].split("/")
    require(len(rate) == 2 and all(re.fullmatch(r"[1-9][0-9]{0,9}", x) for x in rate),
            "Invalid atlas publication rate")
    numerator, denominator = map(int, rate)
    require(numerator <= 2**31 - 1 and denominator <= 2**31 - 1, "Invalid atlas publication rate")
    source_rows = fields["sourceGeometry"].split(",")
    require(len(source_rows) == feeds, "Atlas source count mismatch")
    sources = []
    area = 0
    for i, row in enumerate(source_rows):
        parts = row.split(":")
        require(len(parts) == 5 and parts[0] == str(i), "Invalid atlas source order")
        sw, sh = positive_size(parts[1])
        sdw, sdh = positive_size(parts[2])
        require(sdw <= sw and sdh <= sh, "Invalid atlas source display geometry")
        require(parts[3] in ("16", "32", "64"), "Invalid atlas source CTB size")
        tc, tr = positive_size(parts[4])
        ctb = int(parts[3])
        require(tc <= (sw+ctb-1)//ctb and tr <= (sh+ctb-1)//ctb, "Invalid atlas source tile count")
        area += sw*sh
        sources.append({"index": i, "coded": [sw, sh], "display": [sdw, sdh],
                        "ctb": ctb, "tile_grid": [tc, tr]})
    require(area == unique, "Atlas source area mismatch")
    return {"session": session, "epoch": epoch, "elapsed_ms": elapsed, "coded": [w, h],
            "display": [dw, dh], "rate": [numerator, denominator], "sources": sources}

CODEC_KEYS = ("codec", "canonical", "hardware", "secureCodec", "protected",
              "format", "configured", "adaptiveMax", "coded", "spsDisplay",
              "spsBitDepth", "spsChroma", "spsDpb", "spsReorder", "operatingRate",
              "envelope", "vendorPoolBytes")
PLAYBACK_KEYS = ("path", "feeds", "stage", "activeVideoDecoders", "decoder",
                 "codedFormat", "sceneOutput", "surface", "fps", "firstFrame",
                 "selectedVideoTracks", "playing")
PROTECTED_KEYS = ("feeds", "coded", "codingToolsMatch", "mixedSizes", "fullPictures", "mixedAtlasFit")


def inspect_atlas_log(paths, pid):
    """Inventory existing real diagnostic lines with explicit PID/capture provenance.

    Does not establish temporal identity of the separately logged source,
    codec and presentation. No hidden synthesis of missing metadata.
    """
    require(type(pid) is int and pid > 0, "Positive atlas evidence PID required")
    captures = []
    groups = {}
    capture_id = None
    for path in paths:
        active = False
        prior = False
        with path.open(encoding="utf-8", errors="strict") as source:
            for line_no, raw in enumerate(source, 1):
                line = raw.rstrip("\r\n")
                header = CAPTURE.fullmatch(line)
                if header:
                    identity, segment, utc, uptime = header.groups()
                    require(int(identity.split("-")[0]) == pid, "Atlas evidence PID mismatch")
                    require(capture_id in (None, identity), "Mixed atlas capture identities")
                    capture_id = identity
                    require(not captures or int(segment) > captures[-1]["segment"]
                            and int(uptime) >= captures[-1]["uptime_ms"],
                            "Duplicate or unordered capture segments")
                    captures.append({"segment": int(segment), "utc": utc,
                                     "uptime_ms": int(uptime), "file": path.name})
                    active, prior = True, False
                    continue
                if line == "=== CONTEXT FROM PRIOR SEGMENTS ===":
                    prior = True
                    continue
                if line == "=== END CONTEXT ===":
                    prior = False
                    continue
                if not active or prior:
                    continue
                match = THREADTIME.fullmatch(line)
                if not match:
                    continue
                stamp, line_pid, tag, message = match.groups()
                kind = message.split(" ", 1)[0]
                # Historical capture compatibility, not a new production tag.
                tag = tag.strip()
                if tag in {"LegacyViewerSingleDecoder","GrandVisorviewSingleDecoder","PitlaneSingleDecoder","PitLaneSingleDecoder"}:
                    tag = "GrandVisorSingleDecoder"
                allowed = {
                    ("GrandVisorSingleDecoder", "ARCHIVE_VOD_ATLAS"): ATLAS_KEYS,
                    ("GrandVisorSingleDecoder", "ARCHIVE_ATLAS_FILLER"): ATLAS_FILLER_KEYS,
                    ("PitwallGraphics", "CODEC_ATLAS_CONFIGURED"): CODEC_ATLAS_KEYS,
                    ("PitwallGraphics", "CODEC_BUFFER_POLICY"): CODEC_KEYS,
                    ("GrandVisorSingleDecoder", "F1_COMPOSITION_PLAYBACK"): PLAYBACK_KEYS,
                    ("GrandVisorSingleDecoder", "REAL_PROTECTED_PIPELINE_AUDIT"): PROTECTED_KEYS,
                }.get((tag.strip(), kind))
                if not allowed:
                    continue
                require(int(line_pid) == pid, "Mixed atlas event PID")
                raw_fields = dict(FIELD.findall(message))
                fields = {k: raw_fields[k] for k in allowed if k in raw_fields}
                if kind == "ARCHIVE_VOD_ATLAS":
                    try:
                        feeds, decoded, unique, filler = (int(fields[k]) for k in
                            ("feeds", "decodedPixels", "uniqueSourcePixels", "atlasExtraPixels"))
                    except (KeyError, ValueError) as error:
                        raise ValueError("Missing or invalid atlas geometry counters") from error
                    require(1 <= feeds <= 24 and decoded >= unique > 0 and filler == decoded - unique,
                            "Inconsistent coded atlas area")
                    publication = atlas_publication(fields, feeds, decoded, unique)
                    if publication is not None:
                        fields["publication"] = publication
                    if "compactTrial" in fields:
                        require(fields["compactTrial"] in ("true", "false"), "Invalid compact trial marker")
                    if "atlasParameterSets" in fields:
                        require(fields["atlasParameterSets"] == "UNKNOWN" or DIGEST.fullmatch(fields["atlasParameterSets"]),
                                "Invalid clear atlas parameter-set fingerprint")
                    if "sourceCoding" in fields:
                        rows=fields["sourceCoding"].split(",")
                        require(len(rows)==feeds, "Invalid source coding row count")
                        for i,row in enumerate(rows):
                            parts=row.split(":")
                            require(len(parts)==6 and parts[0]==str(i)
                                    and all(re.fullmatch(r"[0-9]{1,3}",x) for x in parts[1:]),
                                    "Invalid clear source coding fields")
                            profile,level,luma,chroma,format_idc=map(int,parts[1:])
                            require(profile<=31 and level<=255 and 8<=luma<=16 and 8<=chroma<=16 and format_idc<=3,
                                    "Invalid clear source coding range")
                    if "sourceParameterSets" in fields:
                        identities = fields["sourceParameterSets"].split(",")
                        require(len(identities) == feeds and all(x == "UNKNOWN" or DIGEST.fullmatch(x) for x in identities),
                                "Invalid clear source parameter-set identities")
                    fields["filler_fraction"] = filler / decoded
                    rect_bound = rectangle_bound(publication, fields, unique, decoded)
                    if rect_bound is not None:
                        fields["verified_rectangle_lower_bound_pixels"] = rect_bound
                    scope = fields.get("atlasProofScope")
                    if scope is not None:
                        global_bound = filler == 0 or rect_bound == decoded
                        expected = ("SOURCE_LOWER_BOUND" if filler == 0 else
                                    "RECTANGLE_LOWER_BOUND" if rect_bound == decoded else
                                    "BOUNDED_MIXED_DOMAIN" if scope == "BOUNDED_MIXED_DOMAIN" else "UNVERIFIED")
                        require(scope == expected and fields.get("atlasMinimumAreaProven") == str(global_bound).lower()
                                and (scope != "BOUNDED_MIXED_DOMAIN" or (fields.get("mixed") == "true"
                                     and fields.get("atlasSearchBudgetLimited") == "false")),
                                "Inconsistent explicit atlas proof scope")
                    fields["minimum_area_proof"] = (
                        "LOWER_BOUND_EQUALITY" if filler == 0 else
                        "RECTANGLE_LOWER_BOUND" if scope == "RECTANGLE_LOWER_BOUND" else
                        "UNVERIFIED_UNIFORM" if fields.get("mixed") == "false" else
                        "BOUNDED_PLANNER_REPORTED" if scope == "BOUNDED_MIXED_DOMAIN" or (scope is None
                        and fields.get("atlasMinimumAreaProven") == "true"
                        and fields.get("atlasSearchBudgetLimited") == "false") else "UNVERIFIED")
                if kind == "ARCHIVE_ATLAS_FILLER":
                    def unsigned(name, minimum=0):
                        val = fields.get(name, "")
                        require(re.fullmatch(r"[0-9]{1,19}", val), "Invalid filler observation: " + name)
                        result = int(val)
                        require(minimum <= result <= 2**63-1, "Invalid filler observation: " + name)
                        return result
                    unsigned("atlasSession",1)
                    for field in ("epoch","number","elapsedMs","durationMs"):
                        unsigned(field)
                    media = unsigned("mediaBytes",1)
                    scope = fields.get("scope")
                    require(scope in ("EXACT_CLEAR_EMITTED_VCL","UNAVAILABLE"), "Invalid filler scope")
                    if scope == "EXACT_CLEAR_EMITTED_VCL":
                        frames,cells,fill = unsigned("samples",1),unsigned("cells",1),unsigned("fillerCells")
                        useful,duplicate,container = unsigned("uniqueVclBytes",1),unsigned("fillerVclBytes"),unsigned("containerBytes",16)
                        require(cells <= 440 and frames*cells <= 16384 and fill < cells and
                                (fill > 0) == (duplicate > 0) and useful+duplicate+container == media,
                                "Inconsistent exact filler accounting")
                    else:
                        require(not any(k in fields for k in ("samples","cells","fillerCells","uniqueVclBytes","fillerVclBytes","containerBytes")),
                                "Unavailable filler observation contains invented counters")
                if kind == "CODEC_ATLAS_CONFIGURED":
                    require(all(k in fields for k in CODEC_ATLAS_KEYS) and
                            fields["scope"] == "ACTUAL_CREATED_CODEC_NOT_PRESENTATION" and
                            fields["protected"] == "false" and fields["hardware"] in ("true","false") and
                            DIGEST.fullmatch(fields["atlasParameterSets"]) and
                            re.fullmatch(r"[1-9][0-9]{0,18}",fields["atlasSession"]) and
                            re.fullmatch(r"[0-9]{1,19}",fields["elapsedMs"]) and
                            SIZE.fullmatch(fields["coded"]) and re.fullmatch(r"-?[0-9]{1,10}",fields["surfaceId"]),
                            "Invalid actual codec atlas observation")
                if kind == "CODEC_BUFFER_POLICY":
                    for key in ("coded", "spsDisplay", "configured", "adaptiveMax"):
                        val = fields.get(key)
                        if val and SIZE.fullmatch(val):
                            w, h = map(int, val.split("x"))
                            require(w <= 65535 and h <= 65535, "Unreasonable codec geometry")
                # Keep a bounded deduplicated inventory of actual event values;
                # repeated render observations do not create unbounded rows.
                key = (kind, json.dumps(fields, sort_keys=True, allow_nan=False))
                item = groups.get(key)
                if item is None:
                    require(len(groups) < 1024, "Too many distinct atlas observations; split captures")
                    item = groups[key] = {"event": kind, "fields": fields, "count": 0,
                                           "first": {"file": path.name, "line": line_no, "wall": stamp}}
                item["count"] += 1
                item["last"] = {"file": path.name, "line": line_no, "wall": stamp}
    require(captures and groups, "No scoped atlas diagnostic evidence")
    # Bind only actual successful adapter creation, not a pre-create request,
    # to one same-session clear publication with matching exact parameter-set
    # fingerprint, dimensions and monotonic order. Not presentation or PSS.
    publications = {}
    for item in groups.values():
        fields = item["fields"]
        if item["event"] == "ARCHIVE_VOD_ATLAS" and fields.get("publication"):
            pub = fields["publication"]
            publications.setdefault(pub["session"], []).append(fields)
    bindings = []
    for item in groups.values():
        if item["event"] != "CODEC_ATLAS_CONFIGURED":
            continue
        codec = item["fields"]
        candidates = publications.get(int(codec["atlasSession"]), [])
        valid = [p for p in candidates if p.get("atlasParameterSets") == codec["atlasParameterSets"]
                 and p.get("atlasCoded") == codec["coded"]
                 and p["publication"]["elapsed_ms"] <= int(codec["elapsedMs"])]
        if len(candidates) == len(valid) == 1:
            bindings.append({"session":int(codec["atlasSession"]),"codec":codec["codec"],
                             "canonical":codec["canonical"],"coded":codec["coded"],
                             "publication_elapsed_ms":valid[0]["publication"]["elapsed_ms"],
                             "codec_elapsed_ms":int(codec["elapsedMs"]),
                             "scope":"EXACT_CLEAR_PUBLICATION_TO_CREATED_CODEC_ONLY"})
    return {"scope": "DIAGNOSTIC_INVENTORY_ONLY", "pid": pid, "capture_id": capture_id,
            "segments": captures, "observations": list(groups.values()),
            "atlas_publication_clock": ("PARTIAL_CAPTURE" if any(
                "publication" in item["fields"] for item in groups.values()) else "NOT_MEASURED"),
            # A source publication alone cannot prove selected decoder/presentation identity.
            "monotonic_event_binding": "CLEAR_PUBLICATION_TO_CODEC_ONLY" if bindings else "NOT_MEASURED",
            "clear_codec_bindings": bindings,
            "decoder_allocation_bytes": "NOT_MEASURED",
            "physical_release": "NOT_ELIGIBLE"}


def inspect_load_log(paths, pid):
    """M66: correlate sampled actual decisions and observed selected child callbacks.

    A callback is not pre-enqueue admission; transferred bytes are not queue
    residency. Missing START/terminal, generation transitions and throttled
    decisions remain visible as incomplete evidence. Never grant release.
    """
    require(type(pid) is int and pid > 0, "Positive load evidence PID required")
    captures, groups = [], {}
    capture_id = None
    kinds = {"ARCHIVE_LOAD_DECISION", "ARCHIVE_LOAD_LANE", "ARCHIVE_LOAD_SELECTION"}
    for path in paths:
        active = prior = False
        with path.open(encoding="utf-8", errors="strict") as source:
            for line_no, raw in enumerate(source, 1):
                line = raw.rstrip("\r\n")
                header = CAPTURE.fullmatch(line)
                if header:
                    identity, segment, utc, uptime = header.groups()
                    require(int(identity.split("-")[0]) == pid, "Load evidence PID mismatch")
                    require(capture_id in (None, identity), "Mixed load capture identities")
                    capture_id = identity
                    require(not captures or int(segment) > captures[-1]["segment"]
                            and int(uptime) >= captures[-1]["uptime_ms"],
                            "Duplicate or unordered load capture segments")
                    captures.append(dict(segment=int(segment), utc=utc,
                                         uptime_ms=int(uptime), file=path.name))
                    active, prior = True, False
                    continue
                if line == "=== CONTEXT FROM PRIOR SEGMENTS ===":
                    prior = True
                    continue
                if line == "=== END CONTEXT ===":
                    prior = False
                    continue
                if not active or prior:
                    continue
                match = THREADTIME.fullmatch(line)
                if not match:
                    continue
                wall, line_pid, tag, message = match.groups()
                kind = message.split(" ", 1)[0]
                if tag.strip() != "PitwallPlayback" or kind not in kinds:
                    continue
                require(int(line_pid) == pid, "Mixed load event PID")
                pairs = FIELD.findall(message)
                f = dict(pairs)
                require(len(f) == len(pairs), "Duplicate load event field")

                def integer(key, minimum=None):
                    try:
                        value = int(f[key])
                    except (KeyError, ValueError) as error:
                        raise ValueError("Missing or invalid load field " + key) from error
                    require(minimum is None or value >= minimum, "Invalid load field " + key)
                    return value

                def boolean(key):
                    require(f.get(key) in ("true", "false"), "Invalid load field " + key)
                    return f[key] == "true"

                policy, generation = integer("policyId", 1), integer("generation", 0)
                eligible = boolean("eligible")
                audio, caption = integer("audioChild", -1), integer("captionChild", -1)
                require(not eligible or (audio > 0 and (caption == -1 or caption > 0)
                        and audio != caption), "Invalid selected lane identity")
                pending_count = integer("observedPending", 0)
                require(pending_count <= 128, "Invalid observed policy pending count")
                stamp = integer("observedElapsedMs" if kind == "ARCHIVE_LOAD_LANE"
                                else "elapsedMs", 0)
                key = (policy, generation)
                if key not in groups:
                    require(len(groups) < 1024, "Too many load generations; split captures")
                    groups[key] = dict(policy_id=policy, generation=generation,
                        eligible=eligible, audio_child=audio, caption_child=caption,
                        first_ms=stamp, last_ms=stamp, decisions=0, selections=0,
                        sampled_peak_active_bytes=None, sampled_peak_default_bytes=None,
                        sampled_peak_paused_default_bytes=None, sampled_peak_pending=0,
                        decision_counts={}, lanes={}, pending={}, unselected_callbacks=0)
                g = groups[key]
                # Snapshot fields are synchronized in the policy. Their clock
                # can differ from the actual decision/callback by a looper turn.
                require((eligible, audio, caption) ==
                        (g["eligible"], g["audio_child"], g["caption_child"]),
                        "Inconsistent same-generation load selection")
                g["first_ms"], g["last_ms"] = min(g["first_ms"], stamp), max(g["last_ms"], stamp)
                g["sampled_peak_pending"] = max(g["sampled_peak_pending"], pending_count)
                g["last_location"] = dict(file=path.name, line=line_no, wall=wall)
                if kind == "ARCHIVE_LOAD_SELECTION":
                    g["selections"] += 1
                    continue
                if kind == "ARCHIVE_LOAD_DECISION":
                    require(f.get("scope") == "SAMPLED_DECISION", "Unknown load decision scope")
                    normal, actual = boolean("delegateContinue"), boolean("actualContinue")
                    playing, rebuffer = boolean("playWhenReady"), boolean("rebuffering")
                    integer("positionUs")
                    integer("bufferedUs", 0)
                    try:
                        speed = float(f["speed"])
                    except (KeyError, ValueError) as error:
                        raise ValueError("Invalid playback speed") from error
                    require(math.isfinite(speed) and speed > 0, "Invalid playback speed")
                    low, high = integer("targetLowUs", -1), integer("targetHighUs", -1)
                    default = low == high == -1
                    require(default or 0 <= low < high, "Inconsistent load target")
                    require(not actual or normal, "Actual loading overrides delegate denial")
                    require(not default or actual == normal, "Default decision changed delegate")
                    active_bytes = integer("activeBytes", 0)
                    g["decisions"] += 1
                    for metric, include in (
                        ("sampled_peak_active_bytes", True),
                        ("sampled_peak_default_bytes", default),
                        ("sampled_peak_paused_default_bytes", default and not playing)):
                        if include:
                            previous = g[metric]
                            g[metric] = active_bytes if previous is None else max(previous, active_bytes)
                    label = ("DEFAULT" if default else "MEASURED") + (
                        ":PLAY" if playing else ":PAUSE") + (
                        ":REBUFFER" if rebuffer else "") + (
                        ":DELEGATE_DENY" if not normal else ":CONTINUE" if actual else ":HOLD")
                    g["decision_counts"][label] = g["decision_counts"].get(label, 0) + 1
                    continue
                child, task = integer("child", 0), integer("task", 0)
                event_ms = integer("eventElapsedMs", 0)
                require(event_ms <= stamp, "Load callback clock after observation")
                event = f.get("event")
                require(event in ("START", "COMPLETE", "CANCEL", "ERROR", "ERROR_CANCELED"),
                        "Unknown load callback event")
                retry = integer("retry", -1)
                transferred = integer("bytesLoaded", 0)
                duration = integer("durationMs", 0)
                media_start, media_end = integer("mediaStartMs"), integer("mediaEndMs")
                role = ("VIDEO" if child == 0 else "AUDIO" if child == audio else
                        "CAPTION" if child == caption else None)
                if not eligible or role is None:
                    g["unselected_callbacks"] += 1
                    continue
                lane = g["lanes"].setdefault(role, dict(events={}, matched_completions=0,
                    matched_transferred_bytes=0, max_matched_service_ms=None,
                    unmatched_terminals=0, duplicate_starts=0, retry_starts=0))
                lane["events"][event] = lane["events"].get(event, 0) + 1
                pending = g["pending"]
                if event == "START":
                    require(retry >= 0, "Unknown retry count at load start")
                    old = pending.pop(task, None)
                    if old is not None:
                        lane["duplicate_starts"] += 1
                    if retry != 0:
                        lane["retry_starts"] += 1
                    # Do not treat a duplicate or retried start as a clean sample.
                    require(len(pending) < 4096, "Too many unmatched child starts; split capture")
                    pending[task] = (child, event_ms, retry == 0 and old is None)
                else:
                    old = pending.pop(task, None)
                    if old is None or old[0] != child or old[1] > event_ms or not old[2]:
                        lane["unmatched_terminals"] += 1
                    elif event == "COMPLETE" and transferred > 0 and 500 <= media_end-media_start <= 15000:
                        lane["matched_completions"] += 1
                        lane["matched_transferred_bytes"] += transferred
                        prev = lane["max_matched_service_ms"]
                        lane["max_matched_service_ms"] = duration if prev is None else max(prev, duration)
    require(captures and groups, "No scoped M66 load diagnostic evidence")
    for g in groups.values():
        g["unclosed_selected_starts"] = len(g.pop("pending"))
    ordered = sorted(groups.values(), key=lambda x: (x["policy_id"], x["generation"]))
    transitions = []
    for first, second in zip(ordered, ordered[1:]):
        if first["policy_id"] != second["policy_id"]:
            continue
        if (first["audio_child"], first["caption_child"]) != (second["audio_child"], second["caption_child"]):
            transitions.append(dict(policy_id=first["policy_id"], before_generation=first["generation"],
                after_generation=second["generation"], before_audio=first["audio_child"],
                after_audio=second["audio_child"], before_caption=first["caption_child"],
                after_caption=second["caption_child"], before_last_ms=first["last_ms"],
                after_first_ms=second["first_ms"],
                before_sampled_peak_active_bytes=first["sampled_peak_active_bytes"],
                after_sampled_peak_paused_default_bytes=second["sampled_peak_paused_default_bytes"]))
    return dict(scope="DIAGNOSTIC_INVENTORY_ONLY", pid=pid, capture_id=capture_id,
        segments=captures, generations=ordered, observed_selection_transitions=transitions,
        exact_scheduler_replay="NOT_MEASURED", pre_enqueue_pending_bytes="NOT_MEASURED",
        sample_queue_residency="NOT_MEASURED", causal_attribution="NOT_ESTABLISHED",
        physical_release="NOT_ELIGIBLE")


def p95(values):
    return sorted(values)[math.ceil(len(values) * .95) - 1]


def window(rows, begin, end):
    require(type(begin) is int and type(end) is int and 0 <= begin < end,
            "Invalid observation interval")
    part = [r for r in rows if begin <= r["uptimeMs"] <= end]
    require(len(part) >= 2 and part[0]["uptimeMs"] - begin <= 15000 and
            end - part[-1]["uptimeMs"] <= 15000 and
            all(b["uptimeMs"] - a["uptimeMs"] <= 15000 for a, b in zip(part, part[1:])),
            "Incomplete or sparse memory observation window")
    return part


def evaluate_run(run, root, candidate=False):
    require(SHA.fullmatch(str(run.get("commit", ""))) and
            DIGEST.fullmatch(str(run.get("apk_sha256", ""))), "Missing immutable build identity")
    require(type(run.get("pid")) is int and run["pid"] > 0, "Missing process ID")
    scenario = run["scenario"]
    require(all(k in scenario and scenario[k] is not None and scenario[k] != "" for k in MATCH),
            "Incomplete matched scenario")
    require(scenario["delivery"] in ("PHONE", "ANDROID_TV", "GOOGLE_CAST", "PITWALL_CAST") and
            scenario["decoder_mode"] in ("SINGLE", "MULTIPLE") and
            scenario["protection"] in ("CLEAR_HEVC", "WIDEVINE_HEVC") and
            scenario["overlay"] in ("OFF", "MAP", "TOWER", "BOTH") and
            scenario["speed"] in (1, 1.5) and type(scenario["feed_count"]) is int and
            scenario["feed_count"] > 0 and type(scenario["software_drm"]) is bool and
            scenario["screen_state"] in ("ON", "OFF") and
            scenario["display_policy"] in ("FIXED", "ADAPTIVE"), "Invalid scenario")
    require(type(scenario["thermal_start"]) is int and scenario["thermal_start"] in range(3) and
            type(run["thermal_end"]) is int and run["thermal_end"] in range(3) and
            abs(run["thermal_end"] - scenario["thermal_start"]) <= 1, "Thermally confounded run")
    require(number(scenario["display_hz"]) > 0, "Invalid display rate")
    require(isinstance(scenario["output_geometry"], str) and scenario["output_geometry"].strip() and
            type(scenario["playback_start_ms"]) is int and scenario["playback_start_ms"] >= 0,
            "Missing matched output geometry or replay timestamp")
    require(run.get("profiled") is False, "Profiler sessions cannot establish PSS acceptance")
    log = artifact(root, run["memory_log"])
    # Separate evidence for actual output and functional checks, reviewed by owner.
    artifact(root, run["presentation_evidence"])
    require(run.get("quality_and_function_review") == "PASS", "Quality/function review not PASS")
    rows = read_samples(log, run["pid"], candidate)
    idle_begin, idle_end = run["idle_ms"]
    active_begin, active_end = run["active_ms"]
    stop = run["terminal_stop_ms"]
    require(type(stop) is int and idle_end < active_begin < active_end <= stop and
            active_end - active_begin == 600000 and idle_end - idle_begin >= 30000,
            "Expected ordered idle, fixed 10-minute active and terminal intervals")
    idle = window(rows, idle_begin, idle_end)
    active = window(rows, active_begin, active_end)
    after = window(rows, stop + 120000, stop + 150000)
    owners = ("sceneGraphicsOwners", "media3ParkedInUseBytes", "media3InUseBytes",
              "nativeFragmentCapacityBytes")
    require(all(r["sceneUnverifiedRetirements"] == idle[0]["sceneUnverifiedRetirements"]
                for r in active + after), "Unverified graphics retirement")
    if candidate:
        owners += CANDIDATE_TERMINAL_FIELDS
        require(all(r[key] == idle[0][key] for r in active + after for key in CANDIDATE_FAILURE_FIELDS),
                "Unverified Media3 retirement")
    require(all(r[key] == 0 for r in after for key in owners), "Terminal owner still retained")
    require(all(r["media3ParkedInUseBytes"] == 0 for r in active), "Parked media still allocated")
    def metric(key, divisor):
        values = [r[key] / divisor for r in active]
        return max(values), p95(values)
    pss, pss95 = metric("pssKiB", 1024)
    graphics, graphics95 = metric("platformGraphicsKiB", 1024)
    media3, _ = metric("media3InUseBytes", MIB)
    free, _ = metric("media3FreePoolBytes", MIB)
    native, _ = metric("nativeFragmentCapacityBytes", MIB)
    allocations = active[-1]["nativeOwnedOutputAllocations"] - active[0]["nativeOwnedOutputAllocations"]
    reuses = active[-1]["nativeOwnedOutputReuses"] - active[0]["nativeOwnedOutputReuses"]
    require(allocations >= 0 and reuses >= 0, "Native counters reset")
    return {"pss_peak_mib": pss, "pss_p95_mib": pss95,
            "graphics_peak_mib": graphics, "graphics_p95_mib": graphics95,
            "media3_peak_mib": media3, "media3_free_peak_mib": free,
            "native_capacity_peak_mib": native,
            "graphics_residual_mib": max(0, max(r["platformGraphicsKiB"] for r in after) / 1024
                                        - statistics.median(r["platformGraphicsKiB"] for r in idle) / 1024),
            "native_reuse_pct": 100 * reuses / (allocations + reuses) if allocations + reuses else None}


def reference(s):
    return (s["device"] == "SM-S908E" and s["delivery"] == "PHONE" and
            s["source_profile"] == "1080p+3x540p@50" and s["feed_count"] == 4 and
            s["protection"] == "CLEAR_HEVC" and s["decoder_mode"] == "SINGLE" and s["speed"] == 1)


def evaluate(manifest, root):
    require(manifest.get("schema_version") == 1, "Unknown memory evidence schema")
    # Legacy v1 manifests remain compatible. An explicitly nonphysical scope
    # may never enter the release evaluator. This is not artifact authentication.
    require(manifest.get("evidence_scope", "PHYSICAL_ANDROID") == "PHYSICAL_ANDROID",
            "Nonphysical evidence cannot establish physical acceptance")
    require("atlas_experiment" not in manifest,
            "Atlas geometry experiment requires separate raw monotonic binding; not release eligible")
    pairs = manifest["pairs"]
    require(isinstance(pairs, list) and pairs, "No paired evidence")
    identity = tuple(manifest.get(k, "") for k in
                     ("baseline_commit", "baseline_apk_sha256", "candidate_commit", "candidate_apk_sha256"))
    require(all(isinstance(v, str) for v in identity) and SHA.fullmatch(identity[0]) and
            DIGEST.fullmatch(identity[1]) and SHA.fullmatch(identity[2]) and DIGEST.fullmatch(identity[3])
            and identity[0] != identity[2] and identity[1] != identity[3],
            "Missing distinct fixed baseline and candidate identities")
    groups = {}
    used_logs = set()
    used_presentations = set()
    for pair in pairs:
        a, b = pair["baseline"], pair["candidate"]
        require(a["scenario"] == b["scenario"], "Mismatched paired scenario")
        require((a["commit"], a["apk_sha256"], b["commit"], b["apk_sha256"]) == identity,
                "Run does not match fixed baseline and candidate identities")
        for run in (a, b):
            digest = run["memory_log"]["sha256"]
            require(digest not in used_logs, "Reused memory evidence")
            used_logs.add(digest)
            presentation_digest = run["presentation_evidence"]["sha256"]
            require(presentation_digest not in used_presentations, "Reused presentation evidence")
            used_presentations.add(presentation_digest)
        # Group on the complete scenario, including any additional operator
        # fields (e.g. selected feed IDs or actual coded format), not a subset
        # that could pool different workloads into three apparent repetitions.
        key = json.dumps(a["scenario"], sort_keys=True, separators=(",", ":"), allow_nan=False)
        group = groups.setdefault(key, [])
        group.append((a, b, evaluate_run(a, root), evaluate_run(b, root, candidate=True)))
    reports = []
    for group in groups.values():
        require(len(group) >= 3, "At least three independent paired repetitions required")
        require(len({(a["commit"], a["apk_sha256"], b["commit"], b["apk_sha256"])
                     for a, b, _, _ in group}) == 1, "Mixed APK identities within route")
        scenario = group[0][0]["scenario"]
        before = {k: statistics.median(x[2][k] for x in group) for k in LOWER}
        after = {k: statistics.median(x[3][k] for x in group) for k in LOWER}
        reasons = []
        for key in LOWER:
            # Fixed conservative initial tolerance; no ratcheting baseline.
            if after[key] > before[key] + max(5, before[key] * .02):
                reasons.append(key + " regressed")
        # A group median must not conceal an individual peak or residual regression.
        for _, _, baseline_result, candidate_result in group:
            for key in (*LOWER, "pss_peak_mib", "graphics_peak_mib", "graphics_residual_mib"):
                baseline_value = baseline_result[key]
                if candidate_result[key] > baseline_value + max(5, baseline_value * .02):
                    reasons.append(key + " paired repetition regressed")
        if reference(scenario):
            for _, _, _, result in group:
                for key, limit in REF.items():
                    actual = result[key]
                    if actual is None or (key == "native_reuse_pct" and actual < limit) or (
                            key != "native_reuse_pct" and (actual > limit or
                            (key in ("pss_peak_mib", "graphics_peak_mib") and actual == limit))):
                        reasons.append(key + " reference target failed")
        reports.append({"scenario": scenario, "pairs": len(group),
                        "baseline": before, "candidate": after,
                        "paired_results": [
                            {"baseline": baseline_result, "candidate": candidate_result}
                            for _, _, baseline_result, candidate_result in group
                        ],
                        "issues": sorted(set(reasons))})
    require(any(reference(r["scenario"]) for r in reports), "Missing fixed S22 reference scenario")
    return {"baseline_commit": identity[0], "baseline_apk_sha256": identity[1],
            "candidate_commit": identity[2], "candidate_apk_sha256": identity[3],
            "routes": reports, "issues": sum(bool(r["issues"]) for r in reports),
            "physical_release": "OWNER_REVIEW_AND_FULL_DEVICE_MATRIX_REQUIRED"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path, nargs="?")
    parser.add_argument("--inspect-atlas", type=Path, nargs="+", metavar="LOG")
    parser.add_argument("--inspect-load", type=Path, nargs="+", metavar="LOG")
    parser.add_argument("--pid", type=int)
    args = parser.parse_args()
    if args.inspect_load is not None:
        if args.manifest is not None or args.inspect_atlas is not None or args.pid is None:
            parser.error("--inspect-load LOG [LOG ...] requires --pid and no manifest/atlas option")
        try:
            result = inspect_load_log(args.inspect_load, args.pid)
        except (ValueError, TypeError, OSError) as error:
            parser.error(str(error))
        print(json.dumps(result, indent=2, sort_keys=True))
        return 0
    if args.inspect_atlas is not None:
        if args.manifest is not None or args.pid is None:
            parser.error("--inspect-atlas LOG [LOG ...] requires --pid and no manifest")
        try:
            result = inspect_atlas_log(args.inspect_atlas, args.pid)
        except (ValueError, TypeError, OSError) as error:
            parser.error(str(error))
        print(json.dumps(result, indent=2, sort_keys=True))
        return 0
    if args.manifest is None or args.pid is not None:
        parser.error("provide a physical evidence manifest, or --inspect-atlas LOG --pid PID")
    try:
        result = evaluate(json.loads(args.manifest.read_text()), args.manifest.parent)
    except (KeyError, TypeError, ValueError, OSError) as error:
        parser.error(str(error))
    print(json.dumps(result, indent=2, sort_keys=True))
    return int(bool(result["issues"]))


if __name__ == "__main__":
    raise SystemExit(main())
