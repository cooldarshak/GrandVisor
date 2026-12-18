import copy
import unittest

import plan_i as p
import rust_feed_benchmark as rust


def missing():
    rows=[]
    for profile,feeds,variants in [
        ("phone31",1,("native","engine")),
        ("phone31",4,("hybrid_compose_native","hybrid_native_compose")),
        ("tv31-lowram",1,("native",)),
        ("tv31-lowram",4,("native","engine"))]:
        for variant in variants:
            rows.append(dict(workload=[profile,"sd576",50,feeds,"BOTH"],variant=variant,endurance=[]))
    return dict(candidates=rows)


class PlanITest(unittest.TestCase):
    def test_legacy_inventory_unchanged(self):
        jobs=rust.matrix("focused")["include"]
        self.assertEqual(len(jobs),210)
        self.assertEqual(sum(len(rust.cases(j)) for j in jobs),562)

    def test_full_inventory(self):
        rows=p.full_inventory(dict(results=[]))
        self.assertEqual(len(rows),5488)
        self.assertEqual(len(p.REQUIREMENTS),28)
        self.assertTrue(all(r["new_hud_metrics"]=="REQUIRED" for r in rows))

    def test_priority_exact_coverage(self):
        jobs=p.select("priority-tv",dict(results=[]),missing())
        self.assertEqual(len(jobs),53)
        self.assertEqual(sum(len(rust.cases(j)) for j in jobs),240)
        self.assertEqual(sum(rust.phase_ms(j,c)*2//1000 for j in jobs for c in rust.cases(j)),366*60)
        screen=[j for j in jobs if j["kind"]=="screen"]
        for f in (25,50):
            for scope in rust.SCOPES:
                expected={v for v,s in rust.VARIANTS.items() if scope in s["scopes"]}
                observed={c["variant"] for j in screen if j["fps"]==f and j["scope"]==scope for c in rust.cases(j)}
                self.assertEqual(observed,expected)
        self.assertTrue(all(j["profile_id"]=="tv31-lowram" and j["feeds"]==1 for j in screen))

    def test_endurance_no_elimination(self):
        jobs=p.missing_endurance(missing())
        self.assertEqual(len(jobs),7)
        for j in jobs:
            cases=rust.cases(j)
            self.assertEqual(len(cases),2)
            self.assertEqual({c["variant"] for c in cases},{j["selected_variant"],j["control_variant"]})
            self.assertTrue(all(rust.phase_ms(j,c)==300000 for c in cases))

    def test_priority_phone(self):
        jobs=p.select("priority-phone",dict(results=[]),missing())
        self.assertEqual(len(jobs),46)
        self.assertEqual(sum(len(rust.cases(j)) for j in jobs),226)
        self.assertTrue(all(j["profile_id"]=="phone31" for j in jobs))

    def test_fail_closed_overrides(self):
        j=p.screen_jobs("tv31-lowram","sd576",50,1,"BOTH")[0]
        for names in (["compose","compose"],["compose","bogus"],["compose","compose_edge"],["native"]):
            bad=dict(j,plan_i_variants=names,control_variant=names[0])
            with self.assertRaises((ValueError,AssertionError)):
                rust.cases(bad)
        with self.assertRaises((ValueError,AssertionError)):
            rust.cases(dict(j,tier="focused"))

    def test_selection_identity(self):
        jobs=p.missing_endurance(missing())
        plan=dict(source=p.SOURCE,bundle=p.BUNDLE,apks=p.APKS,tooling="abc",phase="missing-endurance",
                  planned_shards=7,planned_cases=14,jobs=jobs)
        p.verify_selection(plan,"abc")
        for field,value in (("bundle","bad"),("planned_cases",13),("tooling","other"),("phase","invalid")):
            with self.assertRaises((ValueError,AssertionError)):
                p.verify_selection(dict(plan,**{field:value}),"abc")


if __name__=="__main__":
    unittest.main()
