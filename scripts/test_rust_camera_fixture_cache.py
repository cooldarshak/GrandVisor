"""Camera generator CLI lifecycle regression (external codec calls mocked)."""
import contextlib
import hashlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec=importlib.util.spec_from_file_location("camera_fixture",Path(__file__).resolve().parents[1]/"tools/generate_rust_feed_benchmark.py")
fixture=importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)

def verify(path,width,height,fps):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def generate(root,q,w,h,fps,i):
    path=root/"rust-feed"/q/str(fps)/f"feed-{i}.mp4"
    path.parent.mkdir(parents=True,exist_ok=True)
    path.write_bytes(f"{q}:{w}:{h}:{fps}:{i}".encode())
    return dict(asset=str(path.relative_to(root)),quality=q,width=w,height=h,fps=fps,camera=i,seconds=fixture.SECONDS,
                sha256=verify(path,w,h,fps),bytes=path.stat().st_size)

class CameraCacheTests(unittest.TestCase):
    def invoke(self,root,*args):
        with contextlib.redirect_stdout(io.StringIO()) as out,patch.object(fixture,"verify",side_effect=verify),patch.object(fixture,"generate",side_effect=generate) as encoder:
            fixture.main([str(root),*args])
            return [json.loads(l) for l in out.getvalue().splitlines()],encoder.call_count

    def test_fresh_extend_verify_and_repair(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); path=root/"rust-feed/manifest.json"
            logs,calls=self.invoke(root,"--jobs","4","--extend")
            self.assertEqual(40,calls)
            self.assertEqual(dict(reused=0,generated=40),logs[0])
            full=json.loads(path.read_text())
            self.assertEqual(40,len(full["sources"]))
            # Real prior inventory contains 28 assets, not all 40.
            old=[r for r in full["sources"] if r["quality"]=="sd576" or r["fps"]==50]
            self.assertEqual(28,len(old))
            path.write_text(json.dumps(dict(full,sources=old)))
            logs,calls=self.invoke(root,"--extend")
            self.assertEqual(12,calls)
            self.assertEqual(dict(reused=28,generated=12),logs[0])
            self.assertEqual(full,json.loads(path.read_text()))
            logs,calls=self.invoke(root,"--verify-only")
            self.assertEqual(0,calls)
            self.assertTrue(logs[0]["cache_revalidated"])
            logs,calls=self.invoke(root,"--extend")
            self.assertEqual(0,calls)
            self.assertEqual(dict(reused=40,generated=0),logs[0])
            (root/full["sources"][0]["asset"]).write_bytes(b"corrupt")
            logs,calls=self.invoke(root,"--extend")
            self.assertEqual(1,calls)
            self.assertEqual(full,json.loads(path.read_text()))
            self.assertFalse(list(path.parent.glob(".manifest-*")))

    def test_duplicate_slot_and_identical_source_repaired(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);self.invoke(root,"--extend")
            path=root/"rust-feed/manifest.json";full=json.loads(path.read_text())
            rows=full["sources"];a,b=rows[:2]
            (root/b["asset"]).write_bytes((root/a["asset"]).read_bytes())
            b.update(sha256=a["sha256"],bytes=a["bytes"])
            path.write_text(json.dumps(full))
            logs,calls=self.invoke(root,"--extend")
            self.assertEqual(2,calls)
            full=json.loads(path.read_text());rows=full["sources"]
            path.write_text(json.dumps(dict(full,sources=rows+[rows[0]])))
            logs,calls=self.invoke(root,"--extend")
            self.assertEqual(1,calls)
            self.assertEqual(40,len(json.loads(path.read_text())["sources"]))

    def test_malformed_manifest_and_failed_generation(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);path=root/"rust-feed/manifest.json";path.parent.mkdir()
            path.write_text("[]")
            self.assertEqual(40,self.invoke(root,"--extend")[1])
            before=path.read_bytes()
            with patch.object(fixture,"generate",side_effect=RuntimeError("encoder failure")):
                with self.assertRaisesRegex(RuntimeError,"encoder failure"):fixture.main([str(root)])
            self.assertEqual(before,path.read_bytes())
