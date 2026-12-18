import unittest
import plan_j_compare as c

def row(i,profile,block,power,offset,apk="a"*64):
    return dict(captureId=str(i),profile=profile,candidate="J-MOB-02",block=block,
        phase="ENERGY",feeds=4,scope="BOTH",displayPolicy="60_FIXED",apk=apk,
        shell={"model":"SM-S908E"},workload={"source":"replay"},startPosition=10000,
        mediaDuration=600000,actualMs=600000,observations="PASS",
        metrics={"elapsedStartMs":offset,"elapsedEndMs":offset+600000,
        "battery":{"selectedSource":"ENERGY_COUNTER","startTempC":30.0,"startPercent":75,
            "maxThermalStatus":0,"averageMW":power},
        "decoderRenderedDelta":30000,"decoderDroppedDelta":0,"cpuSingleCorePercent":50,
        "windowFrames":30000,"windowSlowFrames":50,"pssKiB":{"median":100000,"peak":110000,"growth":0}})

class CompareTest(unittest.TestCase):
    def data(self):
        out=[]
        for n in range(3):
            a=row(n*2,"J-MOB-00",str(n),4000,n*1400000+(700000 if n==1 else 0))
            b=row(n*2+1,"J-MOB-02",str(n),3000,n*1400000+(0 if n==1 else 700000))
            out += [a,b]
        return out
    def test_independent_reversed_blocks(self):
        x=c.compare(self.data())["comparisons"][0]
        self.assertEqual(x["status"],"LOWER_OBSERVED_POWER_NONOVERLAPPING_BLOCKS")
        self.assertEqual(x["medianPowerDeltaPercent"],-25)
    def test_different_apk_between_matched_pairs_is_not_one_experiment(self):
        rows=self.data()
        rows[-1]["apk"]=rows[-2]["apk"]="b"*64
        x=c.compare(rows)["comparisons"][0]
        self.assertFalse(x["consistentAcrossBlocks"])
        self.assertEqual(x["status"],"INCONCLUSIVE")
    def test_overlapping_windows_and_decoder_regression_rejected(self):
        rows=self.data()
        rows[1]["metrics"]["elapsedStartMs"]=1000
        rows[1]["metrics"]["elapsedEndMs"]=601000
        rows[1]["metrics"]["decoderRenderedDelta"]=20000
        x=c.compare(rows)["comparisons"][0]
        self.assertIn("OVERLAPPING_WINDOWS",x["pairs"][0]["issues"])
        self.assertIn("DECODER_THROUGHPUT",x["pairs"][0]["issues"])
        self.assertEqual(x["status"],"INCONCLUSIVE")
    def test_changed_custom_vector_cannot_qualify(self):
        rows=self.data()
        for r in rows:
            r["candidate"]="J-MOB-07"
            if r["profile"]!="J-MOB-00":r["profile"]="J-MOB-07";r["vector"]="atlas=true"
        rows[-1]["vector"]="atlas=false"
        self.assertEqual(c.compare(rows)["comparisons"][0]["status"],"INCONCLUSIVE")
    def test_screen_without_gauge_is_not_a_power_winner(self):
        rows=self.data()
        for r in rows:r["phase"]="SCREEN";r["metrics"]["battery"]["averageMW"]=None
        x=c.compare(rows)["comparisons"][0]
        self.assertEqual(x["status"],"REPEAT_BLOCKS_QUALIFIED_NO_POWER_WINNER")
        self.assertIsNone(x["medianPowerDeltaPercent"])
    def test_duplicate_capture_rejected(self):
        rows=self.data();rows[1]["captureId"]=rows[0]["captureId"]
        with self.assertRaises(ValueError):c.compare(rows)
    def test_inventory(self):
        self.assertEqual(len(c.inventory()),9*8*4)
        cases=c.functional_inventory()
        self.assertEqual(len(cases),(9+len(c.CUSTOM))*8*4*2)
        self.assertEqual(len({x["id"] for x in cases}),len(cases))
