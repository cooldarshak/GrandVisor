"""Audit the local player and receiver snapshots already collected by GrandVisor.
The timeline is sampled. Never infer uninterrupted motion or native ownership from a setting.
"""
from collections import Counter
import json
import re


def natural(x):
    return type(x) is int and x >= 0


def present(x):
    return natural(x) and x > 0


LOCAL_ROLES = {"SELECTED", "CLEAR_VIDEO", "ROLLING_VIDEO", "ROLLING_PROGRAMME", "SELECTED_CAPTION_SOURCE"}
LOCAL_OUTPUTS = {"UNATTACHED", "DIRECT_SURFACE_VIEW", "DIRECT_TEXTURE_VIEW",
                 "COMPOSED_SURFACE_VIEW", "COMPOSED_TEXTURE_VIEW"}
AVC_PHASES = ("PREPARING", "OVERLAP", "HANDOFF", "SINGLE_ACTIVE", "RETIRING")
AVC_ROUTES = tuple("AVC_" + phase for phase in AVC_PHASES)
_UNPARSED = object()


def avc_decoder_owners(frame, flags):
    """The generation counter is a high-water mark, separate from the Media3 host."""
    if "avcDecoderOwners" not in frame:
        return None
    data = frame["avcDecoderOwners"]
    if isinstance(data, dict) and all(natural(data.get(k)) for k in ("generation", "owned", "releaseFailures")):
        generation = data["generation"]
        live, running = data.get("live"), data.get("running")
        if (all(isinstance(ids, list) and all(present(i) and i <= generation for i in ids)
                and len(ids) == len(set(ids)) for ids in (live, running))
                and live == sorted(live) and set(running) <= set(live)
                and data["owned"] == len(live) + data["releaseFailures"] <= generation):
            if data["releaseFailures"]:
                flags.append("AVC_DECODER_RELEASE_FAILURE")
            return {key: data[key] for key in ("generation", "owned", "live", "running", "releaseFailures")}
    flags.append("INVALID_AVC_DECODER_OWNERS")
    return None


def single_avc_generation(frame, avc, total, player_decoders):
    """A sampled codec identity says nothing about its surface or presentation."""
    if (avc is None or not natural(total) or total != 1
            or not natural(player_decoders) or player_decoders != 0
            or avc["owned"] != 1 or avc["releaseFailures"] or avc["running"] != [avc["generation"]]):
        return None
    generation = avc["generation"]
    if "avcGeneration" in frame and (not present(frame["avcGeneration"]) or frame["avcGeneration"] != generation):
        return None
    return generation


def local_owners(frame, flags, avc=_UNPARSED):
    raw = frame.get("localPlaybackOwners")
    if raw is None:
        return None
    if not isinstance(raw, list):
        flags.append("INVALID_DECODER_OWNER_INVENTORY")
        return None
    by_id = {}
    counters = ("id", "videoDecoders", "audioDecoders", "videoEvents", "audioEvents")
    booleans = ("materialized", "protectedOffer")
    for row in raw:
        if (not isinstance(row, dict) or not all(natural(row.get(k)) for k in counters)
                or not all(type(row.get(k)) is bool for k in booleans)
                or not isinstance(row.get("roles"), list) or not all(isinstance(role, str) for role in row["roles"])
                or len(set(row["roles"])) != len(row["roles"]) or not set(row["roles"]) <= LOCAL_ROLES
                or not isinstance(row.get("output"), str) or row["output"] not in LOCAL_OUTPUTS
                or row["id"] in by_id):
            flags.append("INVALID_DECODER_OWNER_INVENTORY")
            return None
        by_id[row["id"]] = {k: row[k] for k in (*counters,*booleans,"roles","output")}
    if avc is _UNPARSED:
        avc = avc_decoder_owners(frame, flags)
    count = sum(r["videoDecoders"] for r in by_id.values())
    # Legacy AVC totals include a codec outside the player inventory. Without
    # its receipt we can detect an excess but cannot explain a positive gap.
    known = avc is not None or (frame.get("route") not in AVC_ROUTES and "avcDecoderOwners" not in frame)
    total = frame.get("localActiveVideoDecoders")
    if natural(total) and (count > total or known and count + (avc["owned"] if avc else 0) != total):
        flags.append("DECODER_OWNER_COUNT_MISMATCH")
    for row in by_id.values():
        if row["videoDecoders"] and not set(row["roles"]) & {"SELECTED","CLEAR_VIDEO","ROLLING_VIDEO"}:
            flags.append("UNSELECTED_VIDEO_OWNER")
        if not row["materialized"] and (row["videoDecoders"] or row["audioDecoders"] or row["output"]!="UNATTACHED"):
            flags.append("UNMATERIALIZED_PLAYER_OWNS_OUTPUT")
    return by_id


