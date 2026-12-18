import unittest
from plan_j_playback_coverage import audit,TV_NAMED
from plan_j_compare import NAMED,CUSTOM
class PlaybackCoverageTest(unittest.TestCase):
    def fixture(self):
        rows=[]
        for i,(p,c) in enumerate([(p,"named") for p in NAMED]+[("J-MOB-07",v) for v in CUSTOM]):
            for scope in ("OFF","map","tower","map+tower"):
                outcome="CAPABILITY_FALLBACK" if scope=="tower" and i==3 else "ACTIVE_OR_OFF"
                rows.append(f"PLAN_J_PLAYBACK_CASE feeds=8 index={i} profile={p} customCase={c} scope={scope} outcome={outcome} fixtureSha256={'a'*64} qualification=CLEAR_ACTUAL_DECODER_NOT_PHYSICAL")
        count=len(rows)
        for profile,case in [(p,"named") for p in NAMED[1:]]+[("J-MOB-07",v) for v in CUSTOM]:
            rows.append(f"PLAN_J_OVERLAP_CASE feeds=8 profile={profile} customCase={case} outcome=ACTIVE unlocked=true alpha=true overlap=true videoOverlap=true decoderOwners=1 fixtureSha256={'a'*64}")
        rows.append(f"PLAN_J_PLAYBACK_MATRIX_COMPLETE feeds=8 cases={count} fixtureSha256={'a'*64} decoderOwners=1")
        return rows
    def test_all_cases_retained_and_fallback_not_active(self):
        x=audit(8,self.fixture())
        self.assertEqual(x["cases"],4*(len(NAMED)+len(CUSTOM)))
        self.assertEqual(x["activatedOrOff"],x["cases"]-1)
        self.assertEqual(len(x["fallbacks"]),1)
        self.assertEqual(x["overlapCases"],len(NAMED)-1+len(CUSTOM))
    def test_overlap_required_not_fallback(self):
        rows=self.fixture()
        i=next(i for i,r in enumerate(rows) if "PLAN_J_OVERLAP_CASE" in r)
        for bad in (rows[:i]+rows[i+1:],rows[:i]+[rows[i].replace("outcome=ACTIVE","outcome=CAPABILITY_FALLBACK")]+rows[i+1:]):
            with self.assertRaises(ValueError):audit(8,bad)
    def test_missing_duplicate_and_wrong_vector_rejected(self):
        rows=self.fixture()
        for bad in (rows[1:],rows+[rows[0]], [rows[0].replace("profile=J-MOB-00","profile=J-MOB-01")]+rows[1:]):
            with self.assertRaises(ValueError):audit(8,bad)

    def tv_fixture(self,feeds=4):
        rows=[f"PLAN_J_PLAYBACK_CASE feeds={feeds} index={i} profile={p} customCase=named scope={scope} outcome=ACTIVE_OR_OFF fixtureSha256={'a'*64} qualification=CLEAR_ACTUAL_DECODER_NOT_PHYSICAL device=tv" for i,p in enumerate(TV_NAMED) for scope in ("OFF","map","tower","map+tower")]
        rows.append(f"PLAN_J_PLAYBACK_MATRIX_COMPLETE feeds={feeds} cases={len(rows)} fixtureSha256={'a'*64} decoderOwners=1 device=tv")
        return rows

    def test_tv_requires_all_nine_fixed_profiles_and_device_identity(self):
        rows=self.tv_fixture()
        report=audit(4,rows,"tv")
        self.assertEqual(report["cases"],36)
        self.assertEqual(report["overlapCases"],0)
        for invalid in (rows[1:],rows+[rows[0]],[r.replace("device=tv","device=phone") for r in rows]):
            with self.assertRaises(ValueError):audit(4,invalid,"tv")
