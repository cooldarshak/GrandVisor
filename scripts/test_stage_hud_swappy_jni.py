"""Exercise canonical native staging with real ZIP bytes and malformed inputs."""
import pathlib
import struct
import tempfile
import unittest
import zipfile
from stage_hud_swappy_jni import ABIS, EXPECTED, LIBS, SYMBOLS, stage, verify
from verify_minified_native_packaging import MACHINES

SHA = "a" * 40

class StageHudSwappyJniTest(unittest.TestCase):
    def fixture(self, root):
        for abi in ABIS:
            for lib in LIBS:
                data = bytearray(64)
                data[:7] = b"\x7fELF" + bytes((2 if abi in ("arm64-v8a", "x86_64") else 1, 1, 1))
                struct.pack_into("<HH", data, 16, 3, MACHINES[abi])
                path = root / abi / lib
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(data + b"".join(SYMBOLS) + abi.encode() + lib.encode())

    def apk(self, dest, inputs, corrupt=None):
        with zipfile.ZipFile(dest, "w") as apk:
            for key in sorted(EXPECTED):
                data = (inputs / key).read_bytes()
                apk.writestr("lib/" + key, data + (b"changed" if corrupt == key else b""))

    def test_same_bytes_and_reject_mutation_or_wrong_source(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = pathlib.Path(tmp)
            source, canonical, manifest = base/"source", base/"jni", base/"manifest.json"
            self.fixture(source)
            self.assertEqual(set(stage(source, canonical, manifest, SHA)["native"]), EXPECTED)
            a,b = base/"debug.apk",base/"benchmark.apk"
            self.apk(a,canonical)
            self.apk(b,canonical)
            self.assertTrue(verify(manifest,SHA,a,b)["exactBytes"])
            with self.assertRaises(ValueError):
                verify(manifest,"b"*40,a,b)
            self.apk(b,canonical,sorted(EXPECTED)[0])
            with self.assertRaisesRegex(ValueError,"byte mismatch"):
                verify(manifest,SHA,a,b)
            with self.assertRaisesRegex(ValueError,"Refusing to reuse"):
                stage(source,canonical,manifest,SHA)

    def test_missing_duplicate_and_wrong_abi_rejected(self):
        for mode in ("missing","duplicate","wrong"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as tmp:
                base=pathlib.Path(tmp)
                source=base/"source"
                self.fixture(source)
                key=sorted(EXPECTED)[0]
                file=source/key
                if mode=="missing":
                    file.unlink()
                elif mode=="duplicate":
                    duplicate=source/"duplicate"/key
                    duplicate.parent.mkdir(parents=True)
                    duplicate.write_bytes(file.read_bytes())
                else:
                    file.write_bytes(b"not ELF")
                with self.assertRaises(ValueError):
                    stage(source,base/"jni",base/"manifest.json",SHA)
                self.assertFalse((base/"jni").exists())

if __name__ == "__main__":
    unittest.main()
