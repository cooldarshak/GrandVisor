import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from plan_a31_recording import audit, digest
from plan_a31_windows import endpoints, inspect_windows, timeline, W, H


def snapshot(ms,n):
    return dict(scope="OUTPUT_GEOMETRY_ONLY",elapsedNs=ms*1000000,
                path=("DIRECT" if n==1 else "COMPOSED")+"_SURFACE_VIEW",owner=n,
                display=0,surfaceGeneration=n,width=160,height=90,sourceRevision=None if n==1 else 5,
                windows=[dict(tile=i,source=i,priorTile=0 if not i else None,z=i,
                              xywh=[i*160/n,0,160/n,90]) for i in range(n)])


def proto(field,value):
    def varint(v):
        return bytes([v]) if v<128 else bytes([128+v%128])+varint(v>>7)
    if isinstance(value,int):
        return varint(field*8)+varint(value)
    return varint(field*8+2)+varint(len(value))+value


def trace_bytes(layers,skip=(),drop=None):
    # Android FrameTimelineEvent, actual display and surface starts plus frame ends.
    def packet(t,data):
        return proto(1,proto(8,t*1000000)+data)
    def frame(t,k,*fields):
        return packet(t,proto(76,proto(k,b"".join(proto(i,x) for i,x in enumerate(fields,1)))))
    tree=b"".join(proto(1,proto(1,pid)+proto(3,name)) for pid,name in
                  [(100,b"app.grandvisor"),(200,b"/system/bin/surfaceflinger")])
    data=packet(1000,proto(2,tree))
    for t in range(1340,2100,20):
        if t in skip:
            continue
        layer=layers[int(t>=1700)]["layer"].encode()
        data+=frame(t,4,t,t+1,t+2,100,layer,4 if t==drop else 1,1,0,1,1,1)
        data+=frame(t+2,2,t+3,t+2,200,1,1,0,1,1)
        data+=frame(t+4,5,t)+frame(t+6,5,t+3)
    return data


