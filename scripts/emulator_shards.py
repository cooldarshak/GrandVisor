"""Exact-source emulator matrix and fail-closed evidence verification."""
import hashlib
import json
import re
import sys
from collections import Counter
from pathlib import Path

PROFILES = {
    "phone31": (31, "google_apis", "x86_64", "pixel_2", "3072M"),
    "tv31-lowram": (31, "android-tv", "x86", "tv_1080p", "2048M"),
    "phone36": (36, "google_apis", "x86_64", "pixel_2", "3072M"),
}
SHARDS = ("integration", "smoke25", "long50", "history50", "cadence50",
          "hud-map50", "hud-tower50", "hud-combined50",
          "hud-map25", "hud-tower25", "hud-combined25", "raw50", "raw25")
CRITICAL_MODES={"integration","minified","route-soak","tls-only"}
FULL_SCOPES = ("BOTH", "MAP", "TOWER", "OFF")
FULL_SHARDS = tuple(f"full{fps}-{scope.lower()}" for fps in (25,50) for scope in FULL_SCOPES)
SHARDS += FULL_SHARDS
HUD_SHARDS = ("hud-map50", "hud-tower50", "hud-combined50", "raw50",
              "hud-map25", "hud-tower25", "hud-combined25", "raw25")

def shards(proof):
    return SHARDS + (("minified","route-soak") if proof else ())
def matrix(layout, proof):
    if layout not in ("serial", "parallel", "equivalence") or (layout == "equivalence" and not proof):
        raise ValueError("duplicated serial/parallel equivalence allowed only for non-distributable proof")
    rows = []
    for profile, (api, target, arch, device, ram) in PROFILES.items():
        modes = ("tls-only",) if api == 36 else (
            ("full",) if layout == "serial" else shards(proof) if layout == "parallel" else ("full",) + shards(proof))
        for mode in modes:
            artifact = profile if mode in ("full", "tls-only") else profile + "-" + mode
            rows.append(dict(profile_id=profile, api=api, target=target, arch=arch,
                             device=device, ram=ram, mode=mode, artifact_id=artifact))
    # Schedule the previously slowest measured and longest new blocks first.
    # This is a scheduling hint, never a substitute for any mandatory gate.
    priority = {"full": 1000, "minified": 100, "route-soak": 90, "full50-both": 35, "full25-both": 35, "long50": 14, "smoke25": 10,
                "integration": 8, "tls-only": 4}
    rows.sort(key=lambda r: -priority.get(r["mode"], 2 + len(expected_trials(r["mode"]))))
    return {"include": rows}

def gate(name, count, scope="", proof=""):
    return f"{name}|{scope}|{proof}|OK ({count} {'test' if count == 1 else 'tests'})"

