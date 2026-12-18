import tempfile
import unittest
import zipfile
import struct
from pathlib import Path
from verify_minified_native_packaging import swappy_inventory, swappy_notices, shared_runtime_inventory, ABIS
from prepare_hud_swappy_attribution import verify_blob, blob_id, BLOBS, PREFIX, prepare, NOTICE_DATA

class HudSwappyPackagingTest(unittest.TestCase):
    def test_generated_assets_use_agp_variant_task_outputs(self):
        root = Path(__file__).resolve().parents[1]
        gradle = (root / "app/build.gradle.kts").read_text()
        self.assertIn("abstract class PrepareHudSwappyAttribution : Exec()", gradle)
        self.assertIn("@get:org.gradle.api.tasks.OutputDirectory", gradle)
        self.assertIn("abstract val generatedAssets: org.gradle.api.file.DirectoryProperty", gradle)
        self.assertIn("onVariants { variant ->", gradle)
        self.assertIn('generated/hudSwappyAssets/${variant.name}', gradle)
        self.assertIn("addGeneratedSourceDirectory(", gradle)
        self.assertIn("producer, PrepareHudSwappyAttribution::generatedAssets", gradle)
        self.assertIn("inputs.files(aar)", gradle)
        self.assertNotIn('assets.srcDir(hudSwappyAssets)', gradle)
        self.assertNotIn('android.sourceset.disallowProvider=false', (root / "gradle.properties").read_text())
        self.assertIn('if (hudSwappyProof)', gradle)

    def test_prefab_runtime_matches_upstream_for_all_proof_variants(self):
        root = Path(__file__).resolve().parents[1]
        gradle = (root / "app/build.gradle.kts").read_text()
        cmake = (root / "app/src/main/cpp/hud/CMakeLists.txt").read_text()
        workflow = (root / ".github/workflows/android-debug-apk.yml").read_text()
        self.assertIn('-DANDROID_STL=c++_shared', gradle)
        self.assertNotIn('-DANDROID_STL=c++_static', gradle)
        self.assertIn('ANDROID_STL STREQUAL "c++_shared"', cmake)
        self.assertIn('games-frame-pacing::swappy_static', cmake)
        self.assertIn('target_compile_options(pitwall_hud_swappy PRIVATE -O2 -g0)', cmake)
        self.assertIn('target_compile_definitions(pitwall_hud_swappy PRIVATE NDEBUG)', cmake)
        self.assertIn(':app:externalNativeBuildDebug :app:stripDebugDebugSymbols', workflow)
        self.assertNotIn(':app:externalNativeBuildBenchmark', workflow)
        self.assertIn('PITWALL_HUD_SWAPPY_JNI_DIR', gradle)
        self.assertIn('sourceSets.getByName("main").jniLibs.srcDir(hudSwappyJniDir)', gradle)
        self.assertIn('keepDebugSymbols += setOf("**/libpitwall_hud_swappy.so", "**/libc++_shared.so")', gradle)
        self.assertIn('if (hudSwappyProof && hudSwappyJniDir == null) prefab = true', gradle)
        self.assertLess(workflow.index('Stage identical Swappy JNI inputs for both proof APKs'), workflow.index('- name: Assemble debug APK'))
        self.assertIn('stage_hud_swappy_jni.py verify', workflow)
        self.assertIn('if [[ "${PITWALL_ENABLE_HUD_SWAPPY:-0}" == "1" ]]; then', workflow)

    def test_shared_runtime_four_abis_and_missing_or_wrong_architecture(self):
        machines = {"arm64-v8a":183, "armeabi-v7a":40, "x86":3, "x86_64":62}
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "runtime.apk"
            for mode in ("good", "missing", "wrong"):
                with zipfile.ZipFile(path, "w") as apk:
                    for abi in ABIS:
                        if mode == "missing" and abi == "x86":
                            continue
                        data = bytearray(64)
                        data[:7] = b"\x7fELF" + bytes((2 if abi in ("arm64-v8a", "x86_64") else 1, 1, 1))
                        struct.pack_into("<HH", data, 16, 3, 3 if mode == "wrong" and abi == "arm64-v8a" else machines[abi])
                        apk.writestr(f"lib/{abi}/libc++_shared.so", data)
                if mode == "good":
                    self.assertEqual(set(shared_runtime_inventory(path)), set(ABIS))
                else:
                    with self.assertRaises(ValueError):
                        shared_runtime_inventory(path)

    def test_four_abis_and_wrong_architecture(self):
        machines={"arm64-v8a":183,"armeabi-v7a":40,"x86":3,"x86_64":62}
        symbols=b"\0".join(b"Java_app_grandvisor_HudSwappy_native"+s for s in (b"Open",b"Swap",b"Close"))+b"\0"
        with tempfile.TemporaryDirectory() as root:
            path=Path(root)/"proof.apk"
            for wrong in (False,True):
                with zipfile.ZipFile(path,"w") as apk:
                    for abi in ABIS:
                        data=bytearray(64)
                        data[:4]=b"\x7fELF";data[4]=2 if abi in ("arm64-v8a","x86_64") else 1;data[5]=1;data[6]=1
                        struct.pack_into("<H",data,16,3)
                        struct.pack_into("<H",data,18,3 if wrong and abi=="arm64-v8a" else machines[abi])
                        apk.writestr(f"lib/{abi}/libpitwall_hud_swappy.so",bytes(data)+symbols)
                if wrong:
                    with self.assertRaisesRegex(ValueError,"Invalid shared ELF ABI"):
                        swappy_inventory(path)
                else:
                    self.assertEqual(set(swappy_inventory(path)),set(ABIS))

    def test_offline_attribution_preparation_and_corruption_rejection(self):
        import json
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            aar = root / "pinned.aar"
            prefab = "prefab/modules/swappy_static/"
            with zipfile.ZipFile(aar, "w") as archive:
                archive.writestr("prefab/prefab.json", json.dumps({"name": "games-frame-pacing"}))
                archive.writestr(prefab + "module.json", "{}")
                for header in ("swappyGL.h", "swappyGL_extra.h"):
                    archive.writestr(prefab + "include/swappy/" + header, "")
                for abi in ABIS:
                    directory = prefab + "libs/android." + abi + "/"
                    archive.writestr(directory + "abi.json", json.dumps({"abi": abi}))
                    archive.writestr(directory + "libswappy.a", b"!<arch>\n")
            with patch("urllib.request.urlopen", side_effect=AssertionError("network forbidden")):
                prepare(aar, root / "assets")
            for name in BLOBS:
                verify_blob(name, (root / "assets" / (PREFIX + name + ".txt")).read_bytes())
            import base64
            import zlib
            with patch.dict(NOTICE_DATA, {"LICENSE": base64.b64encode(zlib.compress(b"tampered"))}):
                with self.assertRaisesRegex(ValueError, "digest mismatch"):
                    prepare(aar, root / "corrupt")
            with self.assertRaises(zipfile.BadZipFile):
                prepare(root / "assets" / (PREFIX + "LICENSE.txt"), root / "invalid")

    def test_exact_upstream_notice_is_required(self):
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as root:
            path=Path(root)/"notice.apk"
            fixture={name: ("fixture "+name).encode() for name in BLOBS}
            with patch.dict(BLOBS, {name:blob_id(data) for name,data in fixture.items()}, clear=True):
                with zipfile.ZipFile(path,"w") as apk:
                    for name,data in fixture.items():
                        apk.writestr("assets/"+PREFIX+name+".txt",data)
                    apk.writestr("assets/"+PREFIX+"NOTICE.txt",b"attribution")
                self.assertEqual(swappy_notices(path),BLOBS)
                with self.assertRaisesRegex(ValueError,"digest mismatch"):
                    verify_blob("LICENSE",b"tampered")
                with zipfile.ZipFile(path,"w") as apk:
                    apk.writestr("assets/"+PREFIX+"LICENSE.txt",fixture["LICENSE"])
                with self.assertRaisesRegex(ValueError,"Missing or duplicate"):
                    swappy_notices(path)
