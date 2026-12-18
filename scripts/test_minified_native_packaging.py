import tempfile
import struct
import unittest
import zipfile
from pathlib import Path
from verify_minified_native_packaging import ABIS, compare

class MinifiedNativePackagingTest(unittest.TestCase):
    def apk(self, path, abis=ABIS, suffix=b""):
        with zipfile.ZipFile(path, "w") as archive:
            for abi in abis:
                header = bytearray(64)
                header[:7] = b"\x7fELF" + bytes((2 if abi in ("arm64-v8a", "x86_64") else 1, 1, 1))
                struct.pack_into("<HH", header, 16, 3, {"arm64-v8a":183,"armeabi-v7a":40,"x86":3,"x86_64":62}[abi])
                archive.writestr(f"lib/{abi}/libpitwall_g0.so", header + abi.encode() + suffix)

    def test_a2_shadow_abi_requires_all_three_symbols(self):
        from verify_minified_native_packaging import required_jni_symbols
        symbols=required_jni_symbols()
        self.assertTrue({f"Java_app_grandvisor_NativeSessionShadow_{m}" for m in ("nativeOpen","nativeCommand","nativeClose")} <= symbols)

    def test_transport_player_and_progressive_exports_are_mandatory(self):
        from verify_minified_native_packaging import required_jni_symbols
        symbols = required_jni_symbols()
        self.assertTrue({"Java_app_grandvisor_NativePlanRHttp_read",
                         "Java_app_grandvisor_tiled_NativeProgressiveDownload_finishOwned",
                         "Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeRapidSeek",
                         "Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeProgrammeSeek"} <= symbols)

    def test_load_program_headers_for_phone_and_tv(self):
        from verify_minified_native_packaging import verify_load_segments
        for abi in ABIS:
            is64 = abi in ("arm64-v8a", "x86_64")
            data = bytearray(128)
            struct.pack_into("<Q" if is64 else "<I",data,32 if is64 else 28,64)
            struct.pack_into("<HH",data,54 if is64 else 42,56 if is64 else 32,1)
            struct.pack_into("<I",data,64,1)
            def align(size):
                struct.pack_into("<Q" if is64 else "<I",data,64+(48 if is64 else 28),size)
            align(16384 if is64 else 4096)
            verify_load_segments(data, abi)
            with self.assertRaises(ValueError):
                verify_load_segments(data[:70], abi)
            align(4096 if is64 else 1024)
            with self.assertRaises(ValueError):
                verify_load_segments(data, abi)
            align(20000)
            with self.assertRaises(ValueError):
                verify_load_segments(data, abi)

    def test_complete_matching_package_and_negative_coverage(self):
        with tempfile.TemporaryDirectory() as tmp:
            a, b = Path(tmp) / "debug.apk", Path(tmp) / "benchmark.apk"
            self.apk(a)
            self.apk(b)
            self.assertEqual(compare(a, b)["runtimeJni"], "NOT_TESTED")
            self.apk(b, ABIS[:-1])
            with self.assertRaises(ValueError):
                compare(a, b)
            self.apk(b, suffix=b"changed")
            with self.assertRaises(ValueError):
                compare(a, b)

if __name__ == "__main__":
    unittest.main()