def expected_gates(mode, proof):
    if mode in FULL_SHARDS:
        family,scope=mode.split("-")
        return [gate("OverlayProductionComparisonAndroidTest",1,scope.upper(),family)]
    g0 = [gate("ArchitectureG0AndroidTest",4), gate("ArchitectureGAAndroidTest",2),
          gate("ArchitectureGBAndroidTest",15),
          gate("NativePlanVTimingAndroidTest",4),gate("NativePlanVPrefixDigestAndroidTest",1),
          gate("PlanA2NativeSessionShadowAndroidTest",8),gate("PlanA2SelectionShadowObserverAndroidTest",4)]
    sprite = gate("OverlaySpriteRendererAndroidTest",21)
    tls = gate("PitwallTlsAndroidTest",2)
    plan_j = gate("PlanJProductionAndroidTest",7)
    if mode == "tls-only":
        return g0 + [sprite,plan_j,tls]
    integration = g0 + [gate("OverlayRetainedRenderNodeAndroidTest",2),sprite,plan_j,
        gate("SurfaceDecoderSceneInstrumentationTest",2),gate("SingleDecoderSceneInstrumentationTest",1),
        gate("FiveSourceSceneRelayoutAndroidTest",1),gate("PickerPredecodeBenchmarkAndroidTest",1),
        gate("SceneAsyncTextureLatchAndroidTest",1),gate("BakedCastCaptureAndroidTest",4),
        gate("HudPanelParityAndroidTest",3),
        gate("ArchiveSegmentDeliveryAndroidTest",2),
        gate("HevcSingleDecoderInstrumentationTest",2),gate("HevcComposedPlaybackInstrumentationTest",1),
        gate("ArchiveStartupPlaybackAndroidTest",5),gate("BakedCastEncodedAvAndroidTest",1),
        gate("CastLifecycleAndroidTest",1),gate("SingleFeedRelayoutAndroidTest",3),tls]
    minified = [gate("R4UpgradeSeedAndroidTest",1),gate("MinifiedNativeRuntimeAndroidTest",1)] if proof else []
    route_soak=[gate("R4RouteOwnershipSoakAndroidTest",1)] if proof else []
    smoke = [gate("OverlayProductionComparisonAndroidTest",1,s) for s in ("BOTH","MAP","TOWER","OFF")]
    long = [gate("OverlayProductionComparisonAndroidTest",1,s,"long50") for s in ("OFF","BOTH","MAP","TOWER")]
    history = [gate("OverlayProductionComparisonAndroidTest",1,"BOTH",p) for p in ("history50","cadence50")]
    hud = [gate("OverlayProductionComparisonAndroidTest",1,s,"atlas50") for s in ("MAP","TOWER")]
    hud += [gate("OverlayProductionComparisonAndroidTest",1,"BOTH","coord50")]
    surfaces=[gate("OverlayProductionComparisonAndroidTest",1,s,"surface50") for s in ("MAP","TOWER","BOTH")]
    def at25(gates):
        return [g.replace("atlas50|","atlas25|").replace("coord50|","coord25|").replace("surface50|","surface25|") for g in gates]
    raw50=[gate("OverlayProductionComparisonAndroidTest",1,s,"raw50") for s in ("MAP","TOWER","BOTH")]
    raw25=[gate("OverlayProductionComparisonAndroidTest",1,s,"raw25") for s in ("MAP","TOWER","BOTH")]
    return {"full":integration+smoke+long+history+hud+surfaces+at25(hud+surfaces)+raw50+raw25+[g for shard in FULL_SHARDS for g in expected_gates(shard,proof)]+minified+route_soak, "integration":integration,
            "smoke25":smoke,"smoke25-both":smoke[:1],"smoke25-map":smoke[1:2],"smoke25-tower-off":smoke[2:],"long50":long,"history-cadence":history,"history50":[history[0]],"cadence50":[history[1]],"cadence50-release":[history[1]],"hud50":hud,"surface50":surfaces,
            "hud-map50":[hud[0]],"hud-tower50":[hud[1]],"hud-combined50":[hud[2]]+surfaces,
            "hud-map25":at25([hud[0]]),"hud-tower25":at25([hud[1]]),"hud-combined25":at25([hud[2]]+surfaces),
            "raw50":raw50,"raw25":raw25,"minified":minified,"route-soak":route_soak,"route-smoke":route_soak}[mode]

