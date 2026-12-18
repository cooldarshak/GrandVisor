"""Synthetic schema fixtures test the actual export admission path, not performance."""
import json
import tempfile
import unittest
from pathlib import Path
from plan_j_compare import read_capture
from plan_j_lifecycle import read_capture as lifecycle
import check_pitwall_diagnostic_bundle as diag

SOURCE="a"*40
APK="b"*64
CID="1-0-J1"
def bundle(root, tv=False):
    b=root/"bundle";b.mkdir()
    values={"package":"app.grandvisor","pid":"1","end_pid":"1","export_status":"0","start_epoch":"100","end_epoch":"300","mode":"memory","start_status":"UNPROFILED","stop_status":"UNPROFILED","start_uptime_ms":"0","end_uptime_ms":"200000"}
    (b/"manifest.txt").write_text("\n".join(f"{k}={v}" for k,v in values.items()))
    for phase in ("start","end"):
        (b/f"apk-{phase}.sha256").write_text(APK+"  app.apk\n")
        (b/f"meminfo-{phase}.txt").write_text("TOTAL PSS: 100000\n")
        props={"ro.build.version.sdk":"34","ro.kernel.qemu":"0","ro.product.cpu.abi":"arm64-v8a","model":"SM-S908E","fingerprint":"test-only"}
        if tv:props.update({"ro.build.version.sdk":"32","ro.product.cpu.abi":"armeabi-v7a","model":"55C655"})
        for k,v in props.items():
            (b/f"{k}-{phase}.txt").write_text(v)
