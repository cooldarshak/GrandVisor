import gzip
import hashlib
import unittest
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from plan_j_shizuku import identity_from_logs
from plan_j_compare import read_capture
from plan_j_lifecycle import read_capture as lifecycle
from test_plan_j_export_e2e import CID,APK,SOURCE,seal,steady,video

def snapshots():
    lines=[]
    for phase,t in (("START",0),("END",121000)):
        props={"model":"SM-S908E","fingerprint":"test-only","sdk":"34","abi":"arm64-v8a","qemu":"0","apk_sha256":APK+"  /data/app/test/base.apk","meminfo":"TOTAL PSS: 100000"}
        for name,value in props.items():
            row=dict(name=name,phase=phase,captureId=CID,pid=1,elapsedMs=t,shellUid=2000,exit=0,timeout=False,truncated=False,text=value)
            lines.append("PLAN_J_SHELL_SNAPSHOT "+json.dumps(row))
    return lines

class ShizukuEvidenceTest(unittest.TestCase):
    def test_gzip_lifecycle_identity_and_actions_use_sealed_archive(self):
        lines = snapshots() + [
            f"PLAN_J_LIFECYCLE_BEGIN captureId={CID} uptimeMs=0 profile=J-MOB-02 sourceSha={SOURCE} pid=1",
            "PLAN_J_PLAYBACK " + json.dumps(video(10000)),
            f"PitwallPlayback: feed=101 uptimeMs=1000 event=startup-created createdMs=900 planJCaptureId={CID}",
            f"PitwallPlayback: feed=101 uptimeMs=1500 event=startup-rendered elapsedMs=600 planJCaptureId={CID}",
            f"PLAN_J_LIFECYCLE_END captureId={CID} uptimeMs=120000 sealed=true",
        ]
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            row = seal(root, lines)
            row.pop("bundle")
            path = root / "app.log.gz"
            data = gzip.compress((root / "app.log").read_bytes())
            path.write_bytes(data)
            row.update(action="STARTUP", logs=[path.name],
                       logSha256={path.name: hashlib.sha256(data).hexdigest()})
            self.assertEqual(lifecycle(root, row)["status"], "QUALIFIED_DECODER_ACTIONS")
            path.write_bytes(data[:-1])
            with self.assertRaisesRegex(ValueError, "log seal"):
                lifecycle(root, row)

    def test_exact_shell_identity_without_manual_bundle(self):
        rows=snapshots()
        meta,shell,apk=identity_from_logs(rows+rows,CID)
        self.assertEqual(apk,APK)
        self.assertEqual(meta["pid"],"1")
        self.assertEqual(shell["model"],"SM-S908E")
        with TemporaryDirectory() as tmp:
            root=Path(tmp);r=seal(root,steady()+rows);r.pop("bundle")
            self.assertEqual(read_capture(root,r)["metrics"]["decoderRenderedDelta"],6000)
    def test_missing_wrong_uid_truncated_or_changed_apk_fails_closed(self):
        rows=snapshots()
        for bad in (rows[1:], [rows[0].replace('"shellUid": 2000','"shellUid": 0')]+rows[1:], [rows[0].replace('"truncated": false','"truncated": true')]+rows[1:], rows[:-2]+[rows[-2].replace(APK,"c"*64),rows[-1]]):
            with self.assertRaises(ValueError):identity_from_logs(bad,CID)
    def test_role_aware_phone_and_tv_identity(self):
        tv=[]
        for line in snapshots():
            row=json.loads(line.split("PLAN_J_SHELL_SNAPSHOT ",1)[1])
            if row["name"]=="model":row["text"]="55C655"
            if row["name"]=="abi":row["text"]="armeabi-v7a"
            tv.append("PLAN_J_SHELL_SNAPSHOT "+json.dumps(row))
        meta,shell,apk=identity_from_logs(tv,CID,role="tv")
        self.assertEqual(shell["model"],"55C655")
        self.assertEqual(apk,APK)
        with self.assertRaises(ValueError):identity_from_logs(tv,CID,role="phone")
        with self.assertRaises(ValueError):identity_from_logs(snapshots(),CID,role="tv")