def sink_progress(old, new):
    if not all(isinstance(s, dict) and present(s.get("owner")) for s in (old, new)):
        return "UNVERIFIED"
    if old["owner"] != new["owner"]:
        return "OWNER_CHANGED"
    counters = ("pauses", "flushes", "discontinuities", "regressions")
    for key in counters + ("acceptedBytes", "sampledNs", "positionUs"):
        if not all(natural(s.get(key)) for s in (old, new)) or new[key] < old[key]:
            return "UNVERIFIED"
        if key in counters and new[key] > old[key]:
            return "DISRUPTION"
        if key not in counters and new[key] == old[key]:
            return "NO_PROGRESS"
    return "ADVANCING"


def decoder_interval(before, after):
    """Compare external codec generations or Media3 lifecycle callbacks at two samples.

    FeedPlayer increments videoEvents on initialization and release.
    A balanced delta is consistent with recycling a decoder. The samples
    cannot rule out transient overlap or prove uninterrupted presentation.
    """
    edges = (before, after)
    receipts = [avc_decoder_owners(edge, []) for edge in edges]
    if any(edge.get("avcPhase") is not None or (receipt and receipt["owned"])
           or "avcDecoderOwners" in edge and receipt is None for edge, receipt in zip(edges, receipts)):
        generations = []
        for edge, receipt in zip(edges, receipts):
            player = edge.get("video")
            if edge.get("avcPhase") != "SINGLE_ACTIVE" or not isinstance(player, dict):
                return dict(state="AVC_ENDPOINTS_UNVERIFIED")
            generation = single_avc_generation(edge, receipt, edge.get("activeVideoDecoders"),
                                               player.get("videoDecoders"))
            if generation is None:
                return dict(state="AVC_ENDPOINTS_UNVERIFIED")
            generations.append(generation)
        first, last = generations
        return dict(state="AVC_SAME_GENERATION_AT_ENDPOINTS" if first == last else
                    "AVC_GENERATION_CHANGED" if first < last else "AVC_GENERATION_RESET",
                    beforeGeneration=first, afterGeneration=last)
    if all(r is not None for r in receipts) and receipts[0]["generation"] != receipts[1]["generation"]:
        # An AVC attempt opened or its counter reset between two Media3
        # observations. Unchanged player counters cannot describe that interval.
        return dict(state="AVC_ENDPOINTS_UNVERIFIED")
    old, new = (edge.get("video") for edge in edges)
    if not all(isinstance(v,dict) and present(v.get("id")) and natural(v.get("videoEvents"))
               for v in (old,new)):
        return dict(state="UNOBSERVED")
    if old["id"] != new["id"]:
        return dict(state="VIDEO_OWNER_CHANGED")
    if not all(type(n) is int and n == 1 for n in (
            before.get("activeVideoDecoders"), after.get("activeVideoDecoders"),
            old.get("videoDecoders"), new.get("videoDecoders"))):
        return dict(state="SINGLE_DECODER_ENDPOINTS_UNPROVEN")
    delta = new["videoEvents"]-old["videoEvents"]
    if delta < 0:
        return dict(state="COUNTER_RESET")
    if delta % 2:
        return dict(state="UNBALANCED_CALLBACKS",events=delta)
    return dict(state="RECREATION_CONSISTENT" if delta else "NO_OBSERVED_RECREATION",
                events=delta, callbackPairs=delta//2)


def output_callbacks(trace):
    """Correlate sampled callbacks with this tap. Hardware playout and scanout remain separate."""
    interim = trace.get("outcome") == "IN_PROGRESS"
    before = trace.get("outputCallbacksBefore")
    after = trace.get("outputCallbacksAtSnapshot" if interim else "outputCallbacksAfter")
    tap = trace.get("tapMonotonicNs")
    if not natural(tap) or not all(isinstance(f,dict) and natural(f.get("monoNs")) for f in (before,after)):
        return None
    if not tap <= before["monoNs"] < after["monoNs"]:
        return None
    result = {"scope":"SAME_TAP_IN_PROGRESS" if interim else "SAME_TAP_CALLBACK_ENDPOINTS",
              "decoder":decoder_interval(before,after), "oneDecoderEndpoints":all(
        type(f.get("activeVideoDecoders")) is int and f["activeVideoDecoders"]==1 for f in (before,after))}
    avc = result["decoder"]["state"].startswith("AVC_")
    if avc:
        result["oneDecoderEndpoints"] = result["decoder"]["state"] in (
            "AVC_SAME_GENERATION_AT_ENDPOINTS", "AVC_GENERATION_CHANGED")
    for role, fields in (("video",("videoEvents",)), ("programme",(
            "audioEvents","audioTrackEvents","audioPositionStarts","audioUnderruns","audioSinkErrors"))):
        old,new=(f.get(role) for f in (before,after))
        if role == "video" and avc:
            result[role] = "AVC_OUTPUT_UNVERIFIED"
            continue
        if role == "programme" and all(isinstance(r, dict) for r in (old, new)) and any("sink" in r for r in (old, new)):
            result["sinkProgress"] = sink_progress(old.get("sink"), new.get("sink"))
        if not all(isinstance(r,dict) and present(r.get("id")) and all(natural(r.get(k)) for k in fields)
                   for r in (old,new)):
            result[role]="OWNER_UNOBSERVED"
        elif old["id"]!=new["id"]:
            result[role]="OWNER_CHANGED"
        elif any(new[k]<old[k] for k in fields):
            result[role]="COUNTER_RESET"
        elif any(new[k]!=old[k] for k in fields):
            result[role]="CALLBACK_CHANGE"
            result[role+"Deltas"]={k:new[k]-old[k] for k in fields}
        elif role=="programme" and "sinkProgress" in result and result["sinkProgress"] != "ADVANCING":
            result[role]="SINK_" + result["sinkProgress"]
        elif role=="programme" and not all(f.get("audible") is True and r.get("playing") is True and
                    present(r.get("audioTracks")) and present(r.get("audioPositionStarts"))
                    for f,r in ((before,old),(after,new))):
            result[role]="PLAYOUT_UNOBSERVED"
        elif role=="video" and (old.get("output") not in tuple(LOCAL_OUTPUTS-{"UNATTACHED"}) or
                    old.get("output")!=new.get("output") or old.get("displayId")!=new.get("displayId") or
                    old.get("surfaceGeneration")!=new.get("surfaceGeneration")):
            result[role]="OUTPUT_CHANGED_OR_UNATTACHED"
        elif role=="video" and not all(natural(r.get("surfaceGeneration")) and natural(r.get("displayId")) and
                    r.get("playing") is True for r in (old,new)):
            result[role]="OUTPUT_GENERATION_UNOBSERVED"
        else:
            result[role]="NO_CHANGE_IN_SAMPLED_CALLBACKS"
    return result


def route_owners(frame, flags):
    data = frame.get("routeOwners")
    if data is None:
        return None
    sources = data.get("senderSources") if isinstance(data,dict) else None
    if (not isinstance(data,dict) or data.get("viewerOutput") not in ("VIEWER","PIP","EXTERNAL_DISPLAY","RECEIVER")
            or data.get("castSender") not in ("NONE","GOOGLE_CAST","PITWALL_CAST")
            or data.get("selectionOwner") not in ("KOTLIN","KOTLIN_WITH_RUST_SHADOW","RUST_CANDIDATE")
            or not isinstance(sources,list) or not all(k in (
                "DIRECT","ARCHIVE_RELAY","BAKED_RELAY","NATIVE_COMPOSED","NATIVE_PREPARING") for k in sources)
            or len(sources)!=len(set(sources))
            or not all(type(data.get(k)) is bool for k in ("radioPlayer","radioPlaying","externalDisplayRequested"))):
        flags.append("INVALID_ROUTE_OWNER_RECEIPT")
        return None
    if data["radioPlaying"] and not data["radioPlayer"]:
        flags.append("RADIO_WITHOUT_LOCAL_OWNER")
    if data["viewerOutput"]=="RECEIVER" and frame.get("receiverHandedOff") is not True:
        flags.append("RECEIVER_OUTPUT_WITHOUT_HANDOFF")
    if sources and data["castSender"]=="NONE":
        flags.append("RETAINED_CAST_SOURCE_AFTER_SENDER")
    result = {key:data[key] for key in ("viewerOutput","castSender","selectionOwner","senderSources",
                                       "radioPlayer","radioPlaying","externalDisplayRequested")}
    if "selectionAuthority" in data or "selectionOwnerRequested" in data:
        requested = data.get("selectionOwnerRequested")
        authority = data.get("selectionAuthority")
        if (requested not in ("KOTLIN","KOTLIN_WITH_RUST_SHADOW","RUST_CANDIDATE") or
                not isinstance(authority,dict) or not all(natural(authority.get(k)) for k in
                ("epoch","nativeDecisions","referenceDecisions"))):
            flags.append("INVALID_SELECTION_AUTHORITY_RECEIPT")
        else:
            result["selectionOwnerRequested"] = requested
            result["selectionAuthority"] = authority
            if requested != data["selectionOwner"]:
                flags.append("SELECTION_AUTHORITY_FALLBACK")
    return result


def google_receiver_media(frame, flags):
    receipt = frame.get("googleReceiverMedia")
    if receipt is None:
        return None
    limits = {"sequence": (1, 1_000_000), "ageMs": (0, 12_000),
              "positionMs": (-1, 604_800_000), "bufferedAheadMs": (-1, 604_800_000),
              "readyState": (-1, 4), "paused": (-1, 1), "seeking": (-1, 1)}
    load = frame.get("receiverLoadId")
    if (frame.get("route") != "GOOGLE_CAST" or not isinstance(load, str) or not load.strip()
            or not isinstance(receipt, dict) or receipt.get("loadId") != load
            or receipt.get("scope") != "SAMPLED_RECEIVER_MEDIA"
            or any(type(receipt.get(k)) is not int or not lo <= receipt[k] <= hi for k, (lo, hi) in limits.items())
            or not all(natural(receipt.get(k)) for k in ("receiverElapsedMs", "senderArrivalElapsedMs"))
            or any(type(receipt.get(k)) is not int or receipt[k] < -1 for k in ("totalFrames", "droppedFrames"))
            or (receipt["totalFrames"] >= 0 and receipt["droppedFrames"] > receipt["totalFrames"])):
        flags.append("INVALID_GOOGLE_RECEIVER_MEDIA_RECEIPT")
        return None
    return {k: receipt[k] for k in (*limits, "scope", "receiverElapsedMs", "senderArrivalElapsedMs",
                                    "totalFrames", "droppedFrames")}


def pitwall_receiver_decoder(frame, flags):
    receipt = frame.get("pitwallReceiverDecoder")
    if receipt is None:
        return None
    keys = ("clockEpoch", "generation", "receiverElapsedMs", "senderArrivalElapsedMs", "ageMs",
            "activeVideoDecoders", "renderedVideoBuffers", "droppedVideoBuffers")
    load = frame.get("receiverLoadId")
    if (frame.get("route") != "PITWALL_CAST" or not isinstance(load, str) or not load.strip()
            or not isinstance(receipt, dict) or receipt.get("loadId") != load
            or receipt.get("scope") != "SAMPLED_RECEIVER_DECODER_CALLBACKS"
            or not all(natural(receipt.get(k)) for k in keys)
            or not natural(frame.get("receiverClockEpoch")) or receipt["clockEpoch"] != frame["receiverClockEpoch"]
            or not 1 <= receipt["generation"] <= 2_147_483_647 or receipt["ageMs"] > 12_000
            or receipt["activeVideoDecoders"] > 8
            or max(receipt["renderedVideoBuffers"], receipt["droppedVideoBuffers"]) > 2_147_483_647):
        flags.append("INVALID_PITWALL_RECEIVER_DECODER_RECEIPT")
        return None
    if receipt["activeVideoDecoders"] > 1:
        flags.append("MULTIPLE_PITWALL_RECEIVER_VIDEO_DECODERS")
    return {k: receipt[k] for k in (*keys, "scope")}


def local_format_protection(frame):
    """PROTECTED_REPLAY names a rolling graph that can also carry clear output.
    Inspect the active local format only. No receiver or secure-surface inference.
    """
    if not isinstance(frame, dict):
        return "UNKNOWN"
    if frame.get("route") in ("GOOGLE_CAST", "PITWALL_CAST"):
        return "REMOTE_UNVERIFIED"
    if frame.get("route") in AVC_ROUTES:
        # The programme player's format does not describe the separate codec.
        return "UNKNOWN"
    if frame.get("decoderMode") != "SINGLE" or not present(frame.get("localActiveVideoDecoders")) or frame["localActiveVideoDecoders"] != 1:
        return "UNKNOWN"
    value = frame.get("videoProtection")
    return value if value in ("CLEAR", "DRM") else "UNKNOWN"


def snapshot(frame):
    """Keep route, configured mode, active decoders and installed output separate."""
    flags = []
    if not isinstance(frame, dict) or not frame:
        return dict(route="UNKNOWN", localFormatProtection="UNKNOWN", findings=["MISSING_SNAPSHOT"])
    route = frame.get("route")
    mode = frame.get("decoderMode")
    feeds = frame.get("feedCount")
    video = frame.get("localActiveVideoDecoders")
    generation = frame.get("hostGeneration")
    slots = frame.get("decodedAtlasSourceCount")
    valid = ("DIRECT_LIVE", "DIRECT_REPLAY", "PROTECTED_LIVE", "PROTECTED_REPLAY",
             "CLEAR_FINITE", "GOOGLE_CAST", "PITWALL_CAST") + AVC_ROUTES
    if route not in valid:
        flags.append("UNKNOWN_ROUTE")
        route = "UNKNOWN"
    if not present(feeds) or mode not in ("SINGLE", "MULTIPLE"):
        flags.append("UNKNOWN_SELECTION")
    if not natural(video):
        flags.append("MISSING_LOCAL_DECODER_COUNT")
    if route in ("GOOGLE_CAST", "PITWALL_CAST"):
        if frame.get("receiverHandedOff") is not True or frame.get("receiverConfirmed") is not True:
            flags.append("UNCONFIRMED_HANDOFF")
        if not isinstance(frame.get("receiverLoadId"), str) or not frame["receiverLoadId"].strip():
            flags.append("MISSING_RECEIVER_LOAD")
        if frame.get("receiverHandedOff") is True and present(video):
            flags.append("LOCAL_DECODER_AFTER_HANDOFF")
    elif route != "UNKNOWN":
        if not natural(generation):
            flags.append("MISSING_HOST_GENERATION")
        if frame.get("receiverHandedOff") is True:
            flags.append("CONFLICTING_LOCAL_AND_REMOTE_ROLE")
        if mode == "SINGLE":
            if natural(video) and video != 1 and (route not in AVC_ROUTES or route == "AVC_SINGLE_ACTIVE"):
                flags.append("SINGLE_DECODER_COUNT_MISMATCH")
            if route.startswith("DIRECT_") and present(feeds) and feeds > 1:
                flags.append("MULTIVIEW_ON_DIRECT_ROUTE")
        if route.startswith("DIRECT_") and mode == "MULTIPLE":
            route = "MULTIPLE_" + route.split("_")[1]
        if route == "CLEAR_FINITE":
            if not present(slots):
                flags.append("MISSING_CODED_SLOT_COUNT")
            elif present(feeds) and slots != feeds:
                flags.append("CODED_SLOTS_DIFFER_FROM_SELECTION")
            installed = frame.get("installedAtlasGeneration")
            submitted = frame.get("submittedAtlasGeneration")
            if not natural(installed) or not natural(submitted) or not present(frame.get("submittedAtlasFrames")):
                flags.append("ATLAS_SUBMISSION_UNOBSERVED")
            elif installed != submitted:
                flags.append("SUBMISSION_GENERATION_DIFFERS")
            shown = frame.get("presentedCodecFormatId")
            if not shown:
                flags.append("CODEC_PRESENTATION_UNOBSERVED")
            elif shown != frame.get("installedAtlasCodecFormatId"):
                flags.append("PRESENTED_FORMAT_DIFFERS")
    ownership = frame.get("finiteReplayMetadataPayloadOwnership")
    accounted = None
    if isinstance(ownership, dict):
        keys = ("heapBytes", "nativeLeaseBytes", "logicalBytes")
        if not all(natural(ownership.get(k)) for k in keys):
            flags.append("INVALID_METADATA_BYTES")
        elif ownership["heapBytes"] + ownership["nativeLeaseBytes"] != ownership["logicalBytes"]:
            flags.append("UNACCOUNTED_METADATA_BYTES")
        else:
            accounted = {k: ownership[k] for k in keys}
    elif ownership is not None:
        flags.append("INVALID_METADATA_BYTES")
    if frame.get("preparing") is True:
        flags.append("PREPARING_AT_SAMPLE")
    if frame.get("buffering") is True:
        flags.append("BUFFERING_AT_SAMPLE")
    avc = avc_decoder_owners(frame, flags)
    owners = local_owners(frame, flags, avc)
    avc_state = None
    if route in AVC_ROUTES:
        phase = route[4:]
        avc_state = "UNVERIFIED"
        if any(frame.get(key, phase) != phase for key in ("avcPhase", "archiveCompatibility")):
            flags.append("AVC_PHASE_MISMATCH")
        elif phase != "SINGLE_ACTIVE":
            avc_state = "TRANSITION"
        else:
            player_decoders = sum(p["videoDecoders"] for p in owners.values()) if owners else None
            identity = single_avc_generation(frame, avc, video, player_decoders)
            if identity is None or mode != "SINGLE" or frame.get("receiverHandedOff") is True:
                flags.append("AVC_SINGLE_ACTIVE_UNVERIFIED")
            else:
                avc_state = "SINGLE_RUNNING_AT_SAMPLE"
    elif avc and avc["owned"]:
        flags.append("AVC_DECODER_OUTSIDE_AVC_ROUTE")
    routing = route_owners(frame,flags)
    receiver_media = google_receiver_media(frame, flags)
    receiver_decoder = pitwall_receiver_decoder(frame, flags)
    protection = local_format_protection(frame)
    if route == "CLEAR_FINITE" and protection == "DRM":
        flags.append("CLEAR_GRAPH_WITH_DRM_FORMAT")
    return dict(route=route, localFormatProtection=protection, routeOwners=routing, feeds=feeds, localDecoders=video, codedSlots=slots, generation=generation,
                avcDecoderOwners=avc, avcDecoderState=avc_state,
                localOwners=list(owners.values()) if owners is not None else None,
                metadataBytes=accounted, googleReceiverMedia=receiver_media, pitwallReceiverDecoder=receiver_decoder,
                findings=flags)


def transitions(before, after):
    """Compare endpoints only. A host can legitimately be replaced during an action."""
    fields = (("hostGeneration", "HOST_CHANGED"), ("seekDispatch", "SEEK_CHANGED"),
              ("installedAtlasGeneration", "ATLAS_CHANGED"), ("receiverLoadId", "RECEIVER_LOAD_CHANGED"),
              ("feedCount", "SELECTION_SIZE_CHANGED"), ("route", "ROUTE_CHANGED"),
              ("installedAtlasCodecFormatId", "INSTALLED_FORMAT_CHANGED"))
    result = [label for name, label in fields if name in before and name in after and before[name] != after[name]]
    first, last = map(local_format_protection, (before, after))
    if {first, last} == {"CLEAR", "DRM"}:
        result.append("LOCAL_FORMAT_PROTECTION_CHANGED")
    old_avc, new_avc = (avc_decoder_owners(f, []) for f in (before, after))
    if old_avc is not None and new_avc is not None:
        if new_avc["generation"] < old_avc["generation"]:
            result.append("AVC_GENERATION_RESET")
        elif new_avc["generation"] > old_avc["generation"]:
            result.append("AVC_GENERATION_CHANGED")
        if old_avc["live"] != new_avc["live"]:
            result.append("AVC_LIVE_GENERATIONS_CHANGED")
        if set(old_avc["running"]) != set(new_avc["running"]):
            result.append("AVC_RUNNING_GENERATIONS_CHANGED")
    earlier, later = local_owners(before, [], old_avc), local_owners(after, [], new_avc)
    if earlier is not None and later is not None:
        if earlier.keys() != later.keys():
            result.append("LOCAL_OWNER_SET_CHANGED")
        for key in earlier.keys() & later.keys():
            for field in ("videoEvents","audioEvents"):
                if later[key][field] < earlier[key][field]:
                    result.append("LOCAL_OWNER_COUNTER_RESET")
                    break
    routes = [route_owners(f,[]) for f in (before,after)]
    if all(r is not None for r in routes):
        for field in ("viewerOutput","castSender","senderSources","radioPlayer","selectionOwner"):
            if routes[0][field]!=routes[1][field]:
                result.append(field+"_CHANGED")
    if before.get("receiverLoadId") == after.get("receiverLoadId"):
        old, new = (google_receiver_media(frame, []) for frame in (before, after))
        if old is not None and new is not None and old["sequence"] != new["sequence"]:
            if any(new[k] <= old[k] for k in ("sequence", "receiverElapsedMs", "senderArrivalElapsedMs")):
                result.append("GOOGLE_RECEIVER_SAMPLE_REORDERED")
            elif old["totalFrames"] >= 0 and new["totalFrames"] >= 0:
                if new["totalFrames"] < old["totalFrames"]:
                    result.append("GOOGLE_RECEIVER_FRAME_COUNTER_RESET")
                elif new["totalFrames"] > old["totalFrames"]:
                    result.append("GOOGLE_RECEIVER_FRAME_COUNTER_ADVANCED")
        old, new = (pitwall_receiver_decoder(frame, []) for frame in (before, after))
        if old is not None and new is not None:
            if old["generation"] != new["generation"] or old["clockEpoch"] != new["clockEpoch"]:
                result.append("PITWALL_RECEIVER_DECODER_GENERATION_OR_EPOCH_CHANGED")
            elif new["receiverElapsedMs"] > old["receiverElapsedMs"] and new["senderArrivalElapsedMs"] > old["senderArrivalElapsedMs"]:
                if new["renderedVideoBuffers"] < old["renderedVideoBuffers"]:
                    result.append("PITWALL_RECEIVER_BUFFER_COUNTER_RESET")
                elif new["renderedVideoBuffers"] > old["renderedVideoBuffers"] and new["activeVideoDecoders"] == old["activeVideoDecoders"] == 1:
                    result.append("PITWALL_RECEIVER_SINGLE_DECODER_BUFFERS_ADVANCED")
    host = before.get("hostGeneration")
    if natural(host) and host == after.get("hostGeneration") and before.get("route") == after.get("route"):
        for key in ("audioUnderruns", "audioSinkErrors", "videoEvents", "audioEvents"):
            prior, current = [s.get("decoderLifecycle") for s in (before, after)]
            if isinstance(prior, dict) and isinstance(current, dict) and natural(prior.get(key)) and natural(current.get(key)):
                if prior[key] != current[key]:
                    result.append(key + ("_INCREASE" if current[key] > prior[key] else "_RESET"))
    return result


def series(samples):
    """A counter reset breaks the chain. Do not bridge a missing sample."""
    routes, flags, events, formats = Counter(), Counter(), Counter(), Counter()
    avc_states = Counter()
    previous = None
    observed = 0
    for frame in samples:
        state = snapshot(frame)
        if state.get("avcDecoderState"):
            avc_states[state["avcDecoderState"]] += 1
        routes[state["route"]] += 1
        formats[state["localFormatProtection"]] += 1
        flags.update(state["findings"])
        observed += int(state.get("metadataBytes") is not None)
        if not isinstance(frame, dict) or not natural(frame.get("elapsedMs")) or not natural(frame.get("monoNs")):
            flags["MISSING_SAMPLE_CLOCK"] += 1
            previous = None
            continue
        if previous is not None:
            if frame["elapsedMs"] <= previous["elapsedMs"] or frame["monoNs"] <= previous["monoNs"]:
                flags["SAMPLE_CLOCK_REORDERED"] += 1
            else:
                events.update(transitions(previous, frame))
        previous = frame
    return dict(samples=len(samples), routes=routes, localFormatProtection=formats, findings=flags, changes=events,
                avcDecoderStates=avc_states, reconciledMetadataSamples=observed)


def route_audit(report):
    """Top-level actions and cell copies share IDs. Never count them twice."""
    if report.get("kind") == "REAL_ROUTE_OBSERVATION":
        windows = [series(report.get("samples", []))]
    else:
        windows = [dict(cell=c.get("cell"), **series(c.get("samples", []))) for c in report.get("cells", [])]
    nested = [a for cell in report.get("cells", []) for a in cell.get("actions", [])]
    top = report.get("actions", [])
    actions, seen, conflicts = [], {}, set()
    replacements = Counter()
    duplicates = 0
    invalid = Counter()
    for i, item in enumerate(top + nested):
        key = item.get("actionId")
        if not isinstance(key, str) or not re.fullmatch(r"[0-9]+:[0-9]+", key):
            invalid["INVALID_ACTION_ID"] += 1
            continue
        if key in seen:
            if i < len(top) or json.dumps(item,sort_keys=True) != json.dumps(seen[key],sort_keys=True):
                conflicts.add(key)
            else:
                duplicates += 1
            continue
        seen[key] = item
        if i >= len(top):
            invalid["MISSING_GLOBAL_ACTION"] += 1
    for key, item in seen.items():
        if key in conflicts:
            continue
        before, after = item.get("before"), item.get("after")
        changes = transitions(before, after) if isinstance(before, dict) and isinstance(after, dict) else []
        # A replacement can keep both count and generation constant, even
        # when it succeeds. Compare the format identity, keeping the action's
        # own outcome separate from any inference about visible content.
        label = item.get("action")
        replacement = None
        if isinstance(label, str) and re.fullmatch(r"A22_(?:RESTORE_AFTER_)?REPLACE_[0-9]+", label):
            pair = [s.get("installedAtlasCodecFormatId") for s in (before, after) if isinstance(s, dict)]
            replacement = "UNOBSERVED"
            if len(pair) == 2 and all(isinstance(f, str) and f.strip() for f in pair):
                replacement = "CHANGED" if pair[0] != pair[1] else "UNCHANGED"
            replacements[replacement] += 1
        callback = None
        if isinstance(before,dict) and isinstance(after,dict):
            trace = after.get("latestFeedSelection")
            previous = before.get("latestFeedSelection")
            prior_id=previous.get("id") if isinstance(previous,dict) else None
            if isinstance(trace,dict) and present(trace.get("id")) and trace["id"]!=prior_id:
                callback = output_callbacks(trace)
        actions.append(dict(id=key, action=label, result=item.get("result"), before=snapshot(before),
                            replacementFormat=replacement, outputCallbacks=callback,
                            after=snapshot(after), changes=changes))
    after = [a["after"] for a in actions]
    return dict(scope="SAMPLED_ROUTE_ENDPOINTS_ONLY", actions=actions, windows=windows,
                copiesIgnored=duplicates, conflicts=sorted(conflicts), invalid=invalid,
                replacementFormats=replacements,
                decoderIntervals=Counter(a["outputCallbacks"]["decoder"]["state"] for a in actions
                                         if (a["outputCallbacks"] or {}).get("scope")=="SAME_TAP_CALLBACK_ENDPOINTS"),
                interimDecoderIntervals=Counter(a["outputCallbacks"]["decoder"]["state"] for a in actions
                                                if (a["outputCallbacks"] or {}).get("scope")=="SAME_TAP_IN_PROGRESS"),
                unmatchedDecoderIntervals=sum(a["outputCallbacks"] is None for a in actions),
                actionOutcomes=Counter(a["result"] if isinstance(a["result"],str) else "UNKNOWN" for a in actions),
                endpointLocalFormatProtection=Counter(a["localFormatProtection"] for a in after),
                endpointRoutes=Counter(a["route"] for a in after),
                endpointAvcDecoderStates=Counter(a["avcDecoderState"] for a in after if a.get("avcDecoderState")),
                endpointFindings=Counter(k for a in after for k in a["findings"]),
                metadataEndpoints=sum(a.get("metadataBytes") is not None for a in after),
                receiverDecodeVerified=False, visualContinuity="UNVERIFIED", ownershipClosure="UNVERIFIED")
