import subprocess
import tempfile
import unittest
from pathlib import Path

from plan_a31_status import DOCS, history, read, reconcile


class LedgerTest(unittest.TestCase):
    def setUp(self):
        self.data = read(DOCS/"PLAN_A3_1_CODING_STATUS.json")
        self.row = self.data["checkpoints"]["A3.1-01"]

    def test_history_distinguishes_new_code_from_docs_and_unknown_references(self):
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            def git(*args):
                return subprocess.check_output(["git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                                                "-c", "commit.gpgsign=false", *args], cwd=root, text=True).strip()

            def commit(path):
                (root/path).write_text("test")
                git("add", "--", path)
                git("commit", "-qm", path)
                return git("rev-parse", "HEAD")

            git("init", "-q")
            base = commit("initial")
            implementation = commit("playback.kt")
            (root/"docs").mkdir()
            commit("docs/ledger")
            missing = commit("decoder.rs")
            data = dict(baseline=dict(commit=base),checkpoints={
                "a":dict(commits=[implementation]),"b":dict(commits=[implementation,"d"*40])})
            result = history(data,root)
            self.assertEqual(3,result["committedChanges"])
            self.assertEqual(2,result["outsideDocs"])
            self.assertEqual(1,result["attributedOutsideDocs"])
            self.assertEqual([missing],result["changesWithoutCheckpoint"])
            self.assertEqual(["d"*40],result["referencesOutsideHistory"])
            self.assertNotIn("verifiedCodingPct",result)

    def test_earlier_implementation_needs_a_link_to_the_verified_source(self):
        coding = dict(source="c"*40, receipt="work")
        tests = dict(source="e"*40, receipt="checks")
        self.row.update(coding="COMPLETE", remainingCode=[],localVerification="PASSED",
                        evidence=dict(coding=coding,localVerification=tests))
        with self.assertRaisesRegex(ValueError,"implementation"):
            reconcile(self.data)
        tests["implementationSource"] = coding["source"]
        self.assertIn("A3.1-01", reconcile(self.data)["verifiedCoding"])

    def test_existing_plans(self):
        report = reconcile(self.data)
        self.assertEqual(156, report["inherited"])
        self.assertEqual(40, report["a1"]["total"])
        self.assertFalse(report["dispatchPerformed"])

    def test_replacement_key_cannot_pass_by_count(self):
        links = self.data["inheritance"]["PLAN_A2_CODING_STATUS.json"]
        links["extra"] = links.pop("A2-36")
        with self.assertRaises(ValueError):
            reconcile(self.data)

    def test_empty_duplicate_and_unknown_targets(self):
        links = self.data["inheritance"]["PLAN_A2_CODING_STATUS.json"]
        for targets in ([], ["A3.1-01"]*2, ["A3.1-14"]):
            links["A2-36"] = targets
            with self.assertRaises(ValueError):
                reconcile(self.data)

    def test_duplicate_json_key(self):
        with tempfile.TemporaryDirectory() as dirname:
            path = Path(dirname)/"duplicate"
            path.write_text('{"test":1,"test":2}')
            with self.assertRaises(ValueError):
                read(path)

    def test_coding_does_not_qualify_physical_or_promote(self):
        self.row.update(coding="COMPLETE", remainingCode=[], phone="PENDING", localVerification="PENDING",
                        evidence={"coding": {"source": "a"*40, "receipt": "fixture"}})
        result = reconcile(self.data)
        self.assertIn("A3.1-01", result["completed"]["coding"])
        self.assertNotIn("A3.1-01", result["fullyClosed"])
        self.row["promotion"] = "PROMOTED"
        with self.assertRaises(ValueError):
            reconcile(self.data)

    def test_package_cannot_combine_other_sources_devices_or_reviews(self):
        receipt = dict(source="a"*40, apkSha256="b"*64, receipt="suite")
        proof = dict(packagedActivation=receipt, phone=dict(receipt, device="Samsung"),
                     tv=dict(receipt, device="TCL"), independentReview=dict(receipt),
                     localVerification=dict(receipt))
        self.row.update({k:"PASSED" for k in proof})
        proof["coding"] = dict(receipt)
        self.row.update(coding="COMPLETE", remainingCode=[], evidence=proof)
        result=reconcile(self.data)
        self.assertFalse(result["singleCandidateCoverage"])
        self.assertEqual(1,result["candidateIdentities"])
        for axis, field, value in (("localVerification","source","b"*40),
                                   ("independentReview","apkSha256","a"*64),
                                   ("tv","device"," samsung ")):
            with self.subTest(axis=axis):
                before=proof[axis][field]
                proof[axis][field]=value
                with self.assertRaises(ValueError):
                    reconcile(self.data)
                proof[axis][field]=before

    def test_full_acceptance_cannot_be_combined_across_candidates(self):
        for key, row in self.data["checkpoints"].items():
            if key in self.data["activeScope"]["onHold"]:
                continue
            receipt=dict(source="a"*40,apkSha256="b"*64,receipt="fixture")
            evidence=dict(coding=receipt,localVerification=receipt,packagedActivation=receipt,
                          phone=dict(receipt,device="phone"),tv=dict(receipt,device="tv"),independentReview=receipt)
            row.update({k:"PASSED" for k in evidence},coding="COMPLETE",remainingCode=[],evidence=evidence)
        result=reconcile(self.data)
        self.assertEqual(100,result["verifiedCodingPct"])
        self.assertEqual(12,result["activeTotal"])
        self.assertEqual(13,result["total"])
        self.assertNotIn("A3.1-09",result["fullyClosed"])
        self.assertTrue(result["consolidatedAcceptance"])
        self.assertFalse(result["dispatchPerformed"])
        for proof in self.row["evidence"].values():
            proof.update(source="c"*40,apkSha256="d"*64)
        result=reconcile(self.data)
        self.assertEqual(100,result["completionPct"]["coding"])
        self.assertIsNone(result["allCodingVerifiedAt"])
        self.assertFalse(result["consolidatedAcceptance"])
        self.assertFalse(result["singleCandidateCoverage"])

    def test_stale_device_result(self):
        proof = dict(source="a"*40, apkSha256="b"*64, receipt="suite", device="test")
        self.row.update(phone="PASSED", packagedActivation="PASSED")
        self.row["evidence"].update(phone=proof, packagedActivation=dict(proof, apkSha256="c"*64))
        with self.assertRaises(ValueError):
            reconcile(self.data)
