import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import ci_resume as c
import rust_feed_benchmark as rust


class ResumeTests(unittest.TestCase):
    @patch("ci_resume.require_current_namespace")
    def test_source_diff_blocks_application_or_fixture_changes(self, namespace_guard):
        src="a"*40;head="b"*40
        with patch.object(c,"git",side_effect=[head,"scripts/ci_workers.py\ndocs/handovers/test.md"]),patch.object(c.subprocess,"run"):
            self.assertEqual(2,len(c.check_source(src,head)))
        for path in ("app/src/main/Foo.kt","native/architecture-g/src/lib.rs","app/src/androidTest/assets/rust_feed_matrix_variants.json","build.gradle.kts"):
            with patch.object(c,"git",side_effect=[head,path]),patch.object(c.subprocess,"run"):
                with self.assertRaisesRegex(ValueError,"invalidate reuse"):c.check_source(src,head)

    def test_repair_plan_uses_original_worker_not_new_packing(self):
        all_jobs=list(c.expected_jobs().values())
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);raw=root/"raw";raw.mkdir();meta={};status={};failed=[]
            for profile in rust.PROOF_PROFILES:
                jobs=[j for j in all_jobs if j["profile_id"]==profile]
                worker=profile+"-original-w09";name="rust-worker-"+worker
                folder=raw/name;folder.mkdir();meta[name]={"id":len(meta)+1,"digest":"sha256:"+"a"*64}
                ids=[j["id"] for j in jobs]
                lost=ids[-2:] if profile=="tv31-lowram" else []
                failed.extend(lost);status[worker]="failure" if lost else "success"
                c.dump(folder/"worker-progress.json",dict(worker=worker,source="source",planned=ids,attempted=len(ids),failed=lost,shard_seconds={jid:10 for jid in ids}))
                for jid in ids:
                    shard=folder/("rust-feed-"+jid);shard.mkdir()
                    if jid in lost:(shard/"worker-error.txt").write_text("Command '['adb', 'wait-for-device']' timed out after 120 seconds")
            with patch.object(c,"verified_shard",return_value="digest") as verify:
                result=c.plan_screen(raw,root/"clean","source","bundle",{},status,meta)
            self.assertEqual(failed,result["rerun"])
            self.assertEqual(len(all_jobs)-2,len(result["reused"]))
            self.assertEqual(1,len(result["matrix"]["include"]))
            self.assertEqual(failed,result["matrix"]["include"][0]["logical_ids"])
            self.assertEqual(len(all_jobs)-2,verify.call_count)
            # Missing healthy raw evidence is not silently treated as a failed job.
            with patch.object(c,"verified_shard",side_effect=ValueError("digest mismatch")):
                with self.assertRaisesRegex(ValueError,"digest mismatch"):
                    c.plan_screen(raw,root/"clean2","source","bundle",{},status,meta)

    def test_assertion_cannot_be_classified_as_transport(self):
        job=next(iter(c.expected_jobs().values()))
        with tempfile.TemporaryDirectory() as tmp:
            folder=Path(tmp)
            c.dump(folder/"shard.json",dict(job=job,records=[dict(case={"id":"b0-off"},status="FAIL")]))
            (folder/"b0-off.txt").write_text("AssertionError: real failure")
            (folder/"b0-off.exit-info.txt").write_text("adb: device not found")
            with self.assertRaisesRegex(ValueError,"genuine original application failure"):c.transport_failure(folder,job)
            (folder/"b0-off.txt").write_text("PROCESS_RETURN_CODE=255")
            self.assertEqual("EMULATOR_TRANSPORT_LOST",c.transport_failure(folder,job))
            (folder/"b0-off.exit-info.txt").write_text("unrelated")
            with self.assertRaisesRegex(ValueError,"unclassified"):c.transport_failure(folder,job)

    def test_exact_merge_rejects_missing_duplicate_and_changed_reused_shards(self):
        jobs=list(c.expected_jobs());reused=jobs[:-1];rerun=jobs[-1:]
        p=dict(schema=1,qualification="EXACT_APK_RESEARCH_CONTINUATION_ONLY",tooling_source="head",continuation_run_id="123",
               original_source="source",bundle="bundle",apks={},reused={j:dict(manifest_sha256="digest") for j in reused},rerun=rerun)
        with tempfile.TemporaryDirectory() as tmp,patch.dict(os.environ,{"GITHUB_SHA":"head","GITHUB_RUN_ID":"123"}):
            root=Path(tmp);screen=root/"screen";screen.mkdir();repair=root/"repair";repair.mkdir()
            for jid in reused:(screen/("rust-feed-"+jid)).mkdir()
            provenance=root/"p.json";c.dump(provenance,p)
            with self.assertRaisesRegex(ValueError,"unexpected repaired shard inventory"):c.merge(screen,repair,provenance,root/"out")
            (repair/("rust-feed-"+rerun[0])).mkdir()
            with patch.object(c,"verified_shard",return_value="wrong"):
                with self.assertRaisesRegex(ValueError,"reused shard changed"):c.merge(screen,repair,provenance,root/"out")
            def report(folder,source,out,tier):
                self.assertEqual(set(jobs),{f.name.removeprefix("rust-feed-") for f in folder.glob("rust-feed-*")})
                out.mkdir();c.dump(out/"summary.json",dict(bundle="bundle",apks={},source="source",counts={"PASS":562},publication_qualification_counts={"LIVE_PUBLICATION_BOTH_PHASES":562}));return True
            with patch.object(c,"verified_shard",return_value="digest"),patch.object(rust,"report",side_effect=report):
                c.merge(screen,repair,provenance,root/"out")
            merged=c.read(root/"out"/"continuation-provenance.json")
            self.assertEqual({rerun[0]:"digest"},merged["repair_manifest_sha256"])

    def test_workflow_has_exclusive_nonpublishing_resume_and_shared_adaptive_chain(self):
        wf=(Path(__file__).resolve().parents[1]/".github/workflows/android-debug-apk.yml").read_text()
        for key in ("build","m75_host_proof","m66_allocator_proof","native_kernel_checks","rust_feed_matrix","g0_publish","hud_deep"):
            job=wf.split("  "+key+":\n",1)[1].split("\n  ",1)[0]
            # Check actual job header through its first steps line, not only the name.
            header=wf.split("  "+key+":\n",1)[1].split("    steps:",1)[0]
            self.assertIn("!inputs.resume_run_id",header)
        self.assertIn("resume_run_id:",wf)
        self.assertIn("needs: [rust_feed_report, resume_prepare, resume_report]",wf)
        self.assertIn("TESTED_SOURCE: ${{ inputs.resume_run_id && needs.resume_prepare.outputs.source || github.sha }}",wf)
        self.assertIn("pitwall-combined-continuation-decision",wf)

    def test_original_workload_contract_guards_case_duration_and_order(self):
        contract=json.loads(json.dumps(c.benchmark_contract()))
        self.assertEqual(562,sum(len(j["cases"]) for j in contract["tiers"]["focused"]))
        self.assertEqual(3716,sum(len(j["cases"]) for j in contract["tiers"]["exhaustive"]))
        with patch.object(c.subprocess,"check_output",return_value=json.dumps(contract)):
            self.assertEqual(64,len(c.verify_legacy_contract(".")))
        contract["tiers"]["focused"][0]["cases"][0]["phase_ms"]+=1
        with patch.object(c.subprocess,"check_output",return_value=json.dumps(contract)):
            with self.assertRaisesRegex(ValueError,"contract changed"):c.verify_legacy_contract(".")
