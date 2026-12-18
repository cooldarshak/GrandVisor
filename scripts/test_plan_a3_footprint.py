import hashlib
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile
from plan_a3_footprint import report


class A3FootprintTest(unittest.TestCase):
    def test_exact_control_and_library_deltas(self):
        with tempfile.TemporaryDirectory() as tmp:
            old, new = Path(tmp) / "old.apk", Path(tmp) / "new.apk"
            for apk, names in ((old, ["lib/a/libone.so"]), (new, ["lib/a/libtwo.so"])):
                with ZipFile(apk, "w") as z:
                    for name in ["AndroidManifest.xml", "classes.dex", *names]:
                        z.writestr(name, b"fixture")
            identity = {"build": 1175, "runId": 48545385681, "source": "a" * 40,
                        "apkSha256": hashlib.sha256(old.read_bytes()).hexdigest(), "apkBytes": old.stat().st_size}
            result = report(old, new, identity, "b" * 40)
            self.assertEqual({"added": ["libtwo.so"], "removed": ["libone.so"]}, result["nativeLibraryDelta"]["a"])
            self.assertEqual("PENDING", result["physicalAcceptance"])
            self.assertEqual(new.stat().st_size - old.stat().st_size, result["delta"]["apk_bytes_delta"])
            with self.assertRaises(ValueError):
                report(new, old, identity, "b" * 40)
            with self.assertRaises(ValueError):
                report(old, new, {**identity, "build": 1174}, "b" * 40)
            with self.assertRaises(ValueError):
                report(old, new, identity, "unknown")
