import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from plan_j_trace_export import verify
from check_pitwall_diagnostic_bundle import digest

class TraceExportTest(unittest.TestCase):
    def test_java_trace_requires_actual_coverage_and_matching_hash(self):
        with tempfile.TemporaryDirectory() as td:
            trace=Path(td)/"pitwall-java-object-graph-test.pftrace";trace.write_bytes(b"test fixture")
            sha="a"*40
            row=f"PLAN_J_SYSTEM_TRACE mode=JAVA file={trace.name} bytes={trace.stat().st_size} sha256={digest(trace)} pid=123 startUptimeMs=1000 endUptimeMs=26000 producer=android.java_hprof sourceSha={sha}"
            with self.assertRaises(ValueError):verify(trace,[row],sha)
            with patch("plan_j_trace_export.count_sql",return_value=0):
                with self.assertRaises(ValueError):verify(trace,[row],sha,"processor")
            with patch("plan_j_trace_export.count_sql",return_value=1):
                self.assertIn("TARGET_TABLE_COVERAGE",verify(trace,[row,row],sha,"processor"))
                trace.write_bytes(b"changed")
                with self.assertRaises(ValueError):verify(trace,[row],sha,"processor")
