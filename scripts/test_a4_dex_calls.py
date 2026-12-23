import unittest
from pathlib import Path
from a4_dex_calls import PROBE_ONLY, audit, debug_symbols


class CompiledCalls(unittest.TestCase):
    def test_declaration_and_invocations_have_separate_owners(self):
        native = "Java_app_grandvisor_NativeSessionShadow_nativeCommand"
        lines = """  Class descriptor  : 'Lapp/grandvisor/NativeSessionShadow;'
      name          : 'nativeCommand'
      access        : 0x0109 (PUBLIC STATIC NATIVE)
  Class descriptor  : 'Lapp/grandvisor/Coordinator;'
      name          : 'accept'
05183a: 7716 ac00 0600  |0045: invoke-static/range {v6, v7}, Lapp/grandvisor/NativeSessionShadow;.nativeCommand:(II)I // method@0001
05183b: 7716 ac00 0600  |0046: invoke-static {}, Lapp/grandvisor/NativeSessionShadow;.nativeCommand:()I // method@0001
""".splitlines()
        proof = audit(lines,{native})
        self.assertEqual(proof["sites"],{native:{"app/grandvisor/Coordinator.accept":2}})
        self.assertFalse(proof["unused"])
        self.assertEqual("UNVERIFIED",proof["runtime"])
        self.assertEqual(audit(lines[:3],{native})["unused"],[native])
        self.assertEqual(audit(lines*2,{native})["duplicated"],[native])
        self.assertEqual(audit(lines[3:],{native})["missing"],[native])

    def test_retired_scalar_in_an_unexpected_adapter(self):
        proof = audit(["  Class descriptor  : 'Lapp/grandvisor/Card;'",
                       "      name          : 'nativeWidth'",
                       "      access        : 0x0109 (PUBLIC STATIC NATIVE)"],set())
        self.assertEqual(proof["retiredScalar"],["Java_app_grandvisor_Card_nativeWidth"])
        self.assertEqual(proof["unexpected"],proof["retiredScalar"])

    def test_single_plane_is_a_probe_but_production_batch_requires_a_compiled_caller(self):
        prefix = "Java_app_grandvisor_tiled_NativeAvcSequence_"
        self.assertIn(prefix + "copyPlane", PROBE_ONLY)
        self.assertNotIn(prefix + "copyI420", PROBE_ONLY)

    def test_progressive_ownership(self):
        root = Path(__file__).resolve().parents[1]
        symbols = debug_symbols(root/"app/src")
        adapter = "Java_app_grandvisor_tiled_NativeProgressiveDownload_finish"
        self.assertNotIn(adapter, symbols)
        self.assertIn(adapter+"Owned", symbols)
        bridge = (root/"native/architecture-g/src/jni_bridge.rs").read_text()
        self.assertIn("fn "+adapter+"Owned(", bridge)
        self.assertNotIn("fn "+adapter+"(", bridge)
