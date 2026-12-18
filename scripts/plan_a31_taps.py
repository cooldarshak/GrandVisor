"""Summarize manual tap logs in session order, including superseded actions."""
import argparse
from collections import Counter
import json
import math
from pathlib import Path
import zipfile

from plan_a31_routes import output_callbacks


def valid(value):
    return type(value) in (float,int) and math.isfinite(value) and value >= 0


def picker_publication(trace):
    """A cache publication proves composition input, never display or audio."""
    receipt = trace.get("warmedMetadataConsumption")
    output = trace.get("verifiedPickerOutput")
    if receipt is None and output is None:
        return dict(state="NOT_OBSERVED")
    if not isinstance(receipt,dict) or receipt.get("scope")!="EXACT_PROMOTED_PICKER_RECEIPT":
        return dict(state="UNKNOWN_RECEIPT")
    if receipt.get("preparedFragment") is not True:
        return dict(state="NOT_PREPARED")
    if type(receipt.get("fragments")) is not int or receipt["fragments"]<=0:
        return dict(state="NO_FRAGMENT_TRANSFER")
    if output is None:
        return dict(state="TRANSFER_WITHOUT_PUBLICATION")
    sources = trace.get("requestedSources")
    if (not isinstance(output,dict) or output.get("scope")!="VERIFIED_GROUP_CACHE_PUBLICATION" or
            not all(type(receipt.get(k)) is int and receipt[k]>0 and type(output.get(k)) is int and
                    output[k]==receipt[k] for k in ("cacheEpoch","receipt")) or
            not all(type(output.get(k)) is int and output[k]>=minimum for k,minimum in
                    (("atlasSession",1),("productionEpoch",0),("group",0),("bytes",1),("sourceIndex",0))) or
            type(output.get("nativeOutput")) is not bool or not isinstance(sources,list) or
            not output["sourceIndex"]<len(sources)<=8):
        return dict(state="MISMATCHED_PICKER_OUTPUT")
    prepared = trace.get("cameraPreparation") or []
    if prepared and (not isinstance(prepared,list) or not isinstance(prepared[-1],dict) or
                     prepared[-1].get("outcome")!="READY" or type(prepared[-1].get("group")) is not int or
                     output["group"]!=prepared[-1]["group"]):
        return dict(state="OTHER_OR_UNCONFIRMED_GROUP")
    return dict(state="VERIFIED_NATIVE_GROUP" if output["nativeOutput"] else "VERIFIED_REFERENCE_GROUP",
                inputBytes=output["bytes"],group=output["group"])


def picker_delivery(trace):
    """Require completed local Media3 input from the exact published cache entry.
    Never infer output, motion or sound from a full read. A superseded action
    stays in the denominator without attributing bytes to the replacement.
    """
    delivery = trace.get("pickerDelivery")
    if delivery is None:
        return dict(state="NO_COMPLETE_READ")
    published = picker_publication(trace)
    if "inputBytes" not in published:
        return dict(state="UNQUALIFIED_PUBLICATION")
    if trace.get("outcome") != "MOVING_REQUESTED_ATLAS":
        return dict(state="UNCONFIRMED_ACTION")
    output = trace["verifiedPickerOutput"]
    if not isinstance(delivery, dict) or delivery.get("scope") != "COMPLETE_LOCAL_MEDIA3_READ":
        return dict(state="BAD_DELIVERY")
    for key in ("receipt","cacheEpoch","atlasSession","productionEpoch","group","sourceIndex",
                "bytes","publication","outputBytes","action","tapMonotonicNs"):
        if (type(delivery.get(key)) is not int or type(output.get(key)) is not int
                or delivery[key] != output[key] or delivery[key] < 0):
            return dict(state="WRONG_PUBLICATION")
    stages = trace.get("actionStages") or {}
    if (any(type(value) is not int or value != delivery[key] for key,value in (
            ("action", trace.get("id")), ("tapMonotonicNs", trace.get("tapMonotonicNs")),
            ("action", stages.get("action")), ("tapMonotonicNs", stages.get("startMonotonicNs"))))
            or delivery["publication"] == 0 or delivery["outputBytes"] == 0
            or type(delivery.get("readBytes")) is not int or delivery["readBytes"] != delivery["outputBytes"]
            or type(delivery.get("reader")) is not int or delivery["reader"] < 1
            or type(delivery.get("deliveryEpoch")) is not int or delivery["deliveryEpoch"] < 0):
        return dict(state="INVALID_READ")
    clocks = [delivery.get(k) for k in ("tapMonotonicNs","requestNs","leaseNs","completeNs")]
    clocks.append((trace.get("outputCallbacksAfter") or {}).get("monoNs"))
    if not all(type(x) is int for x in clocks) or clocks != sorted(clocks):
        return dict(state="INVALID_READ_CLOCK")
    queue = trace.get("cameraQueue")
    if queue and (type(queue.get("group")) is not int or queue["group"] != delivery["group"]):
        return dict(state="OTHER_QUEUE_GROUP")
    return dict(state="COMPLETE_LOCAL_MEDIA3_READ", warmedInputBytes=delivery["bytes"],
                composedReadBytes=delivery["readBytes"], reader=delivery["reader"],
                leaseWaitMs=(clocks[2]-clocks[1])/1e6, readMs=(clocks[3]-clocks[2])/1e6)


