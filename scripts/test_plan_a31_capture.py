import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from plan_a31_capture import Android, collect, inspect, planned, seal


class Fixture:
    def __init__(self, apk):
        self.info = dict(physicalDeviceTag="device",bootEpochTag="boot", apkSha256=apk,
                         mainPid=123,processStartTicks=10)
        self.change = {}
        self.data = b"private fixture"

    def identity(self):
        return dict(self.info)

    def stream(self, target):
        target.write(self.data)
        self.info.update(self.change)


class Capture(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.plan = seal(dict(appSourceSha="a"*40,apkSha256="b"*64),
                        dict(appSourceSha="c"*40,apkSha256="d"*64),123,3)
        cls.slot = planned(cls.plan,0)

    def setUp(self):
        self.directory = TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.out = Path(self.directory.name)/"private"
        self.device = Fixture(self.slot["apkSha256"])
        self.arm = dict(self.slot,physicalDeviceTag="device",bootEpochTag="boot",
                        startMonotonicNs=75_000_000_000,endMonotonicNs=195_000_000_000)

    def test_device_snapshot_hides_serial_and_raw_boot_id_and_binds_process_lifetime(self):
        device=Android("adb","sensitive-serial")
        path="/data/app/~~abc_123==/app.grandvisor-92==/base.apk"
        boot="e56daa84-bbf0-45f5-ac3c-c5f711711111"
        stat="123 (app name) S "+"0 "*18+"6330 32"
        with patch.object(device,"read",side_effect=["package:"+path,"a"*64+"  "+path,boot,"123",stat]):
            info=device.identity()
        self.assertNotIn(boot,json.dumps(info))
        self.assertNotIn("sensitive-serial",json.dumps(info))
        self.assertEqual(6330,info["processStartTicks"])
        with patch.object(device,"read",return_value="package:"+path+"\npackage:split.apk"):
            with self.assertRaises(ValueError):
                device.identity()

    def test_completion_no_overwrite_or_promotion(self):
        row = collect(self.device,self.plan,0,self.out)
        self.assertEqual("CAPTURED_UNREVIEWED",row["outcome"])
        self.assertEqual("PENDING",row["physicalAcceptance"])
        self.assertEqual(0,self.out.stat().st_mode & 0o077)
        with self.assertRaises(FileExistsError):
            collect(self.device,self.plan,0,self.out)
        for arm in (dict(self.arm,bootEpochTag="another"),dict(self.arm,endMonotonicNs=80_000_000_000)):
            with self.assertRaises(ValueError):
                inspect(self.out,arm,"not-used",self.plan)
        (self.out/"scheduler.perfetto-trace").write_bytes(b"substituted")
        with self.assertRaisesRegex(ValueError,"Trace"):
            inspect(self.out,self.arm,"not-used",self.plan)

    def test_changed_campaign_wrong_apk_and_empty_capture(self):
        with self.assertRaises(ValueError):
            planned(dict(self.plan,seed=456),0)
        with self.assertRaises(ValueError):
            planned(self.plan,len(self.plan["schedule"])-1)
        with self.assertRaisesRegex(ValueError,"APK"):
            collect(Fixture("e"*64),self.plan,0,self.out)
        self.assertFalse((self.out/"scheduler.partial").exists())
        self.device.data=b""
        with self.assertRaisesRegex(ValueError,"Empty"):
            collect(self.device,self.plan,0,self.out.parent/"empty")

    def test_lost_process_reboot_and_pid_reuse_retain_interrupted_capture_only(self):
        for key in ("mainPid","processStartTicks","physicalDeviceTag","apkSha256","bootEpochTag"):
            output=self.out.parent/key
            self.device.change={key:"changed"}
            with self.assertRaisesRegex(ValueError,"lifetime"):
                collect(self.device,self.plan,0,output)
            self.assertTrue((output/"scheduler.partial").exists())
            self.assertFalse((output/"scheduler.perfetto-trace").exists())
            self.assertEqual("INCOMPLETE",json.loads((output/"capture.json").read_text())["outcome"])
            self.device=Fixture(self.slot["apkSha256"])

    @unittest.skipUnless(os.getenv("A31_TRACE_PROCESSOR"),"Optional local Perfetto tools")
    def test_real_trace_processor_with_synthetic_120_second_arm(self):
        from plan_a31_perfetto_probe import fixture
        self.device.data=fixture(False, scale=30_000)
        collect(self.device,self.plan,0,self.out)
        report=inspect(self.out,self.arm,os.environ["A31_TRACE_PROCESSOR"],self.plan)
        self.assertEqual({"AUDIO":30_000_000_000},report["measurement"]["sharedCpuNsByService"])
        self.assertEqual("PENDING",report["physicalAcceptance"])
