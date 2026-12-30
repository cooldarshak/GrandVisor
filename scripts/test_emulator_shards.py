import unittest
import json
from tempfile import TemporaryDirectory
from pathlib import Path
from collections import Counter
from emulator_shards import matrix, expected_gates, expected_trials, shards, seal, verify, route_soak_evidence, gate

class ShardsTest(unittest.TestCase):
    def test_full_overlay_comparisons_are_prioritized_on_phone_and_tv(self):
        for proof in (False, True):
            rows = matrix("parallel", proof)["include"]
            for profile in ("phone31", "tv31-lowram"):
                modes = [row["mode"] for row in rows if row["profile_id"] == profile]
                for mode in ("full50-both", "full25-both"):
                    self.assertLess(modes.index(mode), modes.index("long50"))
                if not proof:
                    self.assertEqual(set(modes[:2]), {"full50-both", "full25-both"})

    def test_gles_instrumentation_count_matches_runner_and_source(self):
        root=Path(__file__).resolve().parents[1]
        source=(root/"app/src/androidTest/java/app/grandvisor/OverlaySpriteRendererAndroidTest.kt").read_text()
        import re
        count=len(re.findall(r"@Test\s+fun\s+",source))
        self.assertEqual(count,21)
        runner=(root/"scripts/run_rendernode_instrumentation.sh").read_text()
        self.assertIn(f"'OK ({count} tests)' \"$overlay_comparison_report\"",runner)
        self.assertIn(gate("OverlaySpriteRendererAndroidTest",count),expected_gates("integration",True))
        self.assertIn(gate("OverlaySpriteRendererAndroidTest",count),expected_gates("tls-only",True))

    def test_route_soak_requires_ten_minutes_and_two_complete_cycles(self):
        with TemporaryDirectory() as temp:
            root = Path(temp)
            report = root / "pitwall-extra-R4RouteOwnershipSoakAndroidTest.txt"
            stages = "\n".join("stage="+s+" " for s in ("baseline","active-sample","layout-panel-retired","video-surface-retired","archive-decoder-retired","cast-route-retired","settled"))
            gates = [gate("R4RouteOwnershipSoakAndroidTest",1)]
            for elapsed, cycles, valid in ((599999,2,False),(600000,1,False),(600000,2,True)):
                report.write_text(stages+f"\nR4_ROUTE_SOAK_COMPLETE cycles={cycles} elapsedMs={elapsed} peakPssKiB=1234\n")
                if valid:
                    self.assertTrue(route_soak_evidence(root,gates))
                else:
                    with self.assertRaisesRegex(ValueError,"10-minute"):
                        route_soak_evidence(root,gates)


    def test_publication_ownership_requires_one_minute_and_two_full_cycles(self):
        with TemporaryDirectory() as temp:
            root=Path(temp);report=root/"pitwall-extra-R4RouteOwnershipSoakAndroidTest.txt"
            stages="\n".join("stage="+s+" " for s in ("baseline","active-sample","layout-panel-retired","video-surface-retired","archive-decoder-retired","cast-route-retired","settled"))
            gates=expected_gates("route-smoke",True)
            for elapsed,cycles,requested,valid in ((59999,2,60000,False),(60000,1,60000,False),(60000,2,120000,False),(60000,2,60000,True)):
                report.write_text(stages+f"\nR4_ROUTE_SOAK_COMPLETE cycles={cycles} elapsedMs={elapsed} peakPssKiB=1234 requestedMs={requested}\n")
                if valid:
                    self.assertTrue(route_soak_evidence(root,gates,"route-smoke"))
                    with self.assertRaises(ValueError):route_soak_evidence(root,gates,"route-soak")
                else:
                    with self.assertRaises(ValueError):route_soak_evidence(root,gates,"route-smoke")

    def test_release_partition_retains_all_smoke_trials_and_cadence(self):
        modes=("smoke25-both","smoke25-map","smoke25-tower-off")
        self.assertEqual(Counter(expected_trials("smoke25")),Counter(t for m in modes for t in expected_trials(m)))
        self.assertEqual(Counter(expected_gates("smoke25",True)),Counter(g for m in modes for g in expected_gates(m,True)))
        self.assertEqual(expected_trials("cadence50"),expected_trials("cadence50-release"))

    def test_layouts(self):
        for layout,n in (("serial",3),("parallel",47),("equivalence",49)):
            rows=matrix(layout,True)["include"]
            self.assertEqual(len(rows),n)
            self.assertEqual(len({r["artifact_id"] for r in rows}),n)
        self.assertEqual(len(matrix("parallel",False)["include"]),43)
        self.assertFalse(any(r["mode"]=="minified" for r in matrix("parallel",False)["include"]))
        with self.assertRaises(ValueError): matrix("equivalence",False)
    def test_priority_keeps_critical_gates_early(self):
        rows=matrix('parallel',True)['include']
        self.assertEqual([r['mode'] for r in rows[:2]], ['minified','minified'])
    def test_partition(self):
        for proof in (False,True):
            self.assertEqual(Counter(expected_gates("full",proof)),
                Counter(g for s in shards(proof) for g in expected_gates(s,proof)))
        self.assertEqual(Counter(expected_trials("full")),
            Counter(t for s in shards(True) for t in expected_trials(s)))
        self.assertEqual(len(expected_trials("full")),195)
        self.assertEqual(len(set(expected_trials("full"))),195)
    def test_unknown_layout(self):
        with self.assertRaises(ValueError): matrix("invalid",True)

    def fixture(self, root, layout="equivalence", proof_mode=True):
        bundle=root/"bundle"; bundle.write_bytes(b"same signed staged archive")
        for row in matrix(layout,proof_mode)["include"]:
            profile,mode=row["profile_id"],row["mode"]
            d=root/f'g0-instrumentation-api-{row["api"]}-{row["artifact_id"]}'
            d.mkdir()
            (d/"pitwall-gate-ledger.txt").write_text("\n".join(expected_gates(mode,proof_mode))+"\n")
            (d/"pitwall-gate-timings.tsv").write_text("class\tscope\tproof\tseconds\tstatus\n"+"".join("\t".join(entry.split("|")[:3]+["1","PASS"])+"\n" for entry in expected_gates(mode,proof_mode)))
            if any("R4RouteOwnershipSoakAndroidTest|" in g for g in expected_gates(mode,proof_mode)):
                (d/"pitwall-extra-R4RouteOwnershipSoakAndroidTest.txt").write_text("\n".join("stage="+s+" " for s in ("baseline","active-sample","layout-panel-retired","video-surface-retired","archive-decoder-retired","cast-route-retired","settled"))+"\nR4_ROUTE_SOAK_COMPLETE cycles=2 elapsedMs=600000 peakPssKiB=1234\n")
            (d/"pitwall-gate-reports").mkdir()
            for entry in expected_gates(mode,proof_mode):
                name,scope,family,footer=entry.split("|")
                (d/"pitwall-gate-reports"/f"{name}-{scope or 'none'}-{family or 'none'}.txt").write_text(footer+"\n")
            (d/"pitwall-apk-identities.txt").write_text("a"*64+" debug\n"+"b"*64+" tests\n"+("c"*64+" benchmark\n" if proof_mode else ""))
            (d/"pitwall-guest-identity.txt").write_text(f'{profile}|{row["api"]}|{row["arch"]}|0-1|{2000000 if profile=="tv31-lowram" else 3000000}\n')
            if expected_trials(mode):
                lines=[]
                for proof,scope,trial in expected_trials(mode):
                    long=proof!="smoke25"
                    fps=25 if long and proof.endswith("25") else 50
                    lines.append(f'12-01 10:00:00 I PitwallOverlayTrial: proof={proof} scope={scope} trial={trial} map=TRACK fixture={f"22drivers_22rows_clear_atlas{fps}" if long else "22drivers_22rows_clear2tile"} mapBackend=COMPOSE towerBackend=COMPOSE hints=false foreground=FULL rowOffscreen=true intervalNs=15000000 frozen=false sourceFps={fps if long else 0} correlationOwned=true videoSubmitted1x=20 videoSubmitted15x=20 videoCodecCallbacks1x=20 videoCodecCallbacks15x=20 videoPhase1xMs=30000 videoPhase15xMs=30000')
                enriched=[]
                for line in lines:
                    hud=any(f"proof=atlas{n} " in line for n in (25,50))
                    coord=any(f"proof=coord{n} " in line for n in (25,50))
                    if hud or coord:
                        i=int(line.split(" trial=")[1].split()[0])
                        native=coord and i==4
                        atlas=(coord and not native) or (hud and i!=1)
                        inst=(hud or coord) and i==3
                        damage=hud and i==4
                        hints=hud and i==5
                        coordinated=coord and i in (2,3)
                        if coord:
                            backend="NATIVE" if native else "GLES"
                            line=line.replace("mapBackend=COMPOSE towerBackend=COMPOSE",f"mapBackend={backend} towerBackend={backend}")
                        if hints: line=line.replace("hints=false","hints=true")
                        boolean=lambda v: str(v).lower()
                        line+=f" atlasRequested={boolean(atlas)} overlaySwaps={0 if native else 20} atlasFrames={20 if atlas else 0} atlasFallbackFrames=0"
                        line+=f" instancingRequested={boolean(inst)} instancedFrames={20 if inst else 0}"
                        line+=f" damageRequested={boolean(damage)} damagedFrames={20 if damage else 0}"
                        line+=f" coordinatedRequested={boolean(coordinated)} coordinatedTicks={20 if coordinated else 0} sharedTicks={10 if coordinated else 0} hintedFrames={20 if hints else 0}"
                        line+=f" rawRequested={boolean(hud and i==6)} rawViews={1 if hud and i==6 else 0} swappyRequested={boolean(hud and i==7)} swappyFrames={20 if hud and i==7 else 0} fineTower={boolean((hud and i==8) or (coord and i==3))} fineFrames={20 if (hud and i==8) or (coord and i==3) else 0} incrementalUploads=0"
                    if any(f"proof=surface{n} " in line for n in (25,50)):
                        strategy=int(line.split(" trial=")[1].split()[0])-1
                        active=0 if strategy==0 else 2 if strategy==1 and "scope=BOTH " in line else 1
                        line+=f" panelStrategy={strategy} panelActive={active} panelDraws={20 if active else 0} panelArea={100 if active else 0}"
                    if any(f"proof=raw{n} " in line for n in (25,50)):
                        strategy=int(line.split(" trial=")[1].split()[0])
                        active=0 if strategy==1 else 2 if strategy==2 and "scope=BOTH " in line else 1
                        line+=f" fullRawRequested={str(strategy!=1).lower()} combinedRaw={str(strategy==3).lower()} fullRawViews={active} overlaySwaps=20"
                    if any(f"proof=full{n} " in line for n in (25,50)):
                        i=int(line.split(" trial=")[1].split()[0])-1
                        a,b=(("COMPOSE","COMPOSE"),("COMPOSE","NATIVE"),("NATIVE","COMPOSE"),("NATIVE","NATIVE"),("GLES","GLES"))[i%5]
                        line=line.replace("map=TRACK ",f"map={('TRACK','EDGE','PIT')[i//5]} ").replace("mapBackend=COMPOSE towerBackend=COMPOSE",f"mapBackend={a} towerBackend={b}")
                    enriched.append(line)
                lines=enriched
                (d/"pitwall-overlay-production-test.txt").write_text("\n".join(lines)+"\n")
            seal(d,profile,mode,proof_mode,"source",bundle)

    def test_release_parallel_has_full_inventory_and_missing_shard_is_fatal(self):
        with TemporaryDirectory() as temp:
            root=Path(temp)
            self.fixture(root,"parallel",False)
            verify(root,"parallel",False,"source")
            p=root/"g0-instrumentation-api-31-tv31-lowram-hud-combined50"/"pitwall-shard-manifest.json"
            p.unlink()
            with self.assertRaisesRegex(ValueError,"missing emulator shard"):
                verify(root,"parallel",False,"source")

    def test_complete_equivalence_and_negative_manifests(self):
        with TemporaryDirectory() as temp:
            root=Path(temp)
            self.fixture(root)
            verify(root,"equivalence",True,"source")
            p=root/"g0-instrumentation-api-31-phone31-long50"/"pitwall-shard-manifest.json"
            original=p.read_text()
            d=json.loads(original)
            for field,bad in (("source","old"),("bundle","a"*64),("profile","tv31-lowram")):
                corrupted=dict(d); corrupted[field]=bad; p.write_text(json.dumps(corrupted))
                with self.assertRaises(ValueError): verify(root,"equivalence",True,"source")
            p.write_text(original)
            gate_report=next((p.parent/"pitwall-gate-reports").glob("*.txt"))
            good=gate_report.read_text(); gate_report.write_text(good+"FAILURES!!!\n")
            with self.assertRaises(ValueError): verify(root,"equivalence",True,"source")
            gate_report.write_text(good)
            report=p.parent/"pitwall-overlay-production-test.txt"
            raw=report.read_text()
            report.write_text(raw.splitlines()[0]+"\n")
            with self.assertRaises(ValueError): verify(root,"equivalence",True,"source")
            report.write_text(raw)
            p.unlink()
            with self.assertRaises(ValueError): verify(root,"equivalence",True,"source")

    def test_repair_g0_scope_never_satisfies_full_gate(self):
        with TemporaryDirectory() as tmp:
            import shutil
            from emulator_shards import CRITICAL_MODES
            root=Path(tmp)
            self.fixture(root,"parallel",True)
            for r in matrix("parallel",True)["include"]:
                if r["mode"] not in CRITICAL_MODES:
                    shutil.rmtree(root/f'g0-instrumentation-api-{r["api"]}-{r["artifact_id"]}')
            verify(root,"parallel",True,"source","repair")
            with self.assertRaisesRegex(ValueError,"missing emulator shard"):
                verify(root,"parallel",True,"source")
            with self.assertRaisesRegex(ValueError,"non-publishable"):
                verify(root,"parallel",False,"source","repair")
            p=next(root.glob("*/pitwall-shard-manifest.json"))
            p.unlink()
            with self.assertRaisesRegex(ValueError,"missing emulator shard"):
                verify(root,"parallel",True,"source","repair")