def retained_motion(row, sources):
    """Summarize observed EGL intervals without inferring continuous display."""
    feeds = row.get("retainedEglByFeed")
    if not feeds:
        return dict(state="UNOBSERVED")
    if not isinstance(feeds, dict) or not isinstance(sources, list):
        return dict(state="INVALID")
    ids, gaps = set(), []
    for label, sample in feeds.items():
        if label not in sources or not isinstance(sample, dict):
            return dict(state="INVALID")
        tile, pairs, segments = (sample.get(k) for k in ("tileId","advancingPairs","confirmedSegments"))
        gap, last = sample.get("longestObservedGapMs"), sample.get("lastAdvancingMs")
        if (not all(type(v) is int and v >= 0 for v in (tile,pairs,segments)) or
                tile in ids or segments > pairs or bool(pairs) != bool(segments)):
            return dict(state="INVALID")
        ids.add(tile)
        if pairs == 0:
            if gap is not None or last is not None:
                return dict(state="INVALID")
            continue
        if not valid(gap) or not valid(last) or not 0 < gap <= last:
            return dict(state="INVALID")
        gaps.append(gap)
    return dict(state="OBSERVED" if len(gaps)==len(feeds) else "PARTIAL",
                requested=len(feeds), observed=len(gaps), longestMs=max(gaps,default=None),
                over100ms=sum(gap>100 for gap in gaps))


def tap(row):
    action, stamp = row.get("id"), row.get("tapMonotonicNs")
    sources = row.get("requestedSources") or []
    if not isinstance(sources,list) or not all(isinstance(k,str) and k for k in sources):
        return dict(id=action,reason="INVALID_SOURCES",motionMs=None,codecMs=None)
    out = dict(id=action, outcome=row.get("outcome"), feeds=len(sources), callbacks=output_callbacks(row),
               motionMs=None, installMs=None, preparedToCodecMs=None, codecMs=None, boundaryGroup=None,
               physicalPresentation="UNVERIFIED")
    stages = row.get("actionStages") or {}
    if (type(action) is not int or type(stamp) is not int or stamp < 0 or
            stages.get("action") != action or stages.get("startMonotonicNs") != stamp):
        return dict(out, reason="UNMATCHED_ACTION")
    end = (row.get("outputCallbacksAfter") or {}).get("monoNs")
    if type(end) is not int or end <= stamp:
        return dict(out,reason="MISSING_END_CLOCK")
    duration = (end-stamp)/1e6
    out["durationMs"] = duration
    out["pickerPublication"] = picker_publication(row)
    out["pickerDelivery"] = picker_delivery(row)
    for key,name in (("nextUiFrameCallbackMs","feedbackMs"),("longestObservedEglGapWithinInteractionMs","eglGapMs")):
        value = row.get(key)
        out[name] = value if valid(value) and value <= duration else None
    for kind,field in (("INSTALL","installMs"),("CODEC","codecMs")):
        spans = [s for s in stages.get("spans",[]) if s.get("stage")==kind and s.get("result")=="COMPLETE"]
        if len(spans)!=1:
            continue
        start,stop = (spans[0].get(k) for k in ("beginNs","endNs"))
        if valid(start) and valid(stop) and start <= stop <= end-stamp:
            out[field] = stop/1e6
    attempts = row.get("cameraPreparation") or []
    if attempts and attempts[-1].get("outcome")=="READY":
        lease=attempts[-1]
        start,elapsed = lease.get("beginFromIntentUs"),lease.get("elapsedUs")
        if valid(start) and valid(elapsed) and out["codecMs"] is not None:
            ready=(start+elapsed)/1000
            if ready <= out["codecMs"]:
                out.update(preparedToCodecMs=out["codecMs"]-ready, boundaryGroup=lease.get("group"),
                           readyMs=ready, retained=lease.get("retainedCacheHit"))
    queue_times(row,out)
    out["retainedMotion"]=retained_motion(row,sources)
    out["motionMs"]=motion_time(row,sources,duration)
    out["directCodecFrameMs"] = direct_codec_frame(row, sources, duration)
    out["input"] = input_stages(row)
    if out["directCodecFrameMs"] is not None and out["input"]["state"] in ("HANDLER_ONLY", "VIEWER_FRAME_SUBMITTED"):
        out["input"]["handlerToDirectCodecCallbackMs"] = out["directCodecFrameMs"] + (stamp-row["input"]["handlerNs"])/1e6
    return out


