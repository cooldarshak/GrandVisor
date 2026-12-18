#!/usr/bin/env python3
"""Run and verify the complete clear Rust-feed workload matrix.

One case = one process, one ExoPlayer, one concurrent video decoder. Collect
failures without aborting remaining cases. Do not interpret emulator submits
as physical FPS or claim unsupported/partial HUD activation as a win.
"""
import csv
import hashlib
import json
import math
import os
import re
import statistics
import shutil
import socket
import subprocess
import sys
import time
from collections import Counter, defaultdict
from pathlib import Path
from emulator_shards import PROFILES, digest, validate_guest

ROOT=Path(__file__).resolve().parents[1]
SPEC=json.loads((ROOT/"app/src/androidTest/assets/rust_feed_matrix_variants.json").read_text())
VARIANTS={v["id"]:v for v in SPEC["variants"]}
ALL_VARIANTS=dict(VARIANTS)
PLAN_I_ASSET=ROOT/"app/src/androidTest/assets/plan_i_variants.json"
if PLAN_I_ASSET.is_file():
    PLAN_I_SPEC=json.loads(PLAN_I_ASSET.read_text())
    for v in PLAN_I_SPEC["variants"]:
        if v["id"] in ALL_VARIANTS:raise ValueError("Duplicate Plan I variant")
        ALL_VARIANTS[v["id"]]=v
else:PLAN_I_SPEC={"variants":[]}
SCOPES=("OFF","MAP","TOWER","BOTH")
PROOF_PROFILES=("phone31","tv31-lowram")
APK=Path("app/build/outputs/apk/debug/app-debug.apk")
TEST_APK=Path("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")
BENCH_APK=Path("app/build/outputs/apk/benchmark/app-benchmark.apk")
CLASS="app.grandvisor.OverlayProductionComparisonAndroidTest"
RUNNER="app.grandvisor.test/app.grandvisor.tiled.MinifiedNativeProofRunner"
REQUIRED_MEM=("pssKiB","rssKiB","platformGraphicsKiB","platformNativeHeapKiB","platformJavaHeapKiB","jvmUsedBytes","nativeHeapAllocatedBytes","nativeEngineReservedBytes","nativeFragmentCapacityBytes","nativeFragmentLiveCapacityBytes","media3AllocatorOwners","media3InUseBytes","media3FreePoolBytes","sceneGraphicsOwners","sceneEglContexts","sceneEglWindows","sceneDecoderTextures","hudRasterBytes","hudGpuReservedBytes","hudWorkers","externalCodecGpu")

def require(ok,message):
    if not ok: raise ValueError(message)

# Factorial research is retained in "exhaustive". Focused tests every
# production baseline, every experimental family on 4/8 feeds at 50fps,
# and representative isolated HUD and lower-rate interactions.
FOCUSED_ISOLATED=("gles","atlas","atlas_instanced","engine_adpf","engine_damage",
                  "engine_swappy","engine_raw_markers","engine_raw_full","hwui_independent")
FOCUSED_25=("gles","atlas_instanced","engine_adpf","engine_damage","engine_swappy",
            "engine_raw_full","engine_raw_combined","hwui_combined")

def expand_focused(jobs):
    expanded=[]
    for job in jobs:
        expanded.append(job)
        if job["kind"]!="screen" or job["scope"]=="OFF":continue
        rate,n,scope=job["fps"],job["feeds"],job["scope"]
        if rate==50 and n in (4,8) and scope=="BOTH":
            extra=[v["id"] for v in SPEC["variants"] if "BOTH" in v["scopes"]
                   and v.get("map","TRACK")=="TRACK" and v["id"] not in ("compose","native","engine")]
        elif rate==50 and n==8 and scope in ("MAP","TOWER"):
            extra=list(FOCUSED_ISOLATED)
        elif rate==25 and n==8 and scope=="BOTH":
            extra=list(FOCUSED_25)
        else:extra=[]
        # Short, independent groups: fresh Compose control for each worker
        # shard; all variants use the same exact feed fixture and map style.
        for i in range(0,len(extra),8):
            selected=extra[i:i+8]
            expanded.append(dict(job,id=job["id"]+f"-exp{i//8+1:02}",
                                 focused_extra=True,control_variant="compose",
                                 focused_variants=["compose",*selected]))
        if rate==50 and n==8 and scope=="BOTH":
            # Layout-specific control, never rank an EDGE/PIT case against TRACK.
            for style in ("edge","pit"):
                expanded.append(dict(job,id=job["id"]+"-"+style,
                    focused_extra=True,control_variant="compose_"+style,
                    focused_variants=["compose_"+style,"native_"+style,"engine_"+style]))
    return expanded

# Explicit CI repair proof, not a research tier for architecture selection.
# Preserve the failed B1015 TV worker sequence, including the cases after
# emulator loss, and independent phone controls. Full focused inventory stays intact.
REPAIR_IDS=(
    "tv31-lowram-sd576-50fps-8feed-both-screen-exp04",
    "tv31-lowram-sd576-25fps-1feed-map-screen",
    "tv31-lowram-sd576-50fps-1feed-map-screen",
    "tv31-lowram-sd576-50fps-4feed-both-screen-exp05",
    "tv31-lowram-sd576-50fps-7feed-map-screen",
    "tv31-lowram-fhd1088-50fps-1feed-map-quality",
    "tv31-lowram-fhd1088-50fps-1feed-tower-quality",
    "tv31-lowram-fhd1088-50fps-4feed-map-quality",
    "tv31-lowram-hd704-50fps-8feed-off-quality",
    "tv31-lowram-sd576-25fps-3feed-tower-screen",
    "tv31-lowram-sd576-25fps-7feed-both-screen",
    "tv31-lowram-sd576-50fps-6feed-off-screen",
    "phone31-sd576-50fps-7feed-map-screen",
    "phone31-sd576-50fps-8feed-both-screen",
    "phone31-sd576-50fps-1feed-off-screen",
)


def matrix(tier="exhaustive"):
    if tier=="repair":
        focused={j["id"]:j for j in matrix("focused")["include"]}
        require(len(REPAIR_IDS)==len(set(REPAIR_IDS)) and set(REPAIR_IDS)<=set(focused),"repair inventory drift")
        return {"include":[focused[jid] for jid in REPAIR_IDS]}
    require(tier in ("focused","quick","screen","exhaustive"),"invalid research tier")
    jobs=[]
    def add(profile,quality,fps,feeds,scope,kind):
        api,target,arch,device,ram=PROFILES[profile]
        jobs.append(dict(id=f"{profile}-{quality}-{fps}fps-{feeds}feed-{scope.lower()}-{kind}",profile_id=profile,
                         api=api,target=target,arch=arch,device=device,ram=ram,quality=quality,fps=fps,feeds=feeds,scope=scope,kind=kind))
    for profile in PROOF_PROFILES:
        for fps in (25,50):
            for feeds in range(1,9):
                for scope in SCOPES: add(profile,"sd576",fps,feeds,scope,"screen")
            for feeds in (1,4,8):
                for scope in ("MAP","TOWER","BOTH"): add(profile,"sd576",fps,feeds,scope,"repeat")
            for scope in SCOPES: add(profile,"sd576",fps,8,scope,"endurance")
        for quality,counts in (("hd704",(1,4,8)),("fhd1088",(1,2,4))):
            for feeds in counts:
                for scope in SCOPES:add(profile,quality,50,feeds,scope,"quality")
    if tier!="exhaustive":
        jobs=[dict(j,tier=tier) for j in jobs if j["kind"] in ("screen","quality")]
    if tier=="focused":jobs=expand_focused(jobs)
    require(len(jobs)<=256 and len({j["id"] for j in jobs})==len(jobs),"invalid Actions matrix")
    return {"include":jobs}

