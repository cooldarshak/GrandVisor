import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import plan_i_campaign as campaign
import plan_i_continuous as c
import rust_feed_benchmark as rust

class ContinuousEvidenceTest(unittest.TestCase):
    def test_shared_controls_have_one_observation(self):
        jobs=[j for j in campaign.inventory() if c.eligible(j) and j["profile_id"]=="tv31-lowram" and j["feeds"]==1 and j["fps"]==50 and j["quality"]=="sd576"]
        lookup={j["id"]:j for j in jobs}
        session=next(s for s in c.sessions(jobs) if len(s["windows"])<sum(len(rust.cases(lookup[k])) for k in s["jobs"]))
        with tempfile.TemporaryDirectory() as d:
            path=Path(d)
            (path/"session.txt").write_text("OK (1 test)\n")
            lines=[]
            for i,(scope,variant) in enumerate(session["windows"]):
                fields=f"index={i} scope={scope} variant={variant}"
                lines.extend(["PLAN_I_WINDOW_BEGIN "+fields,
                    "PLAN_I_TRANSITION_READY "+fields+" activeDecoders=1",
                    "PLAN_I_WINDOW_END "+fields])
            (path/"session.log").write_text("\n".join(lines))
            with patch.object(rust,"parse_playback_lines",return_value={"status":"PASS"}) as parse:
                # use a fresh result dict per call as the real parser does
                parse.side_effect=lambda *args,**kw:{"status":"PASS"}
                observed=c.parse_session(path,session,lookup)
                self.assertEqual(len(observed),len(session["windows"]))
                self.assertEqual(len(observed),parse.call_count)
                self.assertEqual(len(observed),len({x["observation_id"] for x in observed.values()}))
            (path/"session.log").write_text("\n".join(lines[:-1]))
            with self.assertRaises(ValueError):c.parse_session(path,session,lookup)
            (path/"session.log").write_text("\n".join(lines).replace("activeDecoders=1","activeDecoders=2",1))
            with self.assertRaises(ValueError):c.parse_session(path,session,lookup)

    def test_no_warm_endurance_or_repeat(self):
        jobs=campaign.inventory()
        self.assertTrue(all(j["kind"]=="screen" and j["feeds"] in (1,4,8)
                            for j in jobs if c.eligible(j)))
        self.assertFalse(any(c.eligible(j) for j in jobs if j["kind"] in ("repeat","endurance")))

    def test_rejected_exact_mixed_geometry_is_not_measured_playback(self):
        jobs=[j for j in campaign.extended_inventory() if j["quality"]=="mixed"]
        session=c.sessions(jobs)[0];lookup={j["id"]:j for j in jobs}
        _,quality,fps,feeds=session["source"]
        line=f"PLAN_I_SOURCE_ADMISSION quality={quality} fps={fps} feeds={feeds} distinct={feeds} fixtureSha256={'a'*64} state=GEOMETRY_OR_BOUNDED_SEARCH_REJECTED geometryCandidates=0 qualification=PRODUCTION_CLEAR_HEVC_ADMISSION_NO_DECODER"
        with tempfile.TemporaryDirectory() as d:
            path=Path(d);(path/"session.txt").write_text("OK (1 test)\n")
            log=path/"session.log";log.write_text(line+"\n")
            rows=c.parse_session(path,session,lookup)
            self.assertEqual(len(rows),len(session["windows"]))
            self.assertEqual({c.CAPABILITY_STATUS},{r["status"] for r in rows.values()})
            self.assertEqual(1,len({r["observation_id"] for r in rows.values()}))
            self.assertTrue(all(not r["metrics"] for r in rows.values()))
            for corrupt in ("",line.replace("distinct="+str(feeds),"distinct=0"),line+"\nFEED_RESULT invalid=1",
                line.replace("geometryCandidates=0","geometryCandidates=1")):
                log.write_text(corrupt+"\n")
                with self.assertRaises(ValueError):c.parse_session(path,session,lookup)