def direct_codec_frame(row, sources, duration):
    """Report the app's single-source callback without inferring visible motion."""
    frame = row.get("firstRequestedDirectCodecCallbackMs")
    render = row.get("firstRequestedDirectCodecRenderElapsedMs")
    if (len(sources) == 1 and row.get("scope") == "DIRECT_CODEC_CALLBACK_NOT_PHYSICAL"
            and row.get("outcome") == "DIRECT_CODEC_FRAME_PIXEL_TIMING_UNVERIFIED"
            and valid(frame) and frame <= duration and type(render) is int and render >= 0
            and all(type(row.get(key)) is int and row[key] >= minimum for key, minimum in (
                ("directOutputOwner", 1), ("directOutputFrameSerial", 1),
                ("directOutputSurfaceGeneration", 1), ("directOutputSeekSerial", 0)))):
        return frame
    return None


def input_stages(row):
    """Validate app input, viewer submission and camera motion on their stated clocks."""
    receipt = row.get("input")
    if not isinstance(receipt, dict):
        return {"state": "UNOBSERVED"}
    kind = receipt.get("source")
    handler = receipt.get("handlerNs")
    anchor = row.get("tapMonotonicNs")
    end = (row.get("outputCallbacksAfter") or {}).get("monoNs")
    if (receipt.get("result") != "ACCEPTED" or not all(type(v) is int for v in (handler, anchor, end))
            or not 0 <= handler <= anchor <= end
            or kind not in ("ANDROID_POINTER_DISPATCH", "NON_POINTER_BUTTON_ACTIVATION", "APP_SCRIPTED_HANDLER")):
        return {"state": "INVALID_INPUT"}
    result = {"state": "HANDLER_ONLY", "source": kind, "physicalPresentation": "UNVERIFIED"}
    down_dispatch = receipt.get("touchDownDispatchNs")
    up_dispatch = receipt.get("touchUpDispatchNs")
    if kind == "ANDROID_POINTER_DISPATCH":
        down, up = (receipt.get(k) for k in ("touchDownUptimeMs", "touchUpUptimeMs"))
        dispatch_uptime = receipt.get("touchUpDispatchUptimeMs")
        if (not all(type(v) is int for v in (down, up, dispatch_uptime, up_dispatch)) or not 0 <= down <= up <= dispatch_uptime
                or not 0 <= up_dispatch <= handler or receipt.get("touchDispatchScope") != "ANDROID_POINTER_OR_INJECTED"):
            return {"state": "INVALID_POINTER_CLOCK"}
        result.update(gestureMs=up-down, eventToDispatchMs=dispatch_uptime-up, dispatchToHandlerMs=(handler-up_dispatch)/1e6)
        if down_dispatch is not None:
            if type(down_dispatch) is not int or not 0 <= down_dispatch <= up_dispatch:
                return {"state": "INVALID_POINTER_CLOCK"}
            result["touchDownDispatchToHandlerMs"] = (handler-down_dispatch)/1e6
    elif up_dispatch is not None or down_dispatch is not None:
        return {"state": "INVALID_POINTER_SOURCE"}
    submitted = receipt.get("feedbackFrameCommitNs")
    if submitted is not None:
        if (type(submitted) is not int or not handler <= submitted <= end
                or receipt.get("feedbackScope") != "VIEWER_HWUI_FRAME_SUBMITTED_AFTER_PICKER_CLOSED"):
            return {"state": "INVALID_SUBMISSION_CLOCK"}
        result.update(state="VIEWER_FRAME_SUBMITTED", handlerToSubmissionMs=(submitted-handler)/1e6)
        if up_dispatch is not None:
            result["dispatchToSubmissionMs"] = (submitted-up_dispatch)/1e6
            result["completedTapToSubmissionMs"] = result["eventToDispatchMs"] + result["dispatchToSubmissionMs"]
            if down_dispatch is not None:
                result["touchDownDispatchToSubmissionMs"] = (submitted-down_dispatch)/1e6
    requested = row.get("requestedSources")
    additions = row.get("addedSources")
    if (isinstance(additions, list) and additions and isinstance(requested, list)
            and all(isinstance(source, str) and source in requested for source in additions)
            and len(set(additions)) == len(additions)
            and motion_time(row, requested, (end-anchor)/1e6) is not None):
        per_feed = row["firstMovingFrameByFeed"]
        result["addedFeedEglMsFromHandler"] = {
            source: per_feed[source]["tapToEglMs"] + (anchor-handler)/1e6 for source in additions
        }
    return result