def expected_trials(mode):
    if mode in FULL_SHARDS:
        family,scope=mode.split("-"); scope=scope.upper()
        indices=range(1,16) if scope=="BOTH" else (1,) if scope=="OFF" else (1,4,5,6,9,10,11,14,15)
        return [(family,scope,i) for i in indices]
    smoke = [( "smoke25",scope,i) for scope,n in (("BOTH",18),("MAP",18),("TOWER",6)) for i in range(1,n+1)]
    smoke += [("smoke25","OFF",i) for i in (1,6)]
    long = [("long50",scope,i) for scope,n in (("OFF",1),("BOTH",3),("MAP",4),("TOWER",2)) for i in range(1,n+1)]
    history = [(p,"BOTH",i) for p,n in (("history50",2),("cadence50",5)) for i in range(1,n+1)]
    hud = [("atlas50",s,i) for s,n in (("MAP",7),("TOWER",8)) for i in range(1,n+1)]
    hud += [("coord50","BOTH",i) for i in (1,2,3,4)]
    surfaces=[("surface50",s,i) for s,n in (("MAP",2),("TOWER",2),("BOTH",3)) for i in range(1,n+1)]
    def at25(trials):
        return [(family.replace("50","25"),scope,i) for family,scope,i in trials]
    raw50=[("raw50",s,i) for s,n in (("MAP",2),("TOWER",2),("BOTH",3)) for i in range(1,n+1)]
    raw25=at25(raw50)
    return {"full":smoke+long+history+hud+surfaces+at25(hud+surfaces)+raw50+raw25+[t for shard in FULL_SHARDS for t in expected_trials(shard)],"smoke25":smoke,"smoke25-both":[t for t in smoke if t[1]=="BOTH"],"smoke25-map":[t for t in smoke if t[1]=="MAP"],"smoke25-tower-off":[t for t in smoke if t[1] in ("TOWER","OFF")],"long50":long,"history-cadence":history,
            "history50":[t for t in history if t[0]=="history50"],"cadence50":[t for t in history if t[0]=="cadence50"],"cadence50-release":[t for t in history if t[0]=="cadence50"],
            "hud50":hud,"surface50":surfaces,
            "hud-map50":[t for t in hud if t[:2]==("atlas50","MAP")],
            "hud-tower50":[t for t in hud if t[:2]==("atlas50","TOWER")],
            "hud-combined50":[t for t in hud if t[0]=="coord50"]+surfaces,
            "hud-map25":at25([t for t in hud if t[:2]==("atlas50","MAP")]),
            "hud-tower25":at25([t for t in hud if t[:2]==("atlas50","TOWER")]),
            "hud-combined25":at25([t for t in hud if t[0]=="coord50"]+surfaces),
            "raw50":raw50,"raw25":raw25,"minified":[],"route-soak":[],"route-smoke":[],"integration":[],"tls-only":[]}[mode]

def digest(path):
    with Path(path).open("rb") as f:
        return hashlib.file_digest(f,"sha256").hexdigest()

def require(ok, detail):
    if not ok: raise ValueError(detail)

