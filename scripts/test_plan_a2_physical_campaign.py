import copy
from pathlib import Path
import tempfile
import unittest
from plan_a2_physical_campaign import inventory,review,seal,schedule
from plan_a2_qualification import digest

class A2PhysicalCampaignTest(unittest.TestCase):
    def test_complete_scope_and_balanced_schedule(self):
        rows=inventory()
        self.assertEqual(96,sum(r["kind"]=="STEADY" for r in rows))
        self.assertEqual(112,sum(r["kind"]=="DIRECTED" for r in rows))
        self.assertEqual(48,sum(r["kind"]=="PREPARATION" for r in rows))
        self.assertEqual(2,sum(r["kind"]=="DIRECTED" and r["fromFeeds"]==5 and r["toFeeds"]==1 and r["overlays"]=="BOTH" for r in rows))
        for seed in range(20):
            order=schedule(seed,4)
            self.assertEqual(2,sum(arm=="CONTROL" for _,arm in order[::2]))
            self.assertEqual(8,len(set(order)))
            self.assertEqual(order,schedule(seed,4))
    def test_receipts_cannot_claim_physical_acceptance(self):
        c=seal(dict(appSourceSha="a"*40,apkSha256="b"*64),dict(appSourceSha="c"*40,apkSha256="d"*64),5,3)
        with tempfile.TemporaryDirectory() as root:
            root=Path(root)
            rows=[]
            for i,entry in enumerate(c["schedule"][:2]):
                p=root/f"capture-{i}.txt";p.write_text(f"sample-{i}")
                rows.append(dict(entry,**c[entry["arm"].lower()],scopeSha256="e"*64,
                                 outcome="OBSERVED",captureOrdinal=i,physicalDeviceTag="device",bootEpochTag="boot",startMonotonicNs=i*121_000_000_000,endMonotonicNs=i*121_000_000_000+120_000_000_000,artifacts={p.name:digest(p)}))
            result=review(c,rows,root)
            self.assertEqual("NOT_ESTABLISHED",result["physicalAcceptance"])
            self.assertEqual("RAW_CAPTURE_PAIR_READY_FOR_INDEPENDENT_REVIEW",result["pairs"][0]["status"])
            short=copy.deepcopy(rows);short[0]["endMonotonicNs"]=1
            self.assertEqual("INSUFFICIENT_CAPTURE_DURATION",review(c,short,root)["pairs"][0]["status"])
            overlap=copy.deepcopy(rows);overlap[1]["startMonotonicNs"]=1
            with self.assertRaisesRegex(ValueError,"overlapping"):review(c,overlap,root)
            changed=copy.deepcopy(rows);changed[0]["scopeSha256"]="f"*64
            self.assertEqual("UNMATCHED_SCOPE",review(c,changed,root)["pairs"][0]["status"])
            changed[0]["outcome"]="FAILED"
            self.assertEqual("FAILED_OR_UNAVAILABLE",review(c,changed,root)["pairs"][0]["status"])
            with self.assertRaises(ValueError):review(c,rows+[rows[0]],root)
            altered=copy.deepcopy(c);altered["seed"]+=1
            with self.assertRaises(ValueError):review(altered,rows,root)
            (root/"capture-0.txt").write_text("changed")
            with self.assertRaises(ValueError):review(c,rows,root)

    def test_rejects_cross_pair_overlap_and_device_substitution(self):
        c=seal(dict(appSourceSha="a"*40,apkSha256="b"*64),dict(appSourceSha="c"*40,apkSha256="d"*64),5,3)
        with tempfile.TemporaryDirectory() as root:
            root=Path(root)
            rows=[]
            for i,entry in enumerate(c["schedule"][:4]):
                p=root/f"capture-{i}.txt";p.write_text(f"sample-{i}")
                rows.append(dict(entry,**c[entry["arm"].lower()],scopeSha256="e"*64,
                    outcome="OBSERVED",captureOrdinal=i,physicalDeviceTag="device",bootEpochTag="boot",
                    startMonotonicNs=i*121_000_000_000,endMonotonicNs=i*121_000_000_000+120_000_000_000,
                    artifacts={p.name:digest(p)}))
            self.assertEqual(4,review(c,rows,root)["submittedReceipts"])
            changed=copy.deepcopy(rows);changed[2]["physicalDeviceTag"]="substitute"
            with self.assertRaisesRegex(ValueError,"device assignment"):review(c,changed,root)
            changed=copy.deepcopy(rows);changed[2]["startMonotonicNs"]=rows[1]["endMonotonicNs"]-1
            with self.assertRaisesRegex(ValueError,"overlapping"):review(c,changed,root)
            # Reboot creates a separate monotonic domain; within the new
            # domain timestamps may start at zero but must remain ordered.
            for i,r in enumerate(changed[2:]):
                r.update(bootEpochTag="newboot",startMonotonicNs=i*121_000_000_000,
                         endMonotonicNs=i*121_000_000_000+120_000_000_000)
            self.assertEqual(4,review(c,changed,root)["submittedReceipts"])
