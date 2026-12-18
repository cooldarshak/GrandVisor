import collections
import unittest
import plan_i_campaign as campaign
import rust_feed_benchmark as rust

class CampaignTest(unittest.TestCase):
    def test_complete_inventory(self):
        jobs=campaign.inventory()
        self.assertEqual(len(jobs),len({j["id"] for j in jobs}))
        self.assertEqual({0,1,4,8},{j["feeds"] for j in jobs})
        self.assertEqual(7794,sum(len(rust.cases(j)) for j in jobs))
        self.assertTrue(all(x[3] in campaign.VIDEO_FEEDS for x in campaign.HISTORICAL))
        self.assertEqual(44,len(rust.VARIANTS))
        self.assertEqual(122,len(rust.ALL_VARIANTS))
        for stage in campaign.STAGES:
            rows=[j for j in jobs if campaign.stage(j)==stage]
            matrix=campaign.chunks(rows)["include"]
            self.assertLessEqual(len(matrix),256)
            self.assertEqual(collections.Counter(j["id"] for j in rows),
                collections.Counter(k for w in matrix for k in w["jobs"]))
        for j in jobs:
            cs=rust.cases(j)
            if j["kind"]=="repeat":
                self.assertEqual(12,len(cs))
                for n in range(1,7):
                    self.assertEqual([j["control_variant"],j["selected_variant"]][::(-1 if n%2==0 else 1)],
                                     [c["variant"] for c in cs if c["block"]==n])
            elif j["kind"]=="endurance":
                self.assertEqual(2,len(cs))
                self.assertTrue(all(rust.phase_ms(j,c)==120000 and rust.stress_seeks(j,c)==20 for c in cs))
        for profile in rust.PROOF_PROFILES:
            self.assertEqual(set(rust.ALL_VARIANTS),{c["variant"] for j in jobs
                if j["profile_id"]==profile and j["kind"]=="screen" for c in rust.cases(j)})
        self.assertEqual(26,len(campaign.HISTORICAL))
    def test_trace_fail_closed(self):
        with self.assertRaises(ValueError):campaign.trace_metrics([],"MAP")
        lines=["PLAN_I_END phase=1x owners=0 elapsedNs=1 physicalPresent=UNAVAILABLE",
               "PLAN_I_END phase=15x owners=0 elapsedNs=1 physicalPresent=UNAVAILABLE"]
        self.assertEqual("UNAVAILABLE",campaign.trace_metrics(lines,"OFF")["physical_display"])
        with self.assertRaises(ValueError):campaign.trace_metrics(lines,"MAP")

    def test_warm_sessions_cover_every_video_screen_without_double_count(self):
        import plan_i_continuous as c
        jobs=campaign.inventory()
        logical=actual=sessions=0
        for phase in campaign.STAGES:
            rows=[j for j in jobs if campaign.stage(j)==phase]
            matrix=campaign.chunks(rows)["include"]
            lookup={j["id"]:j for j in rows}
            plans=c.sessions(rows)
            self.assertEqual(collections.Counter(j["id"] for j in rows if c.eligible(j)),
                collections.Counter(k for p in plans for k in p["jobs"]))
            for p in plans:
                self.assertEqual(1,sum(set(p["jobs"])<=set(w["jobs"]) for w in matrix))
                self.assertEqual(set(map(tuple,p["windows"])),
                    {c.state(lookup[k],case) for k in p["jobs"] for case in rust.cases(lookup[k])})
                self.assertLessEqual(len(p["windows"]),c.MAX_WINDOWS)
                self.assertEqual(len(p["windows"]),len(set(map(tuple,p["windows"]))))
                self.assertEqual({tuple(p["source"])},{c.source_key(lookup[k]) for k in p["jobs"]})
                logical+=sum(len(rust.cases(lookup[k])) for k in p["jobs"])
                actual+=len(p["windows"]);sessions+=1
        self.assertEqual((4620,4378,242),(logical,actual,sessions))

    def test_pilot_runs_all_three_feed_counts_and_four_scopes_in_one_worker(self):
        import plan_i_continuous as c
        jobs=campaign.inventory("campaign-pilot")
        self.assertEqual(108,sum(len(rust.cases(j)) for j in jobs))
        lookup={j["id"]:j for j in jobs}
        workers=campaign.chunks(jobs)["include"]
        self.assertEqual(6,len(workers))
        for w in workers:
            rows=[lookup[k] for k in w["jobs"]]
            self.assertEqual({1,4,8},{j["feeds"] for j in rows if j["feeds"]})
            self.assertEqual(1,len({j["fps"] for j in rows}))
            if all(j["kind"]=="endurance" for j in rows):
                self.assertEqual(3,len(rows))
                self.assertTrue(all(rust.phase_ms(j,case)==120000 for j in rows for case in rust.cases(j)))
                continue
            sessions=c.sessions(rows)
            self.assertEqual(3,len(sessions))
            for p in sessions:
                self.assertEqual({"OFF","MAP","TOWER","BOTH"},{w[0] for w in p["windows"]})
                self.assertEqual(7,len(p["windows"]))


    def test_short_protocol_does_not_change_legacy_duration(self):
        for j in campaign.inventory():
            self.assertEqual("short-v1",j["protocol"])
            self.assertEqual(("1x",),rust.speeds(j))
            for case in rust.cases(j):
                duration=120000 if j["kind"]=="endurance" else 10000
                self.assertEqual(duration,rust.phase_ms(j,case))
                old=dict(j);old.pop("protocol")
                self.assertEqual(300000 if j["kind"]=="endurance" else 30000,rust.phase_ms(old,case))
                self.assertEqual(("1x","15x"),rust.speeds(old))


    def test_one_speed_hud_rejects_legacy_or_extra_phase(self):
        a="PLAN_I_END phase=1x owners=0 elapsedNs=1 physicalPresent=UNAVAILABLE"
        b="PLAN_I_END phase=15x owners=0 elapsedNs=1 physicalPresent=UNAVAILABLE"
        self.assertEqual({"1x"},set(campaign.trace_metrics([a],"OFF",("1x",))["phases"]))
        with self.assertRaises(ValueError):campaign.trace_metrics([a,b],"OFF",("1x",))

    def test_additional_oracle_fail_closed(self):
        lines=[f"PLAN_I_CALIBRATION block={i} calls=2048 disabledNs=10 enabledNs=20 qualification=TRACE_CALL_MICROBENCHMARK_NOT_FRAME_OVERHEAD" for i in range(3)]
        self.assertEqual(3,len(campaign.additional_hud_evidence(lines,"OFF")["calibration"]))
        with self.assertRaises(ValueError):campaign.additional_hud_evidence(lines,"MAP")
        oracle="PLAN_I_MAP_ORACLE points=682 samples=31 maxCoordinateError=0.01 qualification=SOURCE_COORDINATES_NOT_SCREEN_PIXELS"
        self.assertEqual("682",campaign.additional_hud_evidence(lines+[oracle],"BOTH")["map_oracle"]["points"])
        with self.assertRaises(ValueError):campaign.additional_hud_evidence(lines+[oracle.replace("0.01","nan")],"MAP")
        with self.assertRaises(ValueError):campaign.additional_hud_evidence(lines[:2]+[lines[0]],"OFF")

    def test_quality_schema_preserves_counts_and_rejects_corruption(self):
        q="PLAN_I_QUALITY phase=1x owner=map-label-clipped count=4 failures=1 total=1.0 max=1.0"
        end="PLAN_I_END phase=1x owners=0 qualityOwners=1 elapsedNs=10 physicalPresent=UNAVAILABLE"
        row=campaign.trace_metrics([q,end],"OFF",("1x",),3)["quality"][0]
        self.assertEqual((4,1,.25),(row["count"],row["failures"],row["mean"]))
        for broken in ([q,q,end],[q.replace("failures=1","failures=5"),end],
                       [q.replace("total=1.0","total=NaN"),end],[end],
                       [q,end.replace("qualityOwners=1","qualityOwners=0")]):
            with self.assertRaises(ValueError):campaign.trace_metrics(broken,"OFF",("1x",),3)