def queue_times(row,out):
    queue = row.get("cameraQueue") or {}
    if not queue:
        return
    if (type(queue.get("group")) is not int or queue["group"] < 0 or
            type(out.get("boundaryGroup")) is not int or queue["group"] != out["boundaryGroup"]):
        out["queueIssue"]="UNMATCHED_GROUP"
        return
    clocks = [queue.get(k+"FromTapNs") for k in ("armed","claim","opened","submitted")]
    if (all(type(t) is int and t>=0 for t in clocks) and clocks==sorted(clocks) and
            out["readyMs"] <= clocks[0]/1e6 and clocks[-1]/1e6 <= out["codecMs"]):
        out["queueMs"] = dict(zip(("armToClaim","claimToOpen","openToSubmission"),
                                   [(b-a)/1e6 for a,b in zip(clocks,clocks[1:])]))
    else:
        out["queueIssue"]="BAD_CLOCK"


def motion_time(row,sources,duration=math.inf):
    motion = row.get("firstMovingRequestedAtlasEglMs")
    per_feed = row.get("firstMovingFrameByFeed") or {}
    if not isinstance(per_feed,dict) or not all(isinstance(per_feed.get(k),dict) for k in sources):
        return None
    times = [(per_feed.get(k) or {}).get("tapToEglMs") for k in sources]
    epoch = row.get("firstMovingCodecEpoch")
    generation = row.get("firstMovingAtlasGeneration")
    if (sources and len(set(sources)) == len(sources) and row.get("hasMovingRequestedEglEdge") is True and
            row.get("eglMotionEvidence") == "MATCHED_ATLAS_MOTION" and
            all(type(t) is int and t >= 0 for t in (epoch,generation,row.get("firstMovingCodecPtsUs"))) and
            type(row.get("qualifiedEglFrames")) is int and row["qualifiedEglFrames"] >= 2 and
            all(type(per_feed[k].get("atlasGeneration")) is int and per_feed[k]["atlasGeneration"] == generation
                and ("codecEpoch" not in per_feed[k] or (type(per_feed[k]["codecEpoch"]) is int and
                     per_feed[k]["codecEpoch"] == epoch))
                and type(per_feed[k].get("programmePtsUs")) is int and per_feed[k]["programmePtsUs"] >= 0
                for k in sources) and
            all(valid(t) and t <= duration for t in [motion,*times])):
        return max(motion,*times)
    return None


def audit(rows):
    def identity(row):
        key = row.get("id"), row.get("tapMonotonicNs")
        return key if all(type(t) is int for t in key) else None
    counts=Counter(identity(r) for r in rows)
    results=[]
    for row in rows:
        key = identity(row)
        if key is None:
            results.append(dict(reason="MISSING_ACTION"))
        elif counts[key]!=1:
            results.append(dict(id=row.get("id"),reason="DUPLICATE_ACTION"))
        else:
            try:
                results.append(tap(row))
            except (AttributeError,TypeError,KeyError,IndexError,OverflowError):
                results.append(dict(id=row["id"],reason="INVALID_RECORD"))
    return dict(total=len(results), withCodec=sum(r.get("codecMs") is not None for r in results),
                withDirectCodecFrame=sum(r.get("directCodecFrameMs") is not None for r in results),
                withMotion=sum(r.get("motionMs") is not None for r in results),
                outcomes=Counter(r.get("outcome","INVALID") for r in results), actions=results)


