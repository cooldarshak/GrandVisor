import unittest
from pathlib import Path
import tempfile
import plan_i_physical as p
class PhysicalTests(unittest.TestCase):
    def test_inventory_all_local_1x(self):
        rows=p.scenarios()
        self.assertEqual(36,len(rows))
        self.assertEqual(36,len({r["id"] for r in rows}))
        self.assertEqual({1},{r["speed"] for r in rows})
        self.assertEqual({1,4,8},{r["feeds"] for r in rows})
        self.assertEqual({120},{r["minimum_seconds"] for r in rows})
        self.assertTrue(all(r["software_drm"] for r in rows if r["device"]=="TCL_55C655"))
    def test_escape_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaises(ValueError):p.safe_path(Path(temp),"../other")

    def test_identity_rejects_guest_and_device_drift(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            props={"ro.build.version.sdk":"34","ro.kernel.qemu":"","ro.product.cpu.abi":"arm64-v8a","model":"SM-S908E","fingerprint":"fixture"}
            for key,value in props.items():
                for phase in ("start","end"):(root/(key+"-"+phase+".txt")).write_text(value)
            self.assertEqual("SM-S908E",p.device_identity(root)["properties"]["model"])
            (root/"model-end.txt").write_text("different")
            with self.assertRaises(ValueError):p.device_identity(root)
            (root/"model-end.txt").write_text("SM-S908E")
            for phase in ("start","end"):(root/("ro.kernel.qemu-"+phase+".txt")).write_text("1")
            with self.assertRaises(ValueError):p.device_identity(root)

    def test_additional_clear_and_cast_inventory(self):
        rows=p.scenarios()+p.additional_scenarios()
        self.assertEqual(72,len(rows))
        self.assertEqual(72,len({r["id"] for r in rows}))
        self.assertEqual(12,sum(r["feeds"]==0 for r in rows))
        self.assertEqual(24,sum(r["delivery"]!="LOCAL" for r in rows))