class Regions(unittest.TestCase):
    def setUp(self):
        self.a=dict(actionId="123:8",action="A22_CONTINUITY_0_TO_2",result="READY",
                    intentAtElapsedMs=1500,readinessObservedAtElapsedMs=1900,
                    motionEvidence=dict(viewportBefore=snapshot(1500,1),viewportAfter=snapshot(1900,2)))
        self.report=dict(run=123,sourceSha="a"*40,apkSha256="b"*64,actions=[self.a])
        self.sync=dict(self.report,cropXYWH=[0,0,160,90],anchors=[
            dict(elapsedMs=1000+i*1000,recordingPtsUs=i*1_000_000,uncertaintyUs=1000) for i in range(3)])
        self.row=dict(actionId="123:8",status="NO_ANOMALY_DETECTED",events=[],fromPtsUs=374000,toPtsUs=1026000)
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root=Path(tmp.name)

    def test_stale_and_reverse(self):
        self.a.update(action="A22_CONTINUITY_0_TO_1",
                      motionEvidence=dict(viewportBefore=snapshot(1500,2),viewportAfter=snapshot(1900,1)))
        self.assertIsNotNone(endpoints(self.a))
        for k,v in (("elapsedNs",123),("display",2),("sourceRevision",1)):
            self.assertIsNone(endpoints(dict(self.a,motionEvidence=dict(self.a["motionEvidence"],
                viewportAfter=dict(snapshot(1900,1),**{k:v})))))

    def test_recovery_uses_the_confirmed_single_feed_endpoint(self):
        self.a.update(action="A31_RECOVERY_0_3",
                      motionEvidence=dict(viewportBefore=snapshot(1500,2),viewportAfter=snapshot(1900,1)))
        self.assertIsNone(endpoints(self.a))
        self.assertIsNotNone(endpoints(self.a, expected_feeds=1))
        self.assertIsNone(endpoints(self.a, expected_feeds=2))
        self.row["expectedFeeds"] = 1
        inspect_windows(self.report, [self.row], iter(()))
        self.assertEqual(["COMPOSED_SURFACE_VIEW", "DIRECT_SURFACE_VIEW"], self.row["transition"])

    def test_stable_region_freezes_mid_change(self):
        self.a["motionEvidence"]["viewportBefore"]=snapshot(1500,2)
        frames=((t,bytes([122 if 610000<t<790000 else t//5000])*(W*H)) for t in range(380000,1021000,20000))
        inspect_windows(self.report,[self.row],frames)
        self.assertEqual("REVIEW",self.row["status"])
        self.assertEqual(["retainedRegion"],[w["phase"] for w in self.row["windows"] if w["events"]])

    @unittest.skipUnless(shutil.which("ffmpeg"),"Needs FFmpeg")
    def test_independent_tile_and_shared_audio(self):
        clip=self.root/"fixture.mkv"
        subprocess.run(["ffmpeg","-nostdin","-loglevel","error","-f","lavfi","-i",
            "testsrc2=duration=2:size=160x90:rate=50,drawbox=x=80:w=80:color=black:t=fill:enable='gte(t,0.85)'",
            "-f","lavfi","-i","sine=frequency=440:sample_rate=48000:duration=2,volume=0:enable='between(t,0.6,0.75)'",
            "-c:v","ffv1","-threads","1","-c:a","pcm_s16le",str(clip)],check=True,timeout=15)
        report=self.root/"campaign.json"
        report.write_text(json.dumps(self.report))
        self.sync.update(campaignSha256=digest(report),recordingSha256=digest(clip))
        row=audit(report,clip,self.sync)["actions"][0]
        self.assertEqual(["SILENCE"],[e["kind"] for e in row["programmeEvents"]])
        self.assertEqual(["MOVING_REGION","MOVING_REGION","REVIEW"],[w["status"] for w in row["windows"]])
        self.assertEqual(["NEAR_BLACK","POSSIBLE_FREEZE"],[e["kind"] for e in row["windows"][-1]["events"]])

    @unittest.skipUnless(os.getenv("A31_TRACE_PROCESSOR"),"Perfetto required")
    def test_texture_bound_to_shared_window_only(self):
        trace=self.root/"texture.pftrace"
        self.a["motionEvidence"]["viewportAfter"]["path"]="COMPOSED_TEXTURE_VIEW"
        layers=[dict(v,layer="SurfaceView[app.grandvisor]#1") for v in endpoints(self.a)]
        layers[1].update(layer="app.grandvisor/MainActivity#7",sharedWindow=True)
        trace.write_bytes(trace_bytes(layers))
        binding=dict(mainPid=100,clock="BOOTTIME",layers={"123:8":layers},sha256=digest(trace))
        def observe():
            timeline(self.report,[self.row],trace,Path(os.environ["A31_TRACE_PROCESSOR"]),binding)
            return self.row["compositor"]
        self.assertEqual("NO_WINDOW_GAP_DETECTED",observe()["status"])
        self.assertEqual("UNVERIFIED",self.row["compositor"]["videoLayer"])
        layers[1]["surfaceGeneration"]+=1
        self.assertEqual("UNVERIFIED",observe()["status"])

    @unittest.skipUnless(os.getenv("A31_TRACE_PROCESSOR"),"Perfetto required")
    def test_android_frame_timeline(self):
        trace=self.root/"display.pftrace"
        layers=[dict(v,layer="SurfaceView[app.grandvisor]#"+str(v["owner"])) for v in endpoints(self.a)]
        for skip,drop,expected in (((),None,"NO_LAYER_GAP_DETECTED"),(range(1600,1800,20),None,"REVIEW"),
                                   ((),1520,"REVIEW"),(range(1800,2100,20),None,"UNVERIFIED")):
            trace.write_bytes(trace_bytes(layers,skip,drop))
            binding=dict(mainPid=100,clock="BOOTTIME",layers={"123:8":layers},sha256=digest(trace))
            timeline(self.report,[self.row],trace,Path(os.environ["A31_TRACE_PROCESSOR"]),binding)
            self.assertEqual(expected,self.row["compositor"]["status"],self.row)
        with self.assertRaises(ValueError):
            timeline(self.report,[self.row],trace,Path(os.environ["A31_TRACE_PROCESSOR"]),dict(binding,sha256="bad"))