def raw_trials(root, mode=None):
    rows = []
    for path in sorted(root.glob("pitwall-overlay-production-*.txt")):
        for line in path.read_text().splitlines():
            if "PitwallOverlayTrial" not in line or " fixture=" not in line: continue
            d = dict(re.findall(r"(\w+)=([^\s]+)",line))
            fields = ("proof","scope","trial","map","fixture","mapBackend","towerBackend","hints",
                      "foreground","rowOffscreen","intervalNs","frozen","sourceFps")
            if d["proof"] in ("atlas50","coord50","atlas25","coord25"):
                coord=d["proof"] in ("coord50","coord25")
                native_reference=coord and d["trial"]=="4"
                if coord:
                    expected_backend="NATIVE" if native_reference else "GLES"
                    require(d["scope"]=="BOTH" and d["map"]=="TRACK" and d["mapBackend"]==d["towerBackend"]==expected_backend,"wrong combined renderer reference")
                require(d["atlasRequested"] == ("true" if (coord and not native_reference) or (not coord and d["trial"]!="1") else "false"),"wrong atlas candidate")
                require(d["hints"]==("true" if not coord and d["trial"]=="5" else "false"),"wrong hint candidate")
                require(d["instancingRequested"] == ("true" if d["trial"]=="3" else "false"),"wrong instancing candidate")
                frames,active,fallback = (int(d[k]) for k in ("overlaySwaps","atlasFrames","atlasFallbackFrames"))
                require((frames==0 if native_reference else frames>0) and active>=0 and fallback>=0 and
                        (active+fallback==frames if d["atlasRequested"]=="true" else active==fallback==0),"invalid atlas swap proof")
                instanced=int(d["instancedFrames"])
                require(0<=instanced<=active and (d["instancingRequested"]=="true" or instanced==0),"invalid instanced swap proof")
                damaged=int(d["damagedFrames"])
                require(d["damageRequested"] == ("true" if not coord and d["trial"]=="4" else "false"),"wrong damage candidate")
                require(0<=damaged<=frames and (d["damageRequested"]=="true" or damaged==0),"invalid damage swap proof")
                requested=coord and d["trial"] in ("2","3")
                require(d["coordinatedRequested"]==str(requested).lower(),"wrong coordinated candidate")
                ticks,shared,hinted=(int(d[k]) for k in ("coordinatedTicks","sharedTicks","hintedFrames"))
                require(0<=shared<=ticks and (ticks>0 if requested else ticks==0),"invalid coordinated tick proof")
                require(0<=hinted<=frames and (d["hints"]=="true" or hinted==0),"invalid hint proof")
                raw=not coord and d["trial"]=="6"
                swappy=not coord and d["trial"]=="7"
                fine=(coord and d["trial"]=="3") or (not coord and d["trial"]=="8")
                require(d["rawRequested"]==str(raw).lower() and d["swappyRequested"]==str(swappy).lower()
                    and d["fineTower"]==str(fine).lower(),"wrong extra HUD candidate")
                require(0<=int(d["rawViews"])<=int(raw),"invalid raw surface proof")
                require(0<=int(d["swappyFrames"])<=frames and (swappy or int(d["swappyFrames"])==0),"invalid Swappy proof")
                require(0<=int(d["fineFrames"])<=frames and (fine or int(d["fineFrames"])==0),"invalid fine-region proof")
                require(int(d["incrementalUploads"])>=0,"invalid incremental upload proof")
                fields += ("atlasRequested","instancingRequested","damageRequested","coordinatedRequested",
                           "rawRequested","swappyRequested","fineTower")
            if d["proof"] in ("surface50","surface25"):
                strategy=int(d["trial"])-1
                require(d["panelStrategy"]==str(strategy),"wrong panel strategy")
                expected=0 if strategy==0 else 1 if strategy==2 or d["scope"]!="BOTH" else 2
                require(int(d["panelActive"])==expected,"panel fallback or duplicate producer")
                require((int(d["panelDraws"])>0 and int(d["panelArea"])>0) if expected else
                        int(d["panelDraws"])==int(d["panelArea"])==0,"missing panel draw proof")
                fields+=("panelStrategy",)
            if d["proof"] in ("raw25","raw50"):
                strategy=int(d["trial"])
                expected=0 if strategy==1 else 1 if strategy==3 or d["scope"]!="BOTH" else 2
                require(d["fullRawRequested"]==str(strategy!=1).lower() and d["combinedRaw"]==str(strategy==3).lower(),
                        "wrong complete raw request")
                require(int(d["fullRawViews"])==expected and int(d["overlaySwaps"])>0,"complete raw not presented")
                fields+=("fullRawRequested","combinedRaw")
            if d["proof"] in ("full25","full50"):
                index=int(d["trial"])-1
                backends=(("COMPOSE","COMPOSE"),("COMPOSE","NATIVE"),("NATIVE","COMPOSE"),("NATIVE","NATIVE"),("GLES","GLES"))
                require(0<=index<15 and d["map"]==("TRACK","EDGE","PIT")[index//5],"wrong full-matrix map")
                require((d["mapBackend"],d["towerBackend"])==backends[index%5] and d["hints"]=="false","wrong full-matrix backend")
            key = [d[k] for k in fields]
            long = d["proof"] != "smoke25"
            fps=25 if d["proof"].endswith("25") and long else 50
            require(d["fixture"] == (f"22drivers_22rows_clear_atlas{fps}" if long else "22drivers_22rows_clear2tile"),"wrong fixture")
            for phase in ("1x","15x"):
                require(int(d["videoSubmitted"+phase]) >= 2 and int(d["videoCodecCallbacks"+phase]) >= 2,"missing fresh video proof")
                release = mode=="cadence50-release"
                require((d.get("releaseCadence")=="true")==release,"wrong cadence duration protocol")
                require(int(d["videoPhase"+phase+"Ms"]) >= (10000 if release else 30000 if long else 1),"truncated measurement")
            if long: require(d["sourceFps"]==str(fps) and d["correlationOwned"]=="true","missing source-fps correlation")
            rows.append(key)
    return sorted(rows)

def route_soak_evidence(root,gates,mode="route-soak"):
    if gate("R4RouteOwnershipSoakAndroidTest",1) not in gates: return None
    path=root/"pitwall-extra-R4RouteOwnershipSoakAndroidTest.txt"
    raw=path.read_text()
    rows=re.findall(r"R4_ROUTE_SOAK_COMPLETE cycles=(\d+) elapsedMs=(\d+) peakPssKiB=(\d+)",raw)
    duration=60000 if mode=="route-smoke" else 600000
    require(len(rows)==1 and int(rows[0][0])>=2 and int(rows[0][1])>=duration and int(rows[0][2])>0,f"invalid {duration//60000}-minute route soak evidence")
    requested=re.findall(r"R4_ROUTE_SOAK_COMPLETE [^\n]* requestedMs=(\d+)",raw)
    if mode=="route-smoke":require(requested==["60000"],"wrong publication ownership duration")
    elif requested:require(requested==["600000"],"wrong research ownership duration")
    for stage in ("baseline","active-sample","layout-panel-retired","video-surface-retired","archive-decoder-retired","cast-route-retired","settled"):
        require("stage="+stage+" " in raw,"missing route soak stage: "+stage)
    return digest(path)

def validate(root, mode, proof):
    gates = (root/"pitwall-gate-ledger.txt").read_text().splitlines()
    require(Counter(gates)==Counter(expected_gates(mode,proof)),f"{mode}: wrong mandatory gate inventory")
    trials = raw_trials(root,mode)
    require(Counter((r[0],r[1],int(r[2])) for r in trials)==Counter(expected_trials(mode)),f"{mode}: wrong trial inventory")
    return gates,trials

def validate_guest(root, profile):
    guest = (root/"pitwall-guest-identity.txt").read_text().strip().split("|")
    api,_,abi,_,_ = PROFILES[profile]
    require(len(guest)==5 and guest[:3]==[profile,str(api),abi] and guest[3] in ("0-1","0,1"),"wrong emulator profile")
    require((1000000 <= int(guest[4]) <= 2200000) if profile=="tv31-lowram" else 2200000 <= int(guest[4]) <= 3500000,"wrong guest RAM")
    return guest

def gate_reports(root, gates):
    expected={}
    for gate_entry in gates:
        name,scope,proof,footer=gate_entry.split("|")
        filename=f"{name}-{scope or 'none'}-{proof or 'none'}.txt"
        require(filename not in expected,"duplicate gate report")
        expected[filename]=footer
    reports={p.name:p for p in (root/"pitwall-gate-reports").glob("*.txt")}
    require(set(reports)==set(expected),"missing or extra per-gate raw evidence")
    for name,footer in expected.items():
        raw=reports[name].read_text()
        require(raw.splitlines().count(footer)==1 and not re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Process crashed",raw),"invalid raw gate footer: "+name)
    return {name:digest(p) for name,p in reports.items()}

def apk_identities(root,proof):
    result={}
    for line in (root/"pitwall-apk-identities.txt").read_text().splitlines():
        checksum,name=line.split()
        require(re.fullmatch("[0-9a-f]{64}",checksum) and name not in result,"invalid APK identity")
        result[name]=checksum
    require(set(result)==({"debug","tests","benchmark"} if proof else {"debug","tests"}),"wrong staged APK inventory")
    return result

def seal(root, profile, mode, proof, source, bundle):
    root = Path(root)
    gates,trials = validate(root,mode,proof)
    guest = validate_guest(root,profile)
    timings=root/"pitwall-gate-timings.tsv"
    data=dict(profile=profile,mode=mode,source=source,bundle=digest(bundle),guest=guest,gates=gates,trials=trials,
        timing_digest=digest(timings), route_soak=route_soak_evidence(root,gates,mode),
        ledger=digest(root/"pitwall-gate-ledger.txt"), gate_reports=gate_reports(root,gates), apks=apk_identities(root,proof),
        reports={p.name:digest(p) for p in sorted(root.glob("pitwall-overlay-production-*.txt"))})
    (root/"pitwall-shard-manifest.json").write_text(json.dumps(data,sort_keys=True)+"\n")

def verify(root,layout,proof,source,scope="full"):
    require(scope in ("full","repair"),"unknown verification scope")
    require(scope!="repair" or (layout=="parallel" and proof),"repair verification requires non-publishable parallel proof")
    root=Path(root)
    wanted={(r["profile_id"],r["mode"]):r for r in matrix(layout,proof)["include"]
            if scope=="full" or r["mode"] in CRITICAL_MODES}
    found={}
    for path in root.glob("*/pitwall-shard-manifest.json"):
        d=json.loads(path.read_text()); k=(d["profile"],d["mode"])
        require(k in wanted and k not in found,"unexpected/duplicate shard")
        r=wanted[k]; require(path.parent.name==f'g0-instrumentation-api-{r["api"]}-{r["artifact_id"]}',"wrong artifact/profile")
        require(d["source"]==source and re.fullmatch("[0-9a-f]{64}",d["bundle"]),"wrong source/bundle")
        require(d["guest"]==validate_guest(path.parent,k[0]),"wrong guest identity")
        require(d["ledger"]==digest(path.parent/"pitwall-gate-ledger.txt"),"ledger digest mismatch")
        require(d["reports"]=={p.name:digest(p) for p in sorted(path.parent.glob("pitwall-overlay-production-*.txt"))},"raw report digest mismatch")
        require(d["timing_digest"]==digest(path.parent/"pitwall-gate-timings.tsv"),"timing evidence digest mismatch")
        g,t=validate(path.parent,k[1],proof)
        require(g==d["gates"] and t==d["trials"],"manifest/raw mismatch")
        require(d["gate_reports"]==gate_reports(path.parent,g),"gate report digest mismatch")
        require(d["route_soak"]==route_soak_evidence(path.parent,g,k[1]),"route soak evidence mismatch")
        require(d["apks"]==apk_identities(path.parent,proof),"APK identity mismatch")
        found[k]=d
    require(set(found)==set(wanted),"missing emulator shard")
    require(len({d["bundle"] for d in found.values()})==1,"different staged APK bundles")
    require(len({json.dumps(d["apks"],sort_keys=True) for d in found.values()})==1,"different actual APK files")
    if scope=="full" and layout!="serial":
        for profile in ("phone31","tv31-lowram"):
            split=[found[profile,s] for s in shards(proof)]
            require(Counter(g for d in split for g in d["gates"])==Counter(expected_gates("full",proof)),
                    f"{profile}: parallel gates differ from full")
            require(Counter((r[0],r[1],int(r[2])) for d in split for r in d["trials"])==Counter(expected_trials("full")),
                    f"{profile}: parallel trials differ from full")
            if layout=="equivalence":
                full=found[profile,"full"]
                for field in ("gates","trials"):
                    canon=lambda a:Counter(json.dumps(x,sort_keys=True) for x in a)
                    require(canon(full[field])==canon([x for d in split for x in d[field]]),f"{profile}: serial/parallel {field} mismatch")
    timing_summary={}
    for (profile,mode),d in found.items():
        parent=root/f'g0-instrumentation-api-{wanted[profile,mode]["api"]}-{wanted[profile,mode]["artifact_id"]}'
        timings=(parent/"pitwall-gate-timings.tsv").read_text().splitlines()
        require(timings[0]=="class\tscope\tproof\tseconds\tstatus","wrong timing header")
        records=[r.split("\t") for r in timings[1:]]
        require(all(len(r)==5 and r[3].isdigit() and r[4]=="PASS" for r in records),"invalid timing outcome")
        require(Counter((r[0].split(".")[-1],r[1],r[2]) for r in records)==Counter(tuple(g.split("|")[:3]) for g in d["gates"]),"timing gate inventory mismatch")
        timing_summary.setdefault(profile,{})[mode]=sum(int(r[3]) for r in records)
    print(json.dumps({"gate_seconds":timing_summary,"scope":"SUM_INSTRUMENTATION_GATE_SECONDS_NOT_CI_WALL_TIME"},sort_keys=True))
    print(f"PASS: {len(found)} complete exact-source emulator artifacts ({layout}; {scope})")

if __name__=="__main__":
    action,*args=sys.argv[1:]
    if action=="matrix": print(json.dumps(matrix(args[0],args[1]=="1"),separators=(",",":")))
    elif action=="seal": seal(args[0],args[1],args[2],args[3]=="1",args[4],args[5])
    elif action=="verify": verify(args[0],args[1],args[2]=="1",args[3],*args[4:])
    else: raise ValueError(action)
