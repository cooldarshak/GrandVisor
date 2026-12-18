import gzip
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from plan_j_archive import checked_digest, verified_trace, open_log, verify_log_archive
from plan_j_trace_export import verify
from plan_j_auto_summary import verify_saved

class ArchiveTest(unittest.TestCase):
    def test_verified_trace_and_host_analysis(self):
        with tempfile.TemporaryDirectory() as td:
            path=Path(td)/"test.pftrace.gz"
            raw=b"heap test fixture"*1000
            path.write_bytes(gzip.compress(raw))
            sha=hashlib.sha256(raw).hexdigest()
            gzsha=hashlib.sha256(path.read_bytes()).hexdigest()
            row=dict(bytes=len(raw),sha256=sha,compressedBytes=path.stat().st_size,compressedSha256=gzsha,compression="gzip")
            with verified_trace(path,row) as decoded:
                self.assertEqual(decoded.read_bytes(),raw)
            self.assertFalse(decoded.exists())
            source="a"*40
            line=f"PLAN_J_SYSTEM_TRACE mode=JAVA file={path.name} pid=123 startUptimeMs=1000 endUptimeMs=26000 producer=android.java_hprof sourceSha={source} "+" ".join(f"{k}={v}" for k,v in row.items())
            with patch("plan_j_trace_export.count_sql",return_value=1):
                self.assertIn("TARGET_TABLE_COVERAGE",verify(path,[line],source,"processor"))
            for key,val in (("bytes",len(raw)-1),("sha256","0"*64),("compressedSha256","0"*64),("compression","none")):
                with self.assertRaises(ValueError):
                    with verified_trace(path,dict(row,**{key:val})):pass
            path.write_bytes(path.read_bytes()[:-1])
            with self.assertRaises(ValueError):
                with verified_trace(path,row):pass
    def test_log_sidecar_and_legacy(self):
        with tempfile.TemporaryDirectory() as td:
            path=Path(td)/"test.log.gz"
            raw=b"hello benchmark\n"
            path.write_bytes(gzip.compress(raw))
            with path.open("rb") as stream:compressed=checked_digest(stream,1024)
            meta=dict(schema=1,compression="gzip",file=path.name,raw=dict(bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest()),compressed=compressed)
            sidecar=path.with_name(path.name+".integrity.json")
            sidecar.write_text(json.dumps(meta))
            verify_log_archive(path,meta)
            with open_log(path) as stream:self.assertEqual(stream.read(),raw.decode())
            meta["raw"]["sha256"]="a"*64
            sidecar.write_text(json.dumps(meta))
            with self.assertRaises(ValueError):open_log(path)
            plain=Path(td)/"test.log";plain.write_bytes(raw)
            with open_log(plain) as stream:self.assertEqual(stream.read(),raw.decode())
    def test_checkpoint_requires_both_hashes_for_gzip(self):
        row=dict(durationSeconds=90,actualDurationMs=90000,route="verified",traceFile="test.pftrace.gz",
                 traceSha256="a"*64,traceBytes=1024,traceCompressedBytes=100,traceCompressedSha256="b"*64)
        verify_saved(row,"NATIVE")
        for key in ("traceCompressedBytes","traceCompressedSha256"):
            invalid=dict(row);invalid.pop(key)
            with self.assertRaises(ValueError):verify_saved(invalid,"NATIVE")