def video(t):
    return dict(schema=1,captureId=CID,elapsedMs=t,pid=1,sourceSha=SOURCE,build="test-only",model="SM-S908E",fingerprint="test-only",sdk=34,abi="arm64-v8a",playing=True,cast=False,speed=1,positionMs=t,
        displayHz=60,configuredPeakHz="60",configuredMinHz="60",brightness=100,windowBrightness=-1,networkType="WIFI",
        decoderMode="SINGLE",decoderCount=1,singleScene=False,route="SINGLE_FEED_PASSTHROUGH",atlasRustRequested=True,
        feeds=[dict(contentId=10,channelId=1,requested="FHD",actualWidth=1920,actualHeight=1080,codedWidth=1920,codedHeight=1080,codedFps=50,activeDecoders=1,
            feedOwner=101,playerOwner=102,counterOwner=103,decoder="test-decoder",state=3,drmKeysLoaded=True,drmSecurityLevel="L1",softwareDrm=False,
            audible=True,geometry=[0,0,100,100],showingVideo=True,hidden=False,rendered=t//20,dropped=0,skipped=0)])
def seal(root,lines):
    p=root/"app.log";p.write_text("\n".join(lines)+"\n")
    return dict(bundle="bundle",logs=["app.log"],logSha256={"app.log":diag.digest(p)},captureId=CID,sourceSha=SOURCE,apkSha256=APK,profile="J-MOB-02",candidate="J-MOB-02",phase="SCREEN",feeds=1,scope="MAP",displayPolicy="60_FIXED",observations="PASS")
def steady():
    out=[]
    for i,t in enumerate(range(0,120001,2000)):
        out.append("PLAN_J_BATTERY_SAMPLE "+json.dumps(dict(schema=1,captureId=CID,index=i,elapsedMs=t,plugged=0,batteryStatus=3,energyNWh=200000000-round(t*100000000/120000))))
        out.append("PLAN_J_PLAYBACK "+json.dumps(video(t)))
        if t:
            out.append(f"PitwallFrames: role=player uptimeMs={t} intervalMs=2000 frames=100 slow=1 missedReports=0 planJCaptureId={CID}")
    for t in range(0,120001,1000):
        out.append(f"PLAN_J_SCENE generation=1 requested=J-MOB-02 status=ACTIVATED scope=map requestedScope=map feeds=1 speed=1.0 playing=true chrome=false requestedVector=Vector(map=RETAINED_COMPOSE) actual=map:RETAINED_COMPOSE legacyRenderer=COMPOSE captureId={CID} uptimeMs={t}")
    for t in range(0,120001,10000):
        out.append(f"GC_PROCESS_MEMORY uptimeMs={t} pssKiB=100000 processCpuMs={t//2} planJCaptureId={CID}")
    out.append("PLAN_J_BATTERY_SUMMARY "+json.dumps(dict(schema=1,captureId=CID,durationMs=120000,sampleCount=61,sealed=True,dropped=0,status="QUALIFIED_GAUGE_WINDOW",selectedSource="ENERGY_COUNTER",selectedMWh=100.0,averageMW=3000.0,startTempC=30.0,startPercent=70,maxThermalStatus=0,energyCounter=dict(value=100.0,unit="mWh",validMs=120000,reason="QUALIFIED"))))
    return out
class ExportTest(unittest.TestCase):
    def test_actual_export_admission_and_changed_log(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);bundle(root);row=seal(root,steady())
            x=read_capture(root,row)
            self.assertEqual(x["metrics"]["decoderRenderedDelta"],6000)
            self.assertEqual(x["metrics"]["windowCoverageMs"],120000)
            (root/"app.log").write_text("tampered")
            with self.assertRaisesRegex(ValueError,"raw app log seal"):read_capture(root,row)
    def test_unsealed_screen_cannot_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);bundle(root);lines=steady()
            lines[-1]=lines[-1].replace('"sealed": true','"sealed": false')
            row=seal(root,lines)
            with self.assertRaisesRegex(ValueError,"INCOMPLETE_WINDOW_SEAL"):read_capture(root,row)
    def test_lifecycle_pairs_same_owner_and_exact_seek(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);bundle(root)
            lines=[f"PLAN_J_LIFECYCLE_BEGIN captureId={CID} uptimeMs=0 profile=J-MOB-02 sourceSha={SOURCE} pid=1",
                "PLAN_J_PLAYBACK "+json.dumps(video(10000)),
                f"PitwallPlayback: feed=101 uptimeMs=1000 event=startup-created createdMs=900 planJCaptureId={CID}",
                f"PitwallPlayback: feed=101 uptimeMs=1500 event=startup-rendered elapsedMs=600 planJCaptureId={CID}",
                f"PitwallPlayback: feed=101 uptimeMs=8000 event=discontinuity reason=1 seek=1 toMs=20000 planJCaptureId={CID}",
                f"PitwallPlayback: feed=101 uptimeMs=8500 event=seek-rendered seek=1 elapsedMs=500 targetMs=20000 eventPositionMs=20010 planJCaptureId={CID}",
                f"PLAN_J_LIFECYCLE_END captureId={CID} uptimeMs=120000 sealed=true"]
            row=seal(root,lines);row["action"]="BOTH"
            self.assertEqual(lifecycle(root,row)["status"],"QUALIFIED_DECODER_ACTIONS")
            lines[-2]=lines[-2].replace("eventPositionMs=20010","eventPositionMs=9000")
            row=seal(root,lines);row["action"]="BOTH"
            self.assertIn("SEEK_TARGET_MISMATCH",lifecycle(root,row)["issues"])
    def test_tv_lifecycle_uses_role_specific_shell_and_playback_identity(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);bundle(root,tv=True)
            lines=[f"PLAN_J_LIFECYCLE_BEGIN captureId={CID} uptimeMs=0 profile=J-TV-03 sourceSha={SOURCE} pid=1",
                   "PLAN_J_PLAYBACK "+json.dumps(dict(video(10000),model="55C655",sdk=32,abi="armeabi-v7a")),
                   f"PitwallPlayback: feed=101 uptimeMs=1000 event=startup-created createdMs=900 planJCaptureId={CID}",
                   f"PitwallPlayback: feed=101 uptimeMs=1500 event=startup-rendered elapsedMs=600 planJCaptureId={CID}",
                   f"PLAN_J_LIFECYCLE_END captureId={CID} uptimeMs=120000 sealed=true"]
            row=seal(root,lines);row.update(deviceRole="tv",profile="J-TV-03",action="STARTUP")
            self.assertEqual(lifecycle(root,row)["deviceRole"],"tv")
            bad=seal(root,lines);bad.update(deviceRole="phone",profile="J-MOB-02",action="STARTUP")
            with self.assertRaisesRegex(ValueError,"identity"):
                lifecycle(root,bad)