def launches(rows):
    """Report event evidence only. A FINISHED event can still describe a failed run."""
    groups = {}
    invalid = 0
    for row in rows:
        key = row.get("request") if isinstance(row, dict) else None
        if not isinstance(key, str) or not key.strip():
            invalid += 1
            continue
        groups.setdefault(key, []).append(row)
    results = []
    for key, events in groups.items():
        action, tap_ms = (events[0].get(k) for k in ("action", "tapElapsedMs"))
        last = tap_ms
        allowed = ("BLOCKED", "CHECKING" if action in ("REMAINING","QUALIFICATION_REMAINING") else "STARTING")
        state = "NO_TERMINAL_EVENT"
        for event in events:
            clock, phase = event.get("eventElapsedMs"), event.get("phase")
            if (action not in ("COMPLETE","REMAINING","QUICK","EXTENDED","QUALIFICATION","QUALIFICATION_REMAINING") or
                    event.get("action") != action or type(last) is not int or
                    type(event.get("tapElapsedMs")) is not int or event["tapElapsedMs"] != tap_ms or
                    type(clock) is not int or not 0 <= last <= clock or phase not in allowed):
                state = "INVALID_SEQUENCE"
                break
            last = clock
            allowed = {"CHECKING":("STARTING","BLOCKED"),"STARTING":("RUNNING","BLOCKED"),
                       "RUNNING":("FINISHED",)}.get(phase, ())
            if not allowed:
                state = phase
        result = dict(request=key, action=action, state=state, phases=[e.get("phase") for e in events])
        if state != "INVALID_SEQUENCE":
            result.update(firstEventMs=events[0]["eventElapsedMs"]-tap_ms,
                          lastEventMs=last-tap_ms, reason=events[-1].get("reason"))
        results.append(result)
    return dict(requests=len(groups), missingId=invalid, states=Counter(r["state"] for r in results),
                attempts=results, visibleFeedback="UNVERIFIED", savedResults="UNVERIFIED")


def read(path, admission=None, rejected_input=None, *, keep_record=None):
    def parse(lines):
        for line in lines:
            if line.startswith(b"SELECTION_RESULT "):
                if keep_record is not None and not keep_record(line):
                    continue
                try:
                    row = json.loads(line.split(b" ",1)[1])
                    yield row if isinstance(row, dict) else {}
                except ValueError:
                    yield {}
            elif admission is not None and b"PLAN_A22_ADMISSION " in line:
                if keep_record is not None and not keep_record(line):
                    continue
                try:
                    admission.append(json.loads(line.split(b"PLAN_A22_ADMISSION ",1)[1]))
                except ValueError:
                    admission.append(None)
            elif rejected_input is not None and b"A31_PICKER_INPUT " in line:
                if keep_record is not None and not keep_record(line):
                    continue
                try:
                    event = json.loads(line.split(b"A31_PICKER_INPUT ", 1)[1])
                    result = event.get("result") if isinstance(event, dict) else None
                    if not isinstance(result, str) or not (
                        result.startswith("REJECTED_") or result in {"TOUCH_CANCELLED", "TOUCH_UP_WITHOUT_HANDLER"}
                    ):
                        raise ValueError("Picker rejection marker has no matching outcome")
                    rejected_input.append(event)
                except ValueError:
                    rejected_input.append({"result": "INVALID_REJECTION"})
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as archive:
            for member in archive.infolist():
                if member.filename.lower().endswith((".log",".txt")):
                    with archive.open(member) as lines:
                        yield from parse(lines)
    else:
        with path.open("rb") as lines:
            yield from parse(lines)


def audit_exports(paths):
    """Merge chronological exports, retaining repeated events within an export.

    A ZIP and a loose log can copy the exact same source line. Use the most
    occurrences seen in any one input, including all members of a ZIP. Keep
    differing source lines so that conflicting action identities still fail.
    """
    seen = Counter()
    rows, events, rejected = [], [], []
    copied = 0
    for path in paths:
        occurrences = Counter()

        def keep_record(line):
            nonlocal copied
            record = line.rstrip(b"\r\n")
            occurrences[record] += 1
            if occurrences[record] > seen[record]:
                return True
            copied += 1
            return False

        rows.extend(read(path, events, rejected, keep_record=keep_record))
        seen |= occurrences

    summary = audit(rows)
    summary["copiedRecordsRemoved"] = copied
    summary["launches"] = launches(events)
    summary["pickerRejections"] = {"counts": Counter(row["result"] for row in rejected), "events": rejected}
    return summary


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", type=Path, nargs="+", help="Log files or ZIP exports in session order")
    summary = audit_exports(parser.parse_args().logs)
    print(json.dumps(summary, indent=2,allow_nan=False))
