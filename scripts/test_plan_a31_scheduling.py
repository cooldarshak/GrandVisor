import sqlite3
import unittest
from plan_a31_scheduling import query, summarize, limit_query, limits, comparable_limits, render_query, render_paths


class Scheduled(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.row_factory=sqlite3.Row
        self.db.executescript("""
          CREATE TABLE thread(utid,tid,upid);
          CREATE TABLE process(upid,pid,name);
          CREATE TABLE sched(ts,dur,utid);
          CREATE TABLE stats(severity,value);
          CREATE TABLE trace_bounds(start_ts,end_ts);
          INSERT INTO trace_bounds VALUES(0,300);
          INSERT INTO process VALUES(1,10,'app.grandvisor'),(2,42,'app.grandvisor:player'),
              (3,42,'app.grandvisor:other'),(4,50,'audioserver'),(5,61,'app.grandvisor.fake');
          INSERT INTO thread VALUES(1,10,1),(2,42,2),(3,42,3),(4,50,4),(5,61,5);
          INSERT INTO sched VALUES(90,40,1),(160,50,1),(115,10,2),(140,15,3),(105,80,4),(110,30,5);
        """)

    def rows(self):
        return [dict(r) for r in self.db.execute(query(100,200))]

    def test_clip_exact_window_and_count_workers_between_samples_once(self):
        result=summarize(self.rows(),100,200,10)
        self.assertEqual(95,result["appCpuPct"])
        self.assertEqual(25,result["workerCpuNs"])
        self.assertEqual(80,result["sharedServiceCpuNs"])
        self.assertEqual(4,len(result["threads"]))

    def test_service_labels_cannot_change_app_cpu(self):
        self.db.executescript("""
           INSERT INTO process VALUES(6,62,'media.codec'),(7,63,'surfaceflinger'),(8,64,'media.extractor');
           INSERT INTO thread VALUES(6,62,6),(7,63,7),(8,64,8);
           INSERT INTO sched VALUES(110,20,6),(130,30,7),(110,10,8);
        """)
        rows=self.rows()
        summary=summarize(rows,100,200,10)
        self.assertEqual(95,summary["appCpuNs"])
        self.assertEqual(140,summary["sharedServiceCpuNs"])
        self.assertEqual(dict(AUDIO=80,CODEC=20,COMPOSITOR=30,EXTRACTOR=10),summary["sharedCpuNsByService"])
        with self.assertRaises(ValueError):
            summarize([dict(r,service="APP") for r in rows],100,200,10)

    def test_limit_clipping_and_missing_worker_cpu_policy(self):
        self.db.executescript("""
          ALTER TABLE sched ADD COLUMN cpu DEFAULT 0;
          UPDATE sched SET cpu=1 WHERE utid=2;
          UPDATE sched SET cpu=2 WHERE utid=4;
          CREATE TABLE counter(track_id,ts,value,id);
          CREATE TABLE cpu_counter_track(id,cpu,type);
          INSERT INTO cpu_counter_track VALUES (3,0,'cpu_max_frequency_limit'),(4,1,'cpu_max_frequency_limit');
          INSERT INTO counter VALUES(3,20,2000000,1),(3,200,1000000,2);
        """)
        def receipt():
            return dict(cpuLimits=limits(self.db.execute(limit_query(100,200)),100,200))
        missing=receipt()
        self.assertEqual({0,1},set(missing["cpuLimits"]["usedCpus"]))
        self.assertFalse(missing["cpuLimits"]["complete"])
        self.assertIsNone(missing["cpuLimits"]["usedCpus"][1]["loweredNs"])
        self.db.execute("INSERT INTO counter VALUES(4,90,1400000,3)")
        first=receipt()
        self.assertTrue(first["cpuLimits"]["complete"])
        self.assertEqual("MATCHED_STABLE_CEILINGS",comparable_limits([first,first]))
        self.assertEqual("UNOBSERVED_OR_INCOMPLETE",comparable_limits([first,missing]))
        self.db.execute("UPDATE counter SET value=1800000 WHERE id=1")
        other=receipt()
        self.assertEqual("DIFFERENT_LIMITS",comparable_limits([first,other]))
        self.db.execute("INSERT INTO counter VALUES(3,130,1200000,4)")
        self.db.execute("INSERT INTO counter VALUES(3,155,1800000,5)")
        drop=receipt()
        self.assertEqual(25,drop["cpuLimits"]["usedCpus"][0]["loweredNs"])
        self.assertEqual("LIMIT_CHANGED_WITHIN_ARM",comparable_limits([drop,first]))
        self.db.execute("DELETE FROM counter WHERE id=1")
        self.assertFalse(receipt()["cpuLimits"]["complete"])

    def test_render_slice_nesting_attributes_reference_only_to_its_frame(self):
        self.db.executescript("""
          CREATE TABLE thread_track(id,utid);
          INSERT INTO thread_track VALUES(1,1),(2,5);
          CREATE TABLE slice(id,track_id,name,ts,dur,parent_id);
          INSERT INTO slice VALUES
              (10,1,'GV.A31.MapFrame',110,20,NULL),
              (11,1,'GV.A31.MapFusedAccepted',112,1,10),
              (12,1,'GV.A31.MapFrame',140,20,NULL),
              (13,1,'GV.A31.MapReference',145,3,12),
              (14,2,'GV.A31.MapReference',114,3,10),
              (15,1,'GV.A31.HudFrame',190,20,NULL),
              (16,1,'GV.A31.HudFullDraw',192,2,15);
        """)
        def observed():
            return render_paths(self.db.execute(render_query(100,200,10)))
        self.assertEqual("NO_DUPLICATE_IN_CAPTURE",observed()["status"])
        self.assertEqual(2,observed()["threads"][0]["frames"])
        self.db.execute("INSERT INTO slice VALUES (17,1,'GV.A31.MapSample',114,3,10)")
        self.assertEqual("DUPLICATE_OBSERVED",observed()["status"])
        self.assertEqual(1,observed()["duplicateInvocations"])
        self.assertEqual("UNOBSERVED",render_paths([])["status"])

    def test_missing_bounds_restarts_drops_and_incomplete_slices(self):
        rows=self.rows()
        for invalid in ([], rows+rows, rows+[dict(rows[0],utid=6,upid=7)]):
            with self.assertRaises(ValueError):
                summarize(invalid,100,200,10)
        with self.assertRaises(ValueError):
            summarize(rows,100,200,12)
        for statement in ("INSERT INTO stats VALUES('data_loss',1)",
                          "UPDATE trace_bounds SET end_ts=190","INSERT INTO sched VALUES(170,-1,1)"):
            self.db.execute(statement)
            with self.assertRaises(ValueError):
                summarize(self.rows(),100,200,10)
            self.db.rollback()
