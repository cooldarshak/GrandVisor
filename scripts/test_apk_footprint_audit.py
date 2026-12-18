import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
from apk_footprint_audit import audit, compare

class ApkFootprintAuditTest(unittest.TestCase):
    def test_real_zip_sizes_and_abi_deltas(self):
        with tempfile.TemporaryDirectory() as tmp:
            def fixture(name, abi, dex):
                path = Path(tmp) / name
                with ZipFile(path, "w", compression=ZIP_DEFLATED) as apk:
                    apk.writestr("AndroidManifest.xml", "manifest")
                    apk.writestr("classes.dex", dex)
                    apk.writestr("lib/" + abi + "/libpitwall.so", bytes(range(128)))
                    apk.writestr("assets/receiver.js", "receiver")
                return path
            old_path = fixture("old.apk", "arm64-v8a", b"dex")
            new_path = fixture("new.apk", "armeabi-v7a", b"dex-new")
            old, new = audit(old_path), audit(new_path)
            self.assertEqual(old["apk_bytes"], old_path.stat().st_size)
            self.assertEqual(old["native_abis"]["arm64-v8a"]["libraries"], ["libpitwall.so"])
            self.assertEqual(old["categories"]["dex"]["raw_bytes"], 3)
            self.assertEqual(sum(x["compressed_bytes"] for x in old["categories"].values()) +
                             old["zip_headers_signatures_alignment_bytes"], old["apk_bytes"])
            delta = compare(new, old)
            self.assertEqual(delta["apk_bytes_delta"], new_path.stat().st_size - old_path.stat().st_size)
            self.assertEqual(delta["added_abis"], ["armeabi-v7a"])
            self.assertEqual(delta["removed_abis"], ["arm64-v8a"])
            self.assertNotEqual(old["sha256"], new["sha256"])

    def test_reject_zip_without_manifest_and_dex(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "invalid.apk"
            with ZipFile(path, "w") as apk:
                apk.writestr("not-an-apk", "x")
            with self.assertRaises(ValueError):
                audit(path)

if __name__ == "__main__":
    unittest.main()
