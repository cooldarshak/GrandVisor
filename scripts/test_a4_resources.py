import unittest
from a4_resources import audit, compare


def fixture():
    order=[1,4,8,8,4,1]*3
    rows=[]
    for count in order:
        samples=[]
        for i in range(13):
            samples.append(dict(owners=dict(videoDecoders=1,localPlayers=1), frames=i*120, audioUnderruns=0, pssKiB=300000,
                                processCpuMs=i*5000, elapsedMs=i*5000,thermalPlaybackAdaptation=False,
                                deviceEvidence=dict(networkValidated=True,networkTransports=['WIFI'],
                                    displayRefreshHz=60,brightnessMode=0,brightnessSetting=80,batteryPlugged=0)))
        rows.append(dict(feeds=count, samples=samples, sourceHeights=[540]*count, startingThermal=0,
                         requestedMs=60000, metrics=dict(feeds=count, wallMs=60000, cpuPct=100,
                                                        peakPssKiB=300000, batteryNwhPerFrame=None,
                                                        resourceScreen='WITHIN_LIMITS',renderedFrames=1440)))
    return dict(kind='A4_RESOURCES',resourceSchema=1,bothOverlays=True,result='Resource sampling completed',restoredOriginalSelectionAndVisualMode=True,
                device='fixture',contentId=1,sourceSha='fixture',apkSha256='fixture',playbackSpeed=1,
                resourceWindows=rows,workload='STEADY',order=order)


class Resources(unittest.TestCase):
    def test_matched_pairs_preserve_order_and_reject_confounds(self):
        a,b=fixture(),fixture()
        for report in (a,b):
            report.update(tv=False,layout="MAIN",mapMode="TRACK",tower=True,thermalAdaptation=False,
                          inputChannels=list(range(8)),replayDurationMs=7200000)
            for i,r in enumerate(report["resourceWindows"]):
                r["positionMs"]=i*65000
        b["apkSha256"]="other"
        for r in b["resourceWindows"][::6]:
            r["metrics"]["cpuPct"]=90
            for s in r["samples"]:
                s["processCpuMs"]=s["elapsedMs"]*9//10
        result=compare(a,b)
        self.assertEqual(result["candidateMinusControl"][0]["cpuPctPoints"]["mean"],-10)
        self.assertEqual(result["candidateMinusControl"][5]["cpuPctPoints"]["mean"],0)
        self.assertFalse(result["pairedEnergyAvailable"])
        with self.assertRaises(ValueError):
            compare(a,a)
        with self.assertRaises(ValueError):
            compare(a,dict(b,inputChannels=list(reversed(range(8)))))
        b["resourceWindows"][9]["positionMs"]+=1001
        with self.assertRaises(ValueError):
            compare(a,b)

    def test_unverified_energy(self):
        result=audit(fixture())
        self.assertTrue(result['withinCpuAndPss'])
        self.assertFalse(result['energyAvailable'])
        self.assertEqual(result['reverseMinusForwardPctPoints'][8]['high'],0)
        self.assertEqual(result['physicalAcceptance'],'UNVERIFIED')

    def test_missing_or_changed_conditions(self):
        for key, val in [('audioUnderruns',1),('frames',0),('pssKiB',0),('elapsedMs',20_000)]:
            report=fixture()
            report['resourceWindows'][0]['samples'][1][key]=val
            with self.assertRaises(ValueError):
                audit(report)
        report=fixture()
        report['resourceWindows'][-1]['startingThermal']=1
        with self.assertRaises(ValueError):
            audit(report)
        report=fixture()
        report['resourceWindows'].pop()
        with self.assertRaises(ValueError):
            audit(report)

    def test_no_overlay_or_energy_credit_without_evidence(self):
        report=fixture()
        report['bothOverlays']=False
        self.assertIsNone(audit(report)['withinCpuAndPss'])
        report['resourceWindows'][0]['metrics']['resourceScreen']='UNVERIFIED'
        with self.assertRaises(ValueError):
            audit(report)

    def test_retirement(self):
        report=fixture()
        report.update(workload='CYCLES',completedCycles=100,resourceWindows=[
            dict(cycle=i,owners=dict(videoDecoders=1,localPlayers=1,audioTracks=1,audioDecoders=1),
                 device=dict(pssKiB=100000+i)) for i in range(101)])
        self.assertEqual(audit(report)['settledDeltaKiB'],90)
        report['resourceWindows'][19]['owners']['localPlayers']=2
        with self.assertRaises(ValueError):
            audit(report)
