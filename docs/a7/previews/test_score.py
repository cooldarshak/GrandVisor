"""Run with python3 -B -m unittest test_score in this directory."""
import copy
import unittest
import score


class EvidenceTests(unittest.TestCase):
    def test_continuity_requires_positive_evidence(self):
        good = dict(decoders=1, tracks=1, releases=0, stalls=0, jumps=0, errors=0,
                    underruns=0, gapUs=100000, headGapUs=100000, headDelta=1, drops=0)
        self.assertTrue(score.continuous(good))
        for k,v in dict(decoders=2, tracks=2, releases=1, stalls=1, jumps=1, errors=1,
                        underruns=-1, gapUs=100001, headGapUs=100001, headDelta=0, drops=1).items():
            with self.subTest(k=k):
                self.assertFalse(score.continuous({**good,k:v}))

    def test_threshold_is_strict(self):
        events=list(score.events(score.HERE/'tv31-standard.txt'))
        choices=[r for k,r in events if k=='ROW' and r['mode']=='fresh']
        for choice in choices:
            choice.update(firstUs=450000, motionUs=700000)
        choices[-1]['motionUs']=699999
        result,_=score.summarize('tv31-standard','fresh',events)
        self.assertEqual(result['under700'],1)

    def test_failed_pool_cannot_pass(self):
        events=list(score.events(score.HERE/'phone31.txt'))
        row,trials=score.summarize('phone31','pool22',events)
        self.assertEqual(row['planned'],22)
        self.assertEqual(row['wholeCellClean'],0)
        self.assertEqual(trials,[])

    def test_resident_or_frozen_fresh_is_invalid(self):
        original=list(score.events(score.HERE/'phone31.txt'))
        for key,value in [('resident','true'),('firstUs',0),('headDelta',0),('cut',-1)]:
            events=copy.deepcopy(original)
            next(r for k,r in events if k=='ROW' and r['mode']=='fresh')[key]=value
            with self.assertRaises(AssertionError):
                score.summarize('phone31','fresh',events)