def cases(job):
    scope,kind=job["scope"],job["kind"]
    if scope=="OFF": names=["off"]
    elif kind=="screen": names=[v["id"] for v in SPEC["variants"] if scope in v["scopes"]]
    elif kind=="quality" and "selected_variant" not in job: names=["compose","native","engine"]
    else:
        control=job.get("control_variant","native")
        names=[control]
        selected=job.get("selected_variant","engine")
        if selected is not None:
            require(selected!=control,"candidate duplicates comparison control")
            names.append(selected)
    if job.get("tier")=="quick" and scope!="OFF":
        shortlist={"compose","native","engine","hybrid_gles_native","hybrid_gles_compose","hybrid_native_compose","hybrid_compose_native"}
        names=[n for n in names if n in shortlist]
    if job.get("tier")=="focused" and scope!="OFF":
        # Compose is the actual default in OverlayRendererMode.fromPreference.
        # Preserve the production route at every feed count/rate/scope.
        # Compare both experimental paths at all 50fps counts and 1/4/8 at 25fps.
        if kind=="screen":
            names=["compose"]
            if job["fps"]==50 or job["feeds"] in (1,4,8):names.extend(("native","engine"))
        elif kind=="quality":
            names=["compose"]
            if scope=="BOTH":names.extend(("native","engine"))
    if job.get("focused_variants") is not None:
        require(job.get("tier")=="focused" and kind=="screen","invalid focused override")
        names=job["focused_variants"]
        require(len(names)==len(set(names)) and all(scope in VARIANTS[v]["scopes"] for v in names),
                "invalid focused variant scope")
        require(names[0]==job["control_variant"] and len({VARIANTS[v].get("map","TRACK") for v in names})==1,
                "focused comparison needs matching layout control")
    # Plan I delta jobs are explicit, full-duration matched groups. The
    # legacy focused/exhaustive inventories and case identities stay unchanged.
    if job.get("plan_i_variants") is not None:
        require(job.get("tier") in ("plan_i","plan_i_v2") and kind=="screen","invalid Plan I override")
        names=job["plan_i_variants"]
        require(isinstance(names,list) and bool(names) and len(names)==len(set(names)) and
                all(n in ALL_VARIANTS and scope in ALL_VARIANTS[n]["scopes"] for n in names),
                "invalid Plan I variant scope")
        require(names[0]==job["control_variant"] and
                len({ALL_VARIANTS[n].get("map","TRACK") for n in names})==1,
                "Plan I comparison needs matching map style control")
        require(names[0]==("off" if scope=="OFF" else
                {"TRACK":"compose","EDGE":"compose_edge","PIT":"compose_pit"}[ALL_VARIANTS[names[0]].get("map","TRACK")]),
                "wrong Plan I Compose reference")
    result=[]
    blocks=range(1,7) if kind=="repeat" else (0,)
    for block in blocks:
        # Counterbalance repeat blocks and deterministic screen order across counts.
        order=names[::-1] if ((block%2==0) if kind=="repeat" else (job["feeds"]+job["fps"]//25)%2==0) else names
        for name in order:
            result.append(dict(id=f"b{block}-{name}",variant=name,block=block,runKind="endurance" if kind=="endurance" else "screen"))
    return result

FOCUS_PROTOCOL="focus-120-v1"

def phase_ms(job,case):
    if job.get("protocol")==FOCUS_PROTOCOL:
        require(job.get("tier")=="plan_i_v2" and job["kind"]=="screen" and case["runKind"]=="screen"
            and job["feeds"]==4 and job["fps"]==50 and job["quality"]=="sd576","invalid focus workload")
        return 120000
    if job.get("tier")=="plan_i_v2" and job.get("protocol")=="short-v1":
        return 120000 if case["runKind"]=="endurance" else 10000
    return 300000 if case["runKind"]=="endurance" else 10000 if job.get("tier") in ("focused","quick","screen") else 30000

def speeds(job):
    return ("1x",) if job.get("protocol") in ("short-v1",FOCUS_PROTOCOL) and job.get("tier")=="plan_i_v2" else ("1x","15x")

def stress_seeks(job,case):
    if case["runKind"]!="endurance":return 0
    return 20 if job.get("protocol")=="short-v1" and job.get("tier")=="plan_i_v2" else 100

def fields(line):
    return dict(re.findall(r"(\w+)=([^\s]+)",line))

def one(lines,needle):
    matches=[fields(l) for l in lines if needle in l]
    require(len(matches)==1,f"expected one {needle}, found {len(matches)}")
    return matches[0]

def integer(row,key):
    return int(row[key])

def truth(value):return str(bool(value)).lower()

def activation(row,variant,scope):
    count=(int(scope in ("MAP","BOTH") and variant["mapBackend"]=="GLES")+int(scope in ("TOWER","BOTH") and variant["towerBackend"]=="GLES"))
    if not count:
        if variant.get("panelStrategy"):
            expected=1 if variant["panelStrategy"] in (2,3,4) else (2 if scope=="BOTH" else 1)
            require(integer(row,"panelActive")==expected and integer(row,"panelDraws")>0,"HWUI panel did not activate")
        return "ACTIVE_REFERENCE",[]
    if variant.get("panelStrategy"):
        expected=1 if variant["panelStrategy"] in (2,3,4) else (2 if scope=="BOTH" else 1)
        require(integer(row,"panelActive")==expected and integer(row,"panelDraws")>0,"mixed HWUI panel did not activate")
    swaps=integer(row,"overlaySwaps");require(swaps>0,"no actual GLES swaps")
    missing=[]
    if variant.get("atlas") and (integer(row,"atlasFrames")!=swaps or integer(row,"atlasFallbackFrames")!=0):missing.append("ATLAS_PARTIAL")
    if variant.get("instancing") and integer(row,"instancedFrames")!=swaps:missing.append("INSTANCING_PARTIAL")
    if variant.get("fineTower") and scope in ("TOWER","BOTH") and variant["towerBackend"]=="GLES" and integer(row,"fineFrames")<=0:missing.append("FINE_TOWER_INACTIVE")
    if variant.get("coordinated") and integer(row,"coordinatedTicks")<=0:missing.append("COORDINATOR_INACTIVE")
    if variant.get("coordinated") and count==2 and not variant.get("combinedRaw") and integer(row,"sharedTicks")<=0:missing.append("COORDINATOR_NO_SHARED_TICKS")
    if variant.get("damage") and integer(row,"damagedFrames")<=0:missing.append("DAMAGE_UNSUPPORTED_OR_INACTIVE")
    if variant.get("hints") and integer(row,"hintedFrames")!=swaps:missing.append("ADPF_PARTIAL_OR_UNSUPPORTED")
    if variant.get("swappy") and integer(row,"swappyFrames")!=swaps:missing.append("SWAPPY_PARTIAL_OR_UNSUPPORTED")
    if variant.get("raw"):
        expected=1 if variant.get("combinedRaw") else count
        if integer(row,"rawViews")!=expected:missing.append("RAW_SURFACE_PARTIAL")
        if variant.get("fullRaw"):require(integer(row,"fullRawViews")==expected,"full raw fallback")
    for k in ("atlasFrames","instancedFrames","damagedFrames","swappyFrames","hintedFrames","fineFrames"):
        require(0<=integer(row,k)<=swaps,f"invalid activation counter {k}")
    return ("ACTIVE_COMBINATION" if not missing else "PARTIAL_OR_UNSUPPORTED"),missing

BUFFERED_1X="BUFFERED_1X_PLAYBACK_LIVE_PUBLICATION_NOT_MEASURED"
LIVE_BOTH="LIVE_PUBLICATION_BOTH_PHASES"


def buffered_1x_evidence(before,seeks,end,job,case,duration,emulator):
    """A fast archive producer can fill the player before the measured phase.
    Prove contiguous actual Rust-native publications and positive retained
    buffer at the end, not merely an assertion footer or decoded frames.
    This exception is NEVER allowed in a sustained/endurance or physical run.
    """
    require(emulator and job["feeds"]>1 and case["runKind"]!="endurance" and duration<=30000,
            "no live archive publication during 1x")
    require(len(seeks)==1 and seeks[0].get("targetMs")=="0" and
            seeks[0].get("segment")=="0" and seeks[0].get("epoch")=="1",
            "buffered 1x missing exact seek fence")
    require(end.get("case")==case["variant"] and end.get("speed")=="1x",
            "buffered 1x wrong phase identity")
    position,buffered=integer(end,"positionMs"),integer(end,"bufferedMs")
    require(position>=duration and buffered>0,"buffered 1x insufficient verified playback/buffer")
    prefix={}
    sessions=set()
    for s in before:
        require(s.get("actualStitcher")=="RUST" and s.get("archiveStorage")=="NATIVE_FRAGMENT"
                and s.get("epoch")=="0","buffered 1x wrong native publication identity")
        number,length=integer(s,"number"),integer(s,"durationMs")
        require(number>=0 and length>0 and (number not in prefix or prefix[number]==length),
                "buffered 1x inconsistent publication prefix")
        prefix[number]=length
        sessions.add(s.get("atlasSession"))
    require(len(sessions)==1 and None not in sessions,"buffered 1x multiple atlas sessions")
    covered=0;number=0
    while number in prefix:
        covered+=prefix[number];number+=1
    require(number>0 and covered>=position+buffered,
            "buffered 1x incomplete contiguous native prefix")
    return dict(qualification=BUFFERED_1X,contiguous_native_segments=number,
                published_prefix_ms=covered,position_ms=position,remaining_buffer_ms=buffered)


def publication_label(*rows):
    labels={r.get("publication_qualification",LIVE_BOTH) for r in rows}
    if BUFFERED_1X in labels:return BUFFERED_1X
    if "WARM_SESSION_ROUTE_VERIFIED" in labels:return "WARM_SESSION_ROUTE_VERIFIED"
    if "LIVE_1X_ONLY" in labels:return "LIVE_1X_ONLY"
    return LIVE_BOTH


def parse_case(directory,job,case,emulator=True):
    if job.get("quality")=="hud_only":
        from plan_i_campaign import parse_hud_only
        return parse_hud_only(directory,job,case)
    stem=case["id"]
    result=(directory/f"{stem}.txt").read_text(errors="replace")
    require(result.splitlines().count("OK (1 test)")==1 and not re.search("FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Process crashed|WATCHDOG_TIMEOUT|PROCESS_RETURN_CODE",result),"instrumentation failure or missing exact footer")
    lines=(directory/f"{stem}.log").read_text(errors="replace").splitlines()
    return parse_playback_lines(lines,job,case,emulator)

def validate_focus_samples(samples,job,case):
    require([int(m["chunk"]) for m in samples]==list(range(1,21)),"missing focus memory sampling sequence")
    require(all(m["speed"]=="1.0" and m["case"]==case["variant"] and
        m["feeds"]==str(job["feeds"]) and m["quality"]==job["quality"] for m in samples),
        "wrong focus sample identity")
    return any(int(m["fresh"])<2 for m in samples)


def parse_playback_lines(lines,job,case,emulator=True,session=None):
    v=ALL_VARIANTS[case["variant"]]
    if job.get("trace_schema",1)>=4 and session is None:
        context=one(lines,"PLAN_I_CASE_CONTEXT ")
        require(context==dict(block=str(case["block"]),case=case["id"],scope=job["scope"]),"independent block identity mismatch")
    shared=lines if session is None else session
    baseline=one(shared,"FEED_BASELINE ")
    ready=one(shared,"FEED_SOURCE_READY ")
    r=one(lines,"FEED_RESULT ")
    retired=one(shared,"FEED_RETIRED ")
    overlay=one([l for l in lines if "PitwallOverlayTrial" in l]," fixture=")
    for k,w in (("feeds",job["feeds"]),("quality",job["quality"]),("fps",job["fps"])):
        require(all(x.get(k)==str(w) for x in (baseline,ready,r,retired)),"wrong source/retirement identity "+k)
    require(r["case"]==case["variant"] and (session is not None or retired["case"]==case["variant"]) and r["scope"]==job["scope"] and r["kind"]==case["runKind"],"wrong feed trial identity")
    require(re.fullmatch("[0-9a-f]{64}",r["fixtureSha256"]) and ready["fixtureSha256"]==r["fixtureSha256"]==overlay["fixtureSha256"],"wrong source bytes")
    n=job["feeds"];scope=job["scope"];fps=job["fps"]
    require(integer(ready,"distinct")==n and integer(r,"windows")==integer(r,"distinctSources")==n,"duplicate/missing real camera")
    require(r["players"]==r["peakDecoders"]==r["activeDecoders"]=="1" and integer(r,"decoderInitializations")>=1,"not a single-player/decoder workload")
    require(retired["activeDecoders"]=="0" and integer(retired,"decoderInitializations")==integer(retired,"decoderReleases")>=1,"decoder leak")
    require(r["hardware"]=="true" or (emulator and r["hardware"]=="false" and r["decoder"] in ("c2.android.hevc.decoder","OMX.google.hevc.decoder")),"unqualified codec")
    if job["quality"]!="mixed":
        dims={"sd576":(1024,576),"hd704":(1280,704),"fhd1088":(1920,1088)}[job["quality"]]
        require((integer(r,"sourceWidth"),integer(r,"sourceHeight"))==dims,"wrong source rendition")
        require(integer(r,"atlasWidth")*integer(r,"atlasHeight")>=n*dims[0]*dims[1],"atlas omitted source pixels")
    else:
        mixed=one(shared,"PLAN_I_MIXED_GEOMETRY ")
        require(mixed["feeds"]==str(n) and mixed["fps"]==str(fps) and mixed["fixtureSha256"]==r["fixtureSha256"],"mixed fixture identity")
        rects=[tuple(map(int,x.split(":"))) for x in mixed["rects"].split(",")]
        w,h=integer(r,"atlasWidth"),integer(r,"atlasHeight")
        require(mixed["atlas"]==f"{w}x{h}" and len(rects)==n and n in (4,8),"mixed atlas identity")
        require(all(len(rect)==4 for rect in rects),"invalid mixed rectangle")
        for i,(x,y,rw,rh) in enumerate(rects):
            require((rw,rh)==((1920,1088) if i==0 else (1024,576)) and x>=0 and y>=0 and x+rw<=w and y+rh<=h,"mixed source lost or resized")
        for i,(x,y,rw,rh) in enumerate(rects):
            require(all(x+rw<=a or a+aw<=x or y+rh<=b or b+bh<=y for a,b,aw,bh in rects[:i]),"overlapping mixed sources")
    require(overlay["proof"]==f"feeds{fps}" and overlay["scope"]==scope and overlay["sourceFps"]==str(fps) and overlay["map"]==v.get("map","TRACK"),"wrong rendering workload")
    require(overlay["mapBackend"]==v["mapBackend"] and overlay["towerBackend"]==v["towerBackend"],"renderer fallback")
    flags={"atlasRequested":"atlas","instancingRequested":"instancing","damageRequested":"damage","coordinatedRequested":"coordinated","hints":"hints","rawRequested":"raw","swappyRequested":"swappy","fullRawRequested":"fullRaw","combinedRaw":"combinedRaw"}
    for key,flag in flags.items(): require(overlay[key]==truth(v.get(flag)),"wrong requested strategy "+key)
    require(overlay["fineTower"]==truth(v.get("fineTower") and scope in ("TOWER","BOTH")),"wrong fine-tower request")
    require(integer(overlay,"panelStrategy")==v.get("panelStrategy",0),"wrong panel strategy")
    if job.get("tier")=="plan_i_v2":
        require(overlay["foreground"]==v.get("foreground","FULL") and
                overlay["rowOffscreen"]==truth(v.get("rowOffscreen",True)) and
                overlay["fullTowerRedraw"]==truth(v.get("fullTowerRedraw")),"wrong attribution settings")
        require(integer(overlay,"directNative")==int(scope in ("MAP","BOTH") and v.get("plainMap",False))+
                int(scope in ("TOWER","BOTH") and v.get("plainTower",False)),"wrong direct Native activation")
    require(overlay["correlationOwned"]=="true","missing real decoder correlation")
    require(overlay.get("flowSchema")=="1","missing video flow schema")
    for speed in speeds(job):
        for metric in ("flowMaxGapNs","flowLongGaps","flowFresh","flowTailNs"):
            require(integer(overlay,metric+speed)>=0,"invalid flow measurement "+metric+speed)
    for metric in ("startupMs","decoderStartupMs","gcCount","gcMs","bufferingMs","bufferEpisodes","droppedEvents"):
        require(integer(r,metric)>=0,"invalid playback measurement "+metric)
    duration=phase_ms(job,case)
    if job.get("tier") in ("focused","quick","screen") or job.get("protocol") in ("short-v1",FOCUS_PROTOCOL):
        require(r.get("requestedPhaseMs")==str(duration),"wrong short-screen protocol")
    elif "requestedPhaseMs" in r:require(r["requestedPhaseMs"]==str(duration),"wrong exhaustive protocol")
    require(integer(overlay,"seeks")==stress_seeks(job,case),"wrong stress seek count")
    if case["runKind"]=="endurance":require(integer(overlay,"minChunkSubmissions")>=2,"stalled stress phase")
    phases={}; phase=None; segments=[]; samples=[]; before_1x=[]; seeks_1x=[]; phase_ends={}
    for line in lines:
        if "FEED_PHASE_BEGIN " in line:
            require(phase is None,"overlapping speed phases")
            phase=fields(line)["speed"];require(phase in speeds(job) and phase not in phases,"duplicate phase")
            phases[phase]=[]
        elif "FEED_PHASE_END " in line:
            data=fields(line);require(phase==data["speed"],"unmatched phase")
            phase_ends[phase]=data
            phase=None
        elif "ARCHIVE_SEEK_COMMIT " in line and phase=="1x":
            seeks_1x.append(fields(line))
        elif "ARCHIVE_VOD_SEGMENT " in line:
            data=fields(line);segments.append(data)
            if "1x" not in phases:before_1x.append(data)
            if phase:phases[phase].append(data)
        elif "FEED_SAMPLE " in line:samples.append(fields(line))
    require(set(phases)==set(speeds(job)) and phase is None,"missing speed phase")
    route="PASSTHROUGH" if n==1 else "RUST"
    route_segments=segments if session is None else [fields(l) for l in session if "ARCHIVE_VOD_SEGMENT " in l]
    require(ready["route"]==route and route_segments,"no actual archive publication")
    if n>1:
        require(all(s["actualStitcher"]=="RUST" for s in route_segments),"JVM composition fallback")
        if session is not None:require(any(s["archiveStorage"]=="NATIVE_FRAGMENT" for s in route_segments),"native delivery not proven in session")
    else:require(all(s["actualStitcher"]=="JVM" for s in route_segments),"unexpected one-source route")
    buffered_proof=None
    for phase,rows in phases.items():
        require(integer(overlay,"videoPhase"+phase+"Ms")>=duration and all(integer(overlay,k+phase)>=2 for k in ("videoSubmitted","videoCodecCallbacks","flowFresh","latch")),"no fresh decoded output at "+phase)
        if not rows and session is not None:continue # warm cache is not live composition evidence
        if not rows:
            require(phase=="1x","no live archive publication during "+phase)
            buffered_proof=buffered_1x_evidence(before_1x,seeks_1x,phase_ends[phase],job,case,duration,emulator)
        elif n>1:require(any(s["archiveStorage"]=="NATIVE_FRAGMENT" for s in rows),"no native fragment delivery in "+phase)
    memory_count=20 if job.get("protocol")==FOCUS_PROTOCOL else stress_seeks(job,case) if case["runKind"]=="endurance" else 6*len(speeds(job))
    require(len(samples)==memory_count and all(all(k in m for k in REQUIRED_MEM) for m in samples),"missing process memory sampling")
    require(all(k in retired and k in baseline for k in REQUIRED_MEM),"missing baseline/terminal memory evidence")
    for key in ("media3AllocatorOwners","sceneGraphicsOwners","sceneEglContexts","sceneEglWindows","sceneDecoderTextures","hudWorkers","nativeEngineOwnedRunning","nativeFragmentLiveCapacityBytes"):
        before,after=baseline.get(key,"UNAVAILABLE"),retired.get(key,"UNAVAILABLE")
        if before.isdecimal() and after.isdecimal():require(int(after)<=int(before),"retained live owner: "+key)
        elif n>1 and key in ("nativeEngineOwnedRunning","nativeFragmentLiveCapacityBytes") and after.isdecimal():require(int(after)==0,"retained native ownership: "+key)
    if n>1:
        for key in ("nativeEngineOwnedRunning","nativeEngineReservedBytes","nativeFragmentLiveCapacityBytes"):
            require(retired.get(key,"").isdecimal() and int(retired[key])==0,
                    "native retirement not proven: "+key)
    require(integer(overlay,"peakPssKiB")>=max(integer(overlay,"pssBeforeKiB"),integer(overlay,"pssAfterKiB"),max(integer(m,"pssKiB") for m in samples)),"invalid sampled peak")
    state,issues=activation(overlay,v,scope)
    metrics={k:overlay[k] for k in overlay if k not in ("fixture","fixtureSha256")}
    metrics.update({k:r[k] for k in r if k not in ("fixtureSha256","case","kind")})
    for speed in speeds(job):
        elapsed=integer(overlay,"videoPhase"+speed+"Ms")
        metrics["submitted_"+speed+"_per_s"]=round(integer(overlay,"videoSubmitted"+speed)*1000/elapsed,3)
        metrics["codec_"+speed+"_per_s"]=round(integer(overlay,"videoCodecCallbacks"+speed)*1000/elapsed,3)
        metrics["latch_"+speed+"_per_s"]=round(integer(overlay,"latch"+speed)*1000/elapsed,3)
    metrics["cpu_core_pct"]=round(integer(overlay,"cpuMs")*100/integer(overlay,"elapsedMs"),2)
    metrics["peak_pss_mib"]=round(integer(overlay,"peakPssKiB")/1024,3)
    metrics["pss_after_mib"]=round(integer(overlay,"pssAfterKiB")/1024,3)
    # Distinguish sampled memory growth from terminal PSS, which includes
    # process cache and allocator pools. Unavailable graphics remain unavailable.
    pss=[integer(m,"pssKiB") for m in samples]
    metrics["native_worker_deadline_events"]=sum("GB_CLEAR_WORKER_DEADLINE " in l for l in lines)
    metrics["sampled_pss_growth_mib"]=round((statistics.median(pss[-min(5,len(pss)):])-statistics.median(pss[:min(5,len(pss))]))/1024,3)
    metrics["retired_pss_delta_mib"]=round((integer(retired,"pssKiB")-integer(baseline,"pssKiB"))/1024,3)
    for k in ("fetchMs","composeMs","verifyMs","totalMs","producerCpuMs","sourceInputBytes","outputBytes","cachedBytes","cacheUniqueBytes","cachePinnedBytes","producerSlackMs","producerSlackAt1_5xMs"):
        values=[int(s[k]) for s in segments if k in s]
        if values:
            metrics["segment_"+k+"_p50"]=statistics.median(values)
            metrics["segment_"+k+"_p95"]=sorted(values)[math.ceil(.95*len(values))-1]
    evidence=dict(status="PASS",activation=state,activation_issues=issues,fixtureSha256=r["fixtureSha256"],route=route,hardwareProof="HARDWARE_CODEC" if r["hardware"]=="true" else "NOT_TESTED_SOFTWARE_GUEST",metrics=metrics,memory_samples=samples,baseline=baseline,terminal=retired,segments=len(segments),phase_segments={k:len(v) for k,v in phases.items()})
    # Keep legacy live-publish manifests byte-compatible; buffered proof is
    # deliberately explicit and cannot be confused with measured 1x production.
    if job.get("tier")=="plan_i_v2":
        from plan_i_campaign import trace_metrics
        evidence["hud_trace"]=trace_metrics(lines,scope,speeds(job),job.get("trace_schema",1))
        if job.get("trace_schema",1)>=2:
            from plan_i_campaign import additional_hud_evidence
            evidence["hud_oracles"]=additional_hud_evidence(shared,scope)
        if job.get("trace_schema",1)>=4:
            from plan_i_gpu import parse
            gpu=parse(lines,overlay,v,scope)
            evidence["gpu_owners"]=gpu
            from plan_i_gpu import phase_liveness
            liveness=phase_liveness(lines,overlay,v,scope,evidence["hud_trace"],gpu,speeds(job))
            if liveness is not None:evidence["liveness_v2"]=liveness
            issues=gpu["issues"]+(liveness["issues"] if liveness is not None else [])
            if issues:
                evidence["activation"]="PARTIAL_OR_UNSUPPORTED"
                evidence["activation_issues"]=sorted(set(evidence["activation_issues"]+issues))
    if job.get("protocol")==FOCUS_PROTOCOL:
        require(session is not None,"focus requires continuous single-player session")
        stalled=validate_focus_samples(samples,job,case)
        require(evidence.get("liveness_v2") is not None,"focus requires sealed per-panel liveness")
        # Record stalls as adverse measurements, not good playback; preserve
        # the full window so a slow renderer cannot disappear from the report.
        if stalled:
            evidence["activation"]="PARTIAL_OR_UNSUPPORTED"
            evidence["activation_issues"]=sorted(set(evidence["activation_issues"]+["VIDEO_STALL_WITHIN_120S_WINDOW"]))
    if session is not None:
        evidence["publication_qualification"]="WARM_SESSION_ROUTE_VERIFIED"
        evidence["measurement_protocol"]="CONTINUOUS_HUD_WINDOW_120S" if job.get("protocol")==FOCUS_PROTOCOL else "CONTINUOUS_HUD_WINDOW"
        evidence["retirement_scope"]="SHARED_SESSION_ONLY"
        # Cold-start and terminal memory belong to the whole player lifetime.
        for k in ("archivePrepareMs","startupMs","decoderStartupMs","retired_pss_delta_mib"):
            metrics.pop(k,None)
    if len(speeds(job))==1 and session is None and not buffered_proof:
        evidence["publication_qualification"]="LIVE_1X_ONLY"
    if buffered_proof:
        evidence["publication_qualification"]=BUFFERED_1X
        evidence["buffered_1x_evidence"]=buffered_proof
    return evidence

def adb(*args,timeout=30,check=True):
    return subprocess.run(["adb",*args],text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=timeout,check=check).stdout.strip().replace("\r","")

class EmulatorTransportLost(RuntimeError):
    """The CI emulator console and ADB transport have both disappeared."""


class EmulatorRecoveryExhausted(RuntimeError):
    """Stop the worker rather than record more failures against a dead device."""


CI_EMULATOR_PORT=5554
CI_EMULATOR_AVD="test"
CI_EMULATOR_OPTIONS=("-no-window","-no-snapshot","-noaudio","-no-boot-anim","-gpu","swiftshader_indirect","-no-metrics")
_CI_RESTARTS=0


def ci_recovery_enabled(physical=False):
    # Never restart a physical phone, a TV or an interactive emulator.
    return not physical and os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("PITWALL_CI_EMULATOR_RECOVERY")=="1"


def emulator_gone():
    # ADB errors alone can be transient, or an application test can fail while
    # the emulator is healthy. Require two independent refusals at the host
    # emulator console AND unavailable ADB before treating this as infra.
    for attempt in range(2):
        try:
            with socket.create_connection(("127.0.0.1",CI_EMULATOR_PORT),timeout=2):
                return False
        except ConnectionRefusedError:
            pass
        except OSError:
            return False
        try:
            if adb("get-state",timeout=5)=="device":
                return False
        except (OSError,subprocess.SubprocessError):
            pass
        if not attempt:time.sleep(.5)
    return True


def restart_ci_emulator(log_path):
    """Recreate the same AVD with unchanged profile, GPU and resource limits."""
    global _CI_RESTARTS
    if _CI_RESTARTS>=2:
        raise EmulatorRecoveryExhausted("CI emulator restart budget exhausted")
    if not emulator_gone():
        raise EmulatorRecoveryExhausted("emulator console is no longer confirmed absent; refusing restart")
    _CI_RESTARTS+=1
    sdk=os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    if not sdk:raise EmulatorRecoveryExhausted("Android SDK unavailable for recovery")
    cmd=[str(Path(sdk)/"emulator"/"emulator"),"-port",str(CI_EMULATOR_PORT),
         "-avd",CI_EMULATOR_AVD,*CI_EMULATOR_OPTIONS,"-wipe-data"]
    with Path(log_path).open("w") as stream:
        process=subprocess.Popen(cmd,stdin=subprocess.DEVNULL,stdout=stream,
                                 stderr=subprocess.STDOUT,start_new_session=True)
    try:
        deadline=time.monotonic()+300
        while time.monotonic()<deadline:
            if process.poll() is not None:
                raise EmulatorRecoveryExhausted("replacement emulator exited; inspect recovery log")
            try:
                if (adb("shell","getprop","sys.boot_completed",timeout=10)=="1"
                    and "package:" in adb("shell","pm","path","android",timeout=10)):
                    for key in ("window_animation_scale","transition_animation_scale","animator_duration_scale"):
                        adb("shell","settings","put","global",key,"0",timeout=10)
                    adb("shell","input","keyevent","82",timeout=10)
                    return
            except (OSError,subprocess.SubprocessError):
                pass
            time.sleep(2)
        raise EmulatorRecoveryExhausted("replacement emulator did not boot within 300 seconds")
    except BaseException:
        if process.poll() is None:
            process.terminate()
            try:process.wait(timeout=10)
            except subprocess.TimeoutExpired:process.kill();process.wait(timeout=10)
        raise


def archive_transport_attempt(out,error):
    history=out/"previous-attempts"/str(time.time_ns())
    history.mkdir(parents=True)
    for file in out.iterdir():
        if file.is_file():shutil.move(str(file),history/file.name)
    (history/"recovery-reason.txt").write_text(str(error)+"\n")
    return history


def validate_checkpoint(previous,out,job,source,bundle_hash,apks,guest,qemu,physical=False):
    inventory=cases(job)
    require(not physical and previous["source"]==source and previous["bundle"]==bundle_hash
        and previous["apks"]==apks and previous["job"]==job and previous["expected"]==inventory
        and previous["guest"]==guest and previous["emulator"]==qemu,"checkpoint identity mismatch")
    records=previous["records"]
    require(len(records)<=len(inventory),"extra checkpoint cases")
    for c,record in zip(inventory,records):
        require(record["case"]==c and record["status"] in ("PASS","FAIL"),"checkpoint case mismatch")
        if record["status"]=="PASS":
            require(record["raw"]=={ext:digest(out/f"{c['id']}.{ext}") for ext in ("txt","log")},"checkpoint raw hash mismatch")
            data=parse_case(out,job,c,qemu)
            require(all(record[k]==v for k,v in data.items()),"checkpoint evidence mismatch")
    return records

def run_job(job,out,source,bundle,physical=False,expected_hz=None,prepared=False,reset_packages=False):
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    enabled=ci_recovery_enabled(physical)
    for attempt in range(2):
        try:
            if enabled and emulator_gone():
                raise EmulatorTransportLost("CI emulator absent before shard")
            return _run_job(job,out,source,bundle,physical,expected_hz,prepared,reset_packages)
        except (EmulatorTransportLost,OSError,subprocess.SubprocessError,RuntimeError) as exc:
            if isinstance(exc,EmulatorRecoveryExhausted):raise
            if isinstance(exc,RuntimeError) and not isinstance(exc,EmulatorTransportLost) and str(exc)!="Android services not ready":raise
            if not enabled or not emulator_gone():raise
            # A genuine application failure must remain a failure, including
            # when a subsequent case loses the emulator. Never erase it.
            manifest=out/"shard.json"
            records=json.loads(manifest.read_text()).get("records",[]) if manifest.is_file() else []
            genuine_failure=any(r["status"]!="PASS" and r.get("infrastructure")!="EMULATOR_TRANSPORT_LOST" for r in records)
            if attempt:
                raise EmulatorRecoveryExhausted("emulator lost again in the same logical shard") from exc
            if genuine_failure:
                history=out/"previous-attempts"/str(time.time_ns())
                history.mkdir(parents=True)
                (history/"recovery-reason.txt").write_text(str(exc)+"\n")
            else:
                # Entire matched group is rerun on the same fresh AVD; never
                # combine half a comparison from before and after a crash.
                history=archive_transport_attempt(out,exc)
            print(f"RECOVER {job['id']}: {exc}",flush=True)
            try:restart_ci_emulator(history/"emulator-restart.log")
            except Exception as error:raise EmulatorRecoveryExhausted(str(error)) from error
            if genuine_failure:return False
            prepared=False
    raise EmulatorRecoveryExhausted("unreachable recovery state")


def _run_job(job,out,source,bundle,physical=False,expected_hz=None,prepared=False,reset_packages=False):
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    previous=None
    if (out/"shard.json").exists():
        require(not physical,"refusing stale physical evidence")
        try:previous=json.loads((out/"shard.json").read_text())
        except (ValueError,OSError):previous={}

    adb("wait-for-device",timeout=120)
    adb("logcat","-G","32M",check=False)
    for _ in range(45):
        if adb("shell","getprop","sys.boot_completed")=="1" and "package:" in adb("shell","pm","path","android"):break
        time.sleep(2)
    else:raise RuntimeError("Android services not ready")
    qemu=adb("shell","getprop","ro.kernel.qemu")=="1"
    require(qemu!=physical,"wrong physical/emulator mode")
    guest=[job["profile_id"],adb("shell","getprop","ro.build.version.sdk"),adb("shell","getprop","ro.product.cpu.abi"),adb("shell","cat","/sys/devices/system/cpu/online"),re.search(r"MemTotal:\s+(\d+)",adb("shell","cat","/proc/meminfo")).group(1)]
    (out/"pitwall-guest-identity.txt").write_text("|".join(guest)+"\n")
    if not physical:validate_guest(out,job["profile_id"])
    apks={name:digest(path) for name,path in (("debug",APK),("tests",TEST_APK),("benchmark",BENCH_APK)) if path.is_file()}
    require({"debug","tests"}<=set(apks),"missing exact APKs")
    if not physical:require("benchmark" in apks,"missing exact benchmark target")
    if reset_packages:
        for pkg in ("app.grandvisor.test","app.grandvisor"):
            if "package:" in adb("shell","pm","path",pkg,check=False):
                adb("shell","am","force-stop",pkg)
                if adb("shell","pm","clear",pkg)!="Success":
                    raise RuntimeError("app state reset failed: "+pkg)
    if prepared:
        prepared=all("package:" in adb("shell","pm","path",pkg,check=False) for pkg in ("app.grandvisor","app.grandvisor.test"))
    if not prepared:
        adb("install","-r","-t",str(APK),timeout=300)
        adb("install","-r","-t",str(TEST_APK),timeout=300)
    inventory=cases(job);records=[];bundle_hash=digest(bundle) if bundle else None
    if previous is not None:
        try:
            records=validate_checkpoint(previous,out,job,source,bundle_hash,apks,guest,qemu,physical)
            # All multi-variant comparison groups, including screening,
            # must retain a common guest and attempt. A complete sealed shard
            # is reusable; partial or failed matched groups are rerun intact.
            if len(records)!=len(inventory) or any(r["status"]!="PASS" for r in records):
                raise ValueError("incomplete matched group must be repeated together")
        except (ValueError,KeyError,OSError,TypeError) as exc:
            history=out/"previous-attempts"/str(time.time_ns())
            history.mkdir(parents=True)
            for file in out.iterdir():
                if file.is_file():shutil.move(str(file),history/file.name)
            (history/"recovery-reason.txt").write_text(str(exc)+"\n")
            (out/"pitwall-guest-identity.txt").write_text("|".join(guest)+"\n")
            records=[]
    def seal():
        shard=dict(schema=1,source=source,bundle=bundle_hash,job=job,guest=guest,emulator=qemu,apks=apks,expected=inventory,records=records)
        temp=out/"shard.tmp"
        temp.write_text(json.dumps(shard,sort_keys=True)+"\n")
        temp.replace(out/"shard.json")
    for index,case in enumerate(inventory):
        if index<len(records) and records[index]["status"]=="PASS":
            print(f"REUSED VERIFIED {job['id']} {case['id']}",flush=True)
            continue
        if index<len(records):
            history=out/"previous-attempts"/case["id"]/str(time.time_ns())
            history.mkdir(parents=True)
            for file in out.glob(case["id"]+".*"):shutil.copy2(file,history/file.name)
        stem=case["id"];txt=out/f"{stem}.txt";log=out/f"{stem}.log"
        print(f"START {job['id']} {stem}",flush=True)
        lost=False
        try:
            adb("shell","am","force-stop","app.grandvisor",check=False)
            adb("shell","am","force-stop","app.grandvisor.test",check=False)
            adb("logcat","-c")
            with log.open("w") as stream:
                logger=subprocess.Popen(["adb","logcat","-v","threadtime","-s","PitwallFeedBench:I","PitwallOverlayTrial:I","GrandVisorSingleDecoder:I","PitwallOverlayPerf:I","PitwallPlanI:I","PitwallHudPresent:I","AndroidRuntime:E","*:S"],stdout=stream,stderr=subprocess.STDOUT)
                try:
                    cmd=["adb","shell","am","instrument","-w","-e","class",CLASS+"#pairedProductionMapAndTowerTrialsWithClearVideo","-e","overlayScope",job["scope"],"-e","overlayProof",f"feeds{job['fps']}","-e","overlayRunKind",case["runKind"],"-e","feedCount",str(job["feeds"]),"-e","feedQuality",job["quality"],"-e","feedCase",case["variant"]]
                    if job.get("quality")=="hud_only":
                        cmd=["adb","shell","am","instrument","-w","-e","class",CLASS+"#pairedProductionMapAndTowerTrialsWithClearVideo","-e","planIHudOnly","true","-e","overlayScope",job["scope"],"-e","feedCase",case["variant"],"-e","hudFps",str(job["fps"])]
                    if job.get("tier") in ("focused","quick","screen"):cmd+=["-e","feedScreenPhaseMs",str(phase_ms(job,case))]
                    if job.get("tier")=="plan_i_v2":
                        cmd+=["-e","planIHudMetrics","true"]
                        if job.get("protocol")=="short-v1":cmd+=["-e","planIShortProtocol","true"]
                    if job.get("trace_schema",1)>=4 and job["quality"]!="hud_only":
                        cmd+=["-e","planIIndependentBlock",str(case["block"])]
                    if qemu:cmd+=["-e","pitwallClearEmulatorCodecProof","true"]
                    if expected_hz:cmd+=["-e","overlayExpectedHz",str(expected_hz)]
                    with txt.open("w") as output:
                        try:
                            completed=subprocess.run(cmd+[RUNNER],stdout=output,stderr=subprocess.STDOUT,timeout=(360 if job.get("protocol")=="short-v1" else 1200) if case["runKind"]=="endurance" else 240)
                            if completed.returncode:output.write(f"\nPROCESS_RETURN_CODE={completed.returncode}\n")
                        except subprocess.TimeoutExpired:output.write("\nWATCHDOG_TIMEOUT\n")
                finally:
                    time.sleep(.4);logger.terminate()
                    try:logger.wait(5)
                    except subprocess.TimeoutExpired:logger.kill();logger.wait()
            if "PROCESS_RETURN_CODE=" in txt.read_text():raise ValueError("instrumentation returned nonzero")
            data=parse_case(out,job,case,qemu)
        except Exception as error:
            if not txt.exists():txt.write_text(str(error)+"\n")
            if not log.exists():log.write_text("")
            data=dict(status="FAIL",error=str(error))
            lost=ci_recovery_enabled(physical) and emulator_gone()
            if lost:
                # Explicit test assertions and completed instrumentation are
                # not infrastructure failures, even if the emulator dies later.
                raw=txt.read_text(errors="replace")
                asserted=re.search(r"FAILURES!!!|AssertionFailedError|AssertionError|INSTRUMENTATION_STATUS_CODE:\s*-2|OK \(1 test\)",raw)
                if not asserted and (isinstance(error,(OSError,subprocess.SubprocessError)) or str(error)=="instrumentation returned nonzero" or "WATCHDOG_TIMEOUT" in raw):
                    data["infrastructure"]="EMULATOR_TRANSPORT_LOST"
                (out/f"{stem}.diagnostic.txt").write_text("Host emulator console refused and ADB unavailable; live guest diagnostics unavailable.\n")
            else:
                try:(out/f"{stem}.diagnostic.txt").write_text(adb("logcat","-d","-t","300",check=False,timeout=10))
                except Exception:pass
                try:(out/f"{stem}.crash.log").write_text(adb("logcat","-b","crash","-d",check=False,timeout=10))
                except Exception:pass
                try:(out/f"{stem}.exit-info.txt").write_text(adb("shell","dumpsys","activity","exit-info","app.grandvisor",check=False,timeout=10))
                except Exception:pass
        record=dict(case=case,**data,raw={"txt":digest(txt),"log":digest(log)})
        if index<len(records):records[index]=record
        else:records.append(record)
        print(f"{data['status']} {job['id']} {stem}: {data.get('activation',data.get('error',''))}",flush=True)
        # Retain progressive manifests in case GitHub stops the runner.
        seal()
        if lost:raise EmulatorTransportLost(f"{job['id']} {stem}: {data.get('error','transport lost')}")
    return all(r["status"]=="PASS" for r in records)

def report(root,source,out,tier="exhaustive",selection=None):
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    selected=json.loads(Path(selection).read_text()) if selection else None
    require((tier=="adaptive")==bool(selected),"adaptive report needs its sealed selection")
    if selected:require(selected["source"]==source,"selection source mismatch")
    wanted={j["id"]:j for j in (selected["jobs"] if selected else matrix(tier)["include"])};found=set();errors=[];results=[];bundle_ids=set();apk_ids=set()
    for path in sorted(Path(root).glob("*/shard.json")):
        try:
            d=json.loads(path.read_text());job=d["job"];jid=job["id"]
            require(jid in wanted and jid not in found and wanted[jid]==job,"unexpected/duplicate shard")
            found.add(jid)
            require(path.parent.name=="rust-feed-"+jid and d["source"]==source and d["emulator"] is True,"wrong run source")
            require(d["guest"]==validate_guest(path.parent,job["profile_id"]),"wrong emulator guest")
            require(re.fullmatch("[0-9a-f]{64}",d["bundle"]),"wrong bundle digest")
            require(set(d["apks"])=={"debug","tests","benchmark"} and all(re.fullmatch("[0-9a-f]{64}",v) for v in d["apks"].values()),"wrong APK identity")
            bundle_ids.add(d["bundle"]);apk_ids.add(json.dumps(d["apks"],sort_keys=True))
            inventory=cases(job);require(d["expected"]==inventory,"wrong case plan")
            for index,c in enumerate(inventory):
                if index>=len(d["records"]):results.append(dict(job=job,case=c,status="MISSING"));continue
                r=d["records"][index]
                try:
                    require(r["case"]==c,"case inventory mismatch")
                    require(r["raw"]=={ext:digest(path.parent/f"{c['id']}.{ext}") for ext in ("txt","log")},"raw evidence hash mismatch")
                    parsed=parse_case(path.parent,job,c)
                    require(r["status"]=="PASS" and all(r[k]==v for k,v in parsed.items()),"sealed result mismatch")
                    results.append(dict(job=job,case=c,**parsed))
                except Exception as e:results.append(dict(job=job,case=c,status="FAIL",error=r.get("error",str(e))))
            require(len(d["records"])<=len(inventory),"extra cases")
        except Exception as e:errors.append(f"{path.parent.name}: {e}")
    for jid in sorted(set(wanted)-found):
        errors.append("missing shard "+jid)
        results.extend(dict(job=wanted[jid],case=c,status="MISSING") for c in cases(wanted[jid]))
    if len(bundle_ids)!=1 or len(apk_ids)!=1:errors.append("multiple/missing exact APK bundles")
    if selected and (bundle_ids!={selected["bundle"]} or apk_ids!={json.dumps(selected["apks"],sort_keys=True)}):errors.append("adaptive APK/bundle mismatch")
    comparisons=[];groups=defaultdict(list)
    for r in results:
        j=r["job"];groups[j["id"]].append(r)
    def workload(job):
        return (job["profile_id"],job["quality"],job["fps"],job["feeds"],job["scope"],job["kind"])
    keys=("submitted_1x_per_s","submitted_15x_per_s","peak_pss_mib","pss_after_mib","cpu_core_pct","sampled_pss_growth_mib","retired_pss_delta_mib")
    for shard,items in groups.items():
        group=workload(items[0]["job"])
        passed=[r for r in items if r["status"]=="PASS"]
        job=items[0]["job"]
        reference=job.get("control_variant","compose" if job.get("tier")=="focused" else "native")
        ref={r["case"]["block"]:r for r in passed if r["case"]["variant"]==reference}
        for r in passed:
            control=ref.get(r["case"]["block"])
            if control and r is not control and r["fixtureSha256"]==control["fixtureSha256"]:
                comparisons.append(dict(group=group,shard=shard,map=VARIANTS[reference].get("map","TRACK"),variant=r["case"]["variant"],control=reference,block=r["case"]["block"],activation=r["activation"],control_activation=control["activation"],publication_qualification=publication_label(r,control),delta={k:round(float(r["metrics"][k])-float(control["metrics"][k]),3) for k in keys},verdict="BUFFERED_PLAYBACK_COMPARISON_NOT_LIVE_STITCHING_PROOF" if publication_label(r,control)==BUFFERED_1X else "SCREENING_OR_REPEAT_ONLY_NOT_PHYSICAL_ACCEPTANCE"))
    # Incremental HUD cost against matching video-only source count; no false additive memory accounting.
    off={workload(items[0]["job"])[:4]:next((r for r in items if r["status"]=="PASS"),None)
         for items in groups.values() if items[0]["job"]["scope"]=="OFF" and items[0]["job"]["kind"] in ("screen","quality")}
    hud_cost=[]
    for r in results:
        j=r["job"];baseline=off.get((j["profile_id"],j["quality"],j["fps"],j["feeds"]))
        if r["status"]=="PASS" and baseline and j["scope"]!="OFF" and j["kind"] in ("screen","quality") and r["fixtureSha256"]==baseline["fixtureSha256"]:
            hud_cost.append(dict(profile=j["profile_id"],quality=j["quality"],fps=j["fps"],feeds=j["feeds"],scope=j["scope"],variant=r["case"]["variant"],activation=r["activation"],control_activation=baseline["activation"],
                qualification="UNMATCHED_WORKER_SCREEN_ONLY_NOT_CAUSAL",publication_qualification=publication_label(r,baseline),delta={k:round(float(r["metrics"][k])-float(baseline["metrics"][k]),3) for k in keys}))
    # Paired repeat medians and ranges (only fully activated candidates).
    repeat_pairs=defaultdict(list)
    for c in comparisons:
        if c["group"][5]=="repeat" and c["activation"]!="PARTIAL_OR_UNSUPPORTED" and c["control_activation"]!="PARTIAL_OR_UNSUPPORTED":repeat_pairs[(c["group"],c["variant"],c["shard"])].append(c)
    repeats=[dict(group=g,variant=v,shard=shard,blocks=len(rows),complete_six_blocks={r["block"] for r in rows}==set(range(1,7)) and len(rows)==6,buffered_blocks=sum(r["publication_qualification"]==BUFFERED_1X for r in rows),median_delta={k:statistics.median([r["delta"][k] for r in rows]) for k in keys},min_delta={k:min(r["delta"][k] for r in rows) for k in keys},max_delta={k:max(r["delta"][k] for r in rows) for k in keys}) for (g,v,shard),rows in repeat_pairs.items()]
    # Compare each successive feed count with the same renderer, source tier, rate and scope.
    screen={(r["job"]["profile_id"],r["job"]["quality"],r["job"]["fps"],r["job"]["feeds"],r["job"]["scope"],r["case"]["variant"]):r for r in results if r["status"]=="PASS" and r["job"]["kind"]=="screen" and r["activation"]!="PARTIAL_OR_UNSUPPORTED" and not (r["job"].get("focused_extra") and r["case"]["variant"]==r["job"].get("control_variant"))}
    scaling=[]
    for key,r in screen.items():
        p,q,f,n,s,v=key;previous=screen.get((p,q,f,n-1,s,v))
        if previous:scaling.append(dict(profile=p,quality=q,fps=f,from_feeds=n-1,to_feeds=n,scope=s,variant=v,qualification="CROSS_SHARD_SCREEN_ONLY_NOT_CAUSAL",publication_qualification=publication_label(r,previous),delta={k:round(float(r["metrics"][k])-float(previous["metrics"][k]),3) for k in keys}))
    shortlist=[]
    for shard,items in groups.items():
        group=workload(items[0]["job"])
        eligible=[r for r in items if r["status"]=="PASS" and r["activation"]!="PARTIAL_OR_UNSUPPORTED"]
        def values(r):
            m=r["metrics"]
            return (-float(m["submitted_1x_per_s"]),-float(m["submitted_15x_per_s"]),float(m["peak_pss_mib"]),float(m["cpu_core_pct"]))
        for r in eligible:
            a=values(r)
            if not any(all(x<=y for x,y in zip(values(o),a)) and any(x<y for x,y in zip(values(o),a)) for o in eligible if o is not r):
                shortlist.append(dict(group=group,shard=shard,variant=r["case"]["variant"],metrics=r["metrics"],publication_qualification=publication_label(r),qualification="REQUIRES_REPEATED_FULL_DURATION"))
    counts=dict(Counter(r["status"] for r in results))
    summary=dict(source=source,research_tier=tier,qualification="TARGETED_CI_REPAIR_ONLY_NOT_DECISION_EVIDENCE" if tier=="repair" else "FULL_DURATION_RESEARCH" if tier=="exhaustive" else "SELECTED_REPEATS_NOT_EXHAUSTIVE" if tier=="adaptive" else "SHORT_SCREEN_NOT_ACCEPTANCE",bundle=next(iter(bundle_ids)) if len(bundle_ids)==1 else None,apks=json.loads(next(iter(apk_ids))) if len(apk_ids)==1 else None,planned_shards=len(wanted),observed_shards=len(found),planned_cases=sum(len(cases(j)) for j in wanted.values()),counts=counts,errors=errors,publication_qualification_counts=dict(Counter(publication_label(r) for r in results if r["status"]=="PASS")),notes=SPEC["notes"],shortlist=shortlist,comparisons=comparisons,hud_cost=hud_cost,repeat_statistics=repeats,feed_scaling=scaling,results=results)
    (out/"summary.json").write_text(json.dumps(summary,indent=2)+"\n")
    with (out/"measurements.csv").open("w",newline="") as f:
        metric_keys=sorted({k for r in results for k in r.get("metrics",{})})
        w=csv.DictWriter(f,fieldnames=["source","shard","case_id","profile","quality","fps","feeds","scope","kind","variant","block","status","activation","error","route","hardwareProof","fixtureSha256","publication_qualification"]+["metric_"+k for k in metric_keys]);w.writeheader()
        for r in results:
            j=r["job"];c=r["case"]
            w.writerow(dict(source=source,shard=j["id"],case_id=c["id"],profile=j["profile_id"],quality=j["quality"],fps=j["fps"],feeds=j["feeds"],scope=j["scope"],kind=j["kind"],variant=c["variant"],block=c["block"],status=r["status"],activation=r.get("activation"),error=r.get("error"),route=r.get("route"),hardwareProof=r.get("hardwareProof"),fixtureSha256=r.get("fixtureSha256"),publication_qualification=publication_label(r) if r["status"]=="PASS" else None,**{"metric_"+k:v for k,v in r.get("metrics",{}).items()}))
    print(json.dumps(dict(planned_shards=len(wanted),observed_shards=len(found),counts=counts,errors=errors[:20])))
    return not errors and counts.get("PASS",0)==summary["planned_cases"] and len(results)==summary["planned_cases"]

def main():
    action,*args=sys.argv[1:]
    if action=="matrix":print(json.dumps(matrix(),separators=(",",":")))
    elif action=="run":
        jid,out,source,bundle=args
        job=next(j for j in matrix()["include"] if j["id"]==jid)
        sys.exit(0 if run_job(job,out,source,bundle) else 1)
    elif action=="report":sys.exit(0 if report(*args) else 1)
    elif action=="physical":
        # Phone-compatible adb/aShell/Bugjaeger workflow: real hardware only.
        # args: quality fps feeds scope kind output exact SHA expectedHz
        quality,fps,feeds,scope,kind,out,source,hz=args
        job=dict(id=f"physical-{quality}-{fps}-{feeds}-{scope}-{kind}",profile_id="physical",quality=quality,fps=int(fps),feeds=int(feeds),scope=scope,kind=kind)
        require(scope in SCOPES and kind in ("screen","quality","repeat","endurance") and int(feeds) in range(1,9),"invalid physical request")
        sys.exit(0 if run_job(job,out,source,None,True,float(hz)) else 1)
    else:raise ValueError(action)
if __name__=="__main__":main()
