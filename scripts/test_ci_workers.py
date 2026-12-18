import tempfile
import unittest
from collections import Counter
from pathlib import Path
from unittest.mock import patch
import ci_workers as c

class WorkerTests(unittest.TestCase):
    def test_release_ownership_is_separate_from_research(self):
        rows=c.logical("g0releasesoak","parallel",True)
        self.assertEqual({(r["profile_id"],r["mode"]) for r in rows},{("phone31","route-smoke"),("tv31-lowram","route-smoke")})
        self.assertEqual(len(c.plan("g0releasesoak","parallel",True)["include"]),2)
        self.assertTrue(all(r["mode"]=="route-soak" for r in c.logical("g0soak","parallel",True)))

    def test_release_smoke_and_cadence_preserve_both_profiles(self):
        rows=c.logical("g0releaseperf","parallel",True)
        self.assertEqual({(r["profile_id"],r["mode"]) for r in rows},
            {(p,m) for p in ("phone31","tv31-lowram") for m in ("smoke25-both","smoke25-map","smoke25-tower-off","cadence50-release")})
        self.assertEqual(len(c.plan("g0releaseperf","parallel",True)["include"]),8)
        self.assertGreater(len(c.logical("g0perf","parallel",True)),len(rows))
    def test_identical_inventory(self):
        for kind in ("g0","rust"):
            for layout,proof in (("parallel",True),("parallel",False),("serial",True),("equivalence",True)):
                plan=c.plan(kind,layout,proof)["include"]
                rows=c.logical(kind,layout,proof)
                self.assertEqual(Counter(c.row_id(kind,r) for r in rows),Counter(i for w in plan for i in w["logical_ids"]))
                for w in plan:
                    self.assertTrue(all(next(r for r in rows if c.row_id(kind,r)==i)["profile_id"]==w["profile_id"] for i in w["logical_ids"]))
                    self.assertLessEqual(w["estimated_seconds"],18000)
                self.assertLessEqual(len(plan),256)

    def test_progressive_tiers(self):
        for tier,count in (("focused",562),("quick",568),("screen",3256),("exhaustive",3716)):
            rows=c.logical("rust","parallel",True,tier)
            plan=c.plan("rust",tier=tier)["include"]
            self.assertEqual(count,sum(len(c.rust.cases(j)) for j in rows))
            self.assertEqual(Counter(j["id"] for j in rows),Counter(i for w in plan for i in w["logical_ids"]))
            if tier=="quick":self.assertLessEqual(max(w["estimated_seconds"] for w in plan),1200)
            if tier=="focused":self.assertLessEqual(max(w["estimated_seconds"] for w in plan),1800)
        for layout in ("parallel","serial","equivalence"):
            critical=c.logical("g0critical",layout,True)
            soak=c.logical("g0soak",layout,True)
            rest=c.logical("g0perf",layout,True)
            self.assertEqual(Counter(r["artifact_id"] for r in c.logical("g0",layout,True)),Counter(r["artifact_id"] for r in critical+soak+rest))
            self.assertTrue(all(r["mode"] in c.CRITICAL_MODES and r["mode"]!="route-soak" for r in critical))
            self.assertTrue(all(r["mode"]=="route-soak" for r in soak))
    def test_measured_g0_plan_fits_twenty_slots(self):
        workers=c.plan("g0perf","parallel",True)["include"]
        self.assertEqual(20,len(workers))
        self.assertLess(max(w["estimated_seconds"] for w in workers),1300)
        focused=c.plan("rust",tier="focused")["include"]
        self.assertEqual(20,len(focused))
        self.assertLess(max(w["estimated_seconds"] for w in focused),1800)

    def test_flatten_keeps_evidence_and_rejects_duplicates(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp);w=root/"rust-worker-1";s=w/"rust-feed-a";s.mkdir(parents=True)
            (s/"shard.json").write_text("exact")
            c.flatten(root)
            self.assertEqual("exact",(root/"rust-feed-a/shard.json").read_text())
            s.mkdir()
            with self.assertRaisesRegex(ValueError,"duplicate"):c.flatten(root)

    def test_every_trial_retained(self):
        rows=c.logical("rust","parallel",True)
        self.assertEqual(228,len(rows))
        self.assertEqual(3716,sum(len(c.rust.cases(r)) for r in rows))
        self.assertEqual(28,sum(t["runKind"]=="endurance" for r in rows for t in c.rust.cases(r)))
        self.assertEqual(390, sum(len(c.g0.expected_trials(r["mode"])) for r in c.logical("g0","parallel",True)))

    def test_failed_shard_does_not_abort_worker(self):
        worker=next(w for w in c.plan("rust",tier="quick")["include"] if len(w["logical_ids"])>2)
        seen=[]
        def run(row,dest,*args):
            seen.append(row["id"])
            (dest/"shard.json").write_text("test")
            return len(seen)!=1
        with tempfile.TemporaryDirectory() as tmp, patch.object(c,"run_rust",side_effect=run):
            self.assertFalse(c.run("rust",worker["id"],tmp,"source","bundle","parallel",True,"quick"))
            self.assertEqual(worker["logical_ids"],seen)

    def test_transport_recovery_exhaustion_stops_unattempted_shards(self):
        worker=next(w for w in c.plan("rust",tier="quick")["include"] if len(w["logical_ids"])>2)
        with tempfile.TemporaryDirectory() as tmp,patch.object(c,"run_rust",side_effect=c.rust.EmulatorRecoveryExhausted("dead")) as run:
            self.assertFalse(c.run("rust",worker["id"],tmp,"source","bundle","parallel",True,"quick"))
            run.assert_called_once()
            progress=c.json.loads((Path(tmp)/"worker-progress.json").read_text())
            self.assertEqual(worker["logical_ids"],progress["planned"])
            self.assertEqual(1,progress["attempted"])
            self.assertEqual(worker["logical_ids"][:1],progress["failed"])

    def test_repair_keeps_failed_worker_sequence_and_phone_separate(self):
        workers=c.plan("rust",tier="repair")["include"]
        self.assertEqual(2,len(workers))
        for worker in workers:
            self.assertEqual([i for i in c.rust.REPAIR_IDS if i.startswith(worker["profile_id"])],worker["logical_ids"])

    def test_partial_history_keeps_only_complete_passed_shards(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            jobs=c.rust.matrix("focused")["include"][:3]
            ids=[j["id"] for j in jobs]
            rows=[dict(job=j,case=case,status="PASS" if index==0 else "FAIL") for index,j in enumerate(jobs[:2]) for case in c.rust.cases(j)]
            summary=root/"summary.json"
            summary.write_text(c.json.dumps(dict(source="source",research_tier="focused",results=rows)))
            inv=root/"worker-timing-inventory.json"
            inv.write_text(c.json.dumps({"worker":dict(source="source",planned=ids,attempted=2,failed=ids[1:2],shard_seconds={ids[0]:10,ids[1]:500})}))
            out=root/"history.json"
            c.partial_timing_history(root,summary,out,"focused","source")
            self.assertEqual({ids[0]:10},c.json.loads(out.read_text())["seconds"])
            with self.assertRaisesRegex(ValueError,"source/tier"):
                c.partial_timing_history(root,summary,out,"focused","wrong")
            bad=c.json.loads(inv.read_text());bad["worker"]["planned"].append(ids[0]);inv.write_text(c.json.dumps(bad))
            with self.assertRaisesRegex(ValueError,"inventory"):
                c.partial_timing_history(root,summary,out,"focused","source")

    def test_seed_is_partial_scheduling_only_and_cache_overrides(self):
        seed=c.json.loads(Path(c.__file__).with_name("ci_rust_timing_seed.json").read_text())
        expected={j["id"] for j in c.rust.matrix("focused")["include"]}
        self.assertEqual(202,len(seed["seconds"]))
        self.assertTrue(set(seed["seconds"])<=expected)
        self.assertEqual("SCHEDULING_ONLY_PARTIAL_ALLOWED",seed["qualification"])
        k=next(iter(seed["seconds"]))
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/"cache.json"
            path.write_text(c.json.dumps(dict(schema=1,tier="focused",seconds={k:123})))
            with patch.dict(c.os.environ,{"PITWALL_CI_TIMING_PATH":str(path)}):
                weights=c.historical_weights("focused")
                self.assertEqual(123,weights[k])
                self.assertEqual(set(seed["seconds"]),set(weights))
                self.assertEqual({},c.historical_weights("repair"))

    def test_weighted_profile_slots_improve_asymmetric_load(self):
        rows=[dict(profile_id=p,id=f"{p}-{i}",cost=cost) for p,cost in (("phone",10),("tv",30)) for i in range(20)]
        estimate=lambda r:r["cost"]
        counts=c.profile_worker_counts(rows,estimate,"rust")
        self.assertEqual(20,sum(counts.values()))
        self.assertGreater(counts["tv"],counts["phone"])
        actual=max(b["seconds"] for p,n in counts.items() for b in c.lpt_bins([r for r in rows if r["profile_id"]==p],n,estimate,"rust"))
        fixed=max(b["seconds"] for p in counts for b in c.lpt_bins([r for r in rows if r["profile_id"]==p],10,estimate,"rust"))
        self.assertLessEqual(actual,fixed)

if __name__=="__main__":unittest.main()
