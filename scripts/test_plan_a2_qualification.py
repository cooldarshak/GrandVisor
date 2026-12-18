import copy
import json
from pathlib import Path
import tempfile
import unittest

import plan_a2_qualification as q


class FrozenControlTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.apk = self.root/"app.apk"
        self.apk.write_bytes(b"signed fixture")
        self.report = self.root/"report.json"
        sha = q.digest(self.apk)
        self.value = dict(sourceSha="b"*40, appSourceSha="a"*40, testSourceSha="b"*40,
                          apkSha256=sha, testApkSha256="c"*64, bundleSha256="d"*64,
                          physical="PENDING", qualification=q.CONTROL_SCOPE,
                          originalAppBuild=1170, cases=11, overlapCases=11,
                          a1ComposedRelayoutDevices=["phone","tv"],
                          independentApkReuse=dict(originalSource="a"*40, testSource="b"*40,
                              originalBuild=1170, stagedApks={
                              "app/build/outputs/apk/debug/app-debug.apk":sha,
                              "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk":"c"*64}),
                          feedResults=[dict(device=device,feeds=n,fixtureSha256="e"*64,
                                            cases=1,overlapCases=1,
                                            qualification="CLEAR_ACTUAL_DECODER_NOT_PHYSICAL")
                                       for device,n in q.INVENTORY])

    def freeze(self, value=None):
        self.report.write_text(json.dumps(self.value if value is None else value))
        return q.freeze_control("48487756770",1174,self.report,self.apk)

    def test_original_app_and_new_instrumentation_stay_distinct(self):
        x=self.freeze()
        self.assertEqual(x["appSourceSha"],"a"*40)
        self.assertEqual(x["testSourceSha"],"b"*40)
        self.assertEqual(x["versionCode"],102340)
        self.assertEqual(x["physicalAcceptance"],"PENDING")
        self.assertIn("NOT_PAIRED",x["historicalPhysicalReference"]["qualification"])

    def test_bad_app_bytes_and_incomplete_or_unsupported_evidence_rejected(self):
        for key,value in (("physical","PASS"),("cases",12),("feedResults",self.value["feedResults"][:-1]),
                          ("testSourceSha","0"*40),("a1ComposedRelayoutDevices",["phone"])):
            with self.subTest(key=key),self.assertRaises(ValueError):
                self.freeze(dict(self.value,**{key:value}))
        changed=copy.deepcopy(self.value)
        changed["independentApkReuse"]["originalSource"]="f"*40
        with self.assertRaisesRegex(ValueError,"receipt mismatch"):
            self.freeze(changed)
        self.apk.write_bytes(b"other bytes")
        with self.assertRaisesRegex(ValueError,"digest differs"):
            self.freeze()
