"""Production Rust-only boundary checks over all packaged Android source sets."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main/java/app/grandvisor"
TILED = MAIN / "tiled"

def compact(path):
    return re.sub(r"\s+", "", path.read_text(encoding="utf-8"))

class StrictNativeRoutesTest(unittest.TestCase):
    def test_all_packaged_sources_reference_call_sites(self):
        sources = [p for name in ("main", "debug", "benchmark")
                   for p in (ROOT / "app/src" / name).rglob("*")
                   if p.suffix in (".kt", ".java")]
        self.assertGreater(len(sources), 100)
        actual = {}
        needles = ("HevcClearCmafGridComposer.compose(", "HevcClearCmafGridComposer.prepareFeed(",
                   "HevcTizenGridComposer.composeNalSpans(", "ProtectedHevcLiveComposition.selectFeeds(")
        for n in needles:
            actual[n] = {p.name for p in sources if n in compact(p)}
        self.assertEqual(actual, {
            needles[0]: {"HevcArchiveVodSession.kt", "ClearCmafArchiveComposition.kt"},
            needles[1]: {"HevcArchiveVodSession.kt"},
            needles[2]: {"HevcClearCmafGridComposer.kt"},
            needles[3]: set(),
        })

    def test_clear_boundaries_reject_reference_work_and_publication(self):
        bridge = compact(TILED / "NativeClearArchiveBridge.kt")
        finite = compact(TILED / "HevcArchiveVodSession.kt")
        rolling = compact(TILED / "ClearCmafArchiveComposition.kt")
        for token in ('if(requireNativeOutput)returncomposeProduction(', 'check(requireNativeOutput)',
                      'check(!requireNativeOutput){"Referenceworkerisfixture-only"}',
                      'check(!requireNativeOutput){"Rust-onlybridgecannotpublishaJVMresult"}'):
            self.assertIn(token, bridge)
        self.assertIn('nativeClear.composeProduction(', finite)
        self.assertIn('check(!productionNative){"JVMreferencestitchingisnotpermittedinproduction"}', rolling)
        self.assertIn('check(!productionNative||produced.nativeEpoch!=null)', rolling)
        self.assertIn('startupContext?:nativeContext', compact(TILED / "F1ArchiveFeedCapture.kt"))

    def test_protected_native_parameter_slice_map_header_and_publication(self):
        live = compact(TILED / "ProtectedHevcLiveComposition.kt")
        for token in ('valrequireNativeOutput=nativeContext!=null',
                      'if(session.requireNativeOutput)requireNotNull(',
                      'requireNativeOutput=session.requireNativeOutput',
                      'check(!session.requireNativeOutput||(nativePlan!=null&&directNative))',
                      'requireNativeHeader=session.requireNativeOutput',
                      'check(!session.requireNativeOutput||(nativeComplete&&directNative))'):
            self.assertIn(token, live)
        self.assertIn('check(nativePlan?.requireNativeOutput!=true)', compact(TILED / "HevcSliceHeaderRewriter.kt"))
        self.assertIn('check(nativePlan?.requireNativeOutput!=true)', compact(TILED / "ProtectedHevcSampleComposer.kt"))
        header = compact(TILED / "ProtectedHevcCmafFragmentWriter.kt")
        self.assertIn('check(!requireNativeHeader||nativeMoof!=null)', header)
        self.assertIn('check(!requireNativeHeader)', header)
        self.assertIn('if(requireNativeOutput)', compact(TILED / "ProtectedHevcCmafInitSegmentWriter.kt"))

    def test_progressive_recovery_proofs_precede_range_delivery(self):
        reader = compact(TILED / "ProgressiveCmafLocalRead.kt")
        session = compact(TILED / "HevcArchiveVodSession.kt")
        for token in ('!recovering&&position==0L', 'view.matches(ordinal,proof.size,proof.digest)',
                      'saveRetry?.invoke(proofs)==true', 'if(!saved)poison()'):
            self.assertIn(token, reader)
        self.assertIn('retryProofs=localProgressiveRetries.take(number,epoch)', session)
        self.assertIn('localProgressiveRetries.clear()', session)

if __name__ == "__main__":
    unittest.main()
