import struct
import unittest
from m75_native_fixture import boxes, split_mp4, positions, CASES, encoder_args, REPRESENTATIVE_TILE, REPRESENTATIVE_FPS, filler_evidence

def box(kind, content=b''):
    return struct.pack(">I4s",len(content)+8,kind)+content

class NativeFixtureTests(unittest.TestCase):
    def test_reference_compilation_includes_rap_and_strict_native_contract(self):
        from m75_jvm_reference import SOURCES
        from pathlib import Path
        self.assertIn("PlanSRapEvidence", SOURCES)
        shim = (Path(__file__).parent / "M75HostUnreachableNativeShim.kt").read_text()
        self.assertIn('val requireNativeOutput: Boolean get() = error(', shim)
        self.assertIn('val direct: Boolean get() = error(', shim)

    def test_split_independent_gops(self):
        init = box(b'ftyp')+box(b'moov',b'cfg')
        a = box(b'moof',b'a')+box(b'mdat',b'1')
        b = box(b'moof',b'b')+box(b'mdat',b'2')
        self.assertEqual(split_mp4(init+a+b+box(b'mfra')),(init,[a,b]))

    def test_bad_fragments_fail_closed(self):
        init = box(b'ftyp')+box(b'moov')
        a=box(b'moof')+box(b'mdat')
        for bad in (init+a,init+a+box(b'moof'),init+a+a[:-1],init+a+box(b'free')+a,
                    box(b'moov')+a+a,init+a+box(b'mdat')+a):
            with self.assertRaises(ValueError):
                split_mp4(bad)

    def test_box_bounds(self):
        for bad in (b'123',struct.pack(">I4s",0,b'mdat'),struct.pack(">I4s",100,b'mdat'),
                    struct.pack(">I4s",1,b'mdat')):
            with self.assertRaises(ValueError):
                list(boxes(bad))

    def test_selected_rectangles_disjoint_and_in_bounds(self):
        for _,(n,c,r,mixed) in CASES.items():
            rects = positions(n,c,r,mixed)
            self.assertEqual(len(rects),n)
            for i,(x,y,w,h) in enumerate(rects):
                self.assertLessEqual(x+w,c*128)
                self.assertLessEqual(y+h,r*64)
                for a,b,u,v in rects[i+1:]:
                    self.assertTrue(x+w<=a or a+u<=x or y+h<=b or b+v<=y)
        with self.assertRaises(ValueError):
            positions(8,2,4,True)

    def test_encoder_pps_qp_aligned_without_disabling_native_checks(self):
        tiled = encoder_args("raw", "es", 256, 128, True)
        untiled = encoder_args("raw", "es", 128, 64, False)
        for args in (tiled, untiled):
            self.assertEqual(args[args.index("--qp")+1], "26")
            self.assertIn("--no-tmvp", args)
            self.assertIn("--no-wpp", args)
            self.assertIn("--no-open-gop", args)
        self.assertEqual(tiled[tiled.index("--tiles")+1], "2x2")
        self.assertNotIn("--tiles", untiled)

    def test_representative_geometry_and_rate(self):
        tile = REPRESENTATIVE_TILE
        rects = positions(8,3,4,True,tile)
        self.assertEqual(rects[0],(0,0,1920,1024))
        self.assertEqual(sum(w*h for _,_,w,h in rects),11*960*512)
        for x,y,w,h in rects:
            self.assertLessEqual(x+w,2880)
            self.assertLessEqual(y+h,2048)
        args = encoder_args("raw","es",1920,1024,True,REPRESENTATIVE_FPS)
        self.assertEqual(args[args.index("--input-fps")+1],"50")

    def test_exact_filler_evidence_rejects_missing_inconsistent_and_replayed_records(self):
        def line(index, cells=5, filler=200, unique=1000, media=1300):
            return (f"M75_FILLER case=eight_reference fragment={index} frames=12 filler_cells={cells} "
                    f"unique_vcl_bytes={unique} filler_vcl_bytes={filler} media_bytes={media} "
                    "scope=EXACT_EMITTED_LENGTH_PREFIXED_VCL")
        log = line(0)+"\n"+line(1)
        result = filler_evidence(log,"eight_reference",CASES["eight_reference"],2600)
        self.assertEqual(result["filler_vcl_bytes"],400)
        self.assertEqual(result["container_overhead_bytes"],200)
        for bad in (line(0),line(0)+"\n"+line(0),line(0)+"\n"+line(1,cells=4),
                    line(0)+"\n"+line(1,filler=0),line(0)+"\n"+line(1,media=1100),
                    log.replace("unique_vcl_bytes=1000","unique_vcl_bytes=-1"),
                    log.replace("EXACT_EMITTED_LENGTH_PREFIXED_VCL","ESTIMATED")):
            with self.assertRaises(ValueError):
                filler_evidence(bad,"eight_reference",CASES["eight_reference"],2600)
        with self.assertRaises(ValueError):
            filler_evidence(log,"eight_reference",CASES["eight_reference"],2599)
        compact = (line(0,cells=0,filler=0,media=1100)+"\n"+line(1,cells=0,filler=0,media=1100)).replace(
            "eight_reference","three_compact")
        self.assertEqual(filler_evidence(compact,"three_compact",CASES["three_compact"],2200)["filler_vcl_bytes"],0)

    def test_expected_area(self):
        self.assertEqual(3*4*128*64/(4*4*128*64),.75)
        self.assertEqual(sum(w*h for _,_,w,h in positions(8,3,4,True)),11*128*64)
        self.assertEqual(sum(w*h for _,_,w,h in positions(4,2,4,True)),7*128*64)

if __name__=="__main__":
    unittest.main()
