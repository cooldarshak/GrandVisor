import unittest
from a4_resources import audit, compare


def fixture():
    order=[1,4,8,8,4,1]*3
    rows=[]
    for count in order:
        samples=[]
        for i in range(13):
            samples.append(dict(owners=dict(videoDecoders=1,localPlayers=1,audioTracks=1,audioDecoders=1,
                                    hostGeneration=7,cast=False,radio=False,externalDisplay=False,selection=False), frames=i*120, audioUnderruns=0, pssKiB=300000,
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
        self.assertEqual(compare(a,a,"repeat")["experiment"],"repeat")
        off=dict(a,mapMode="OFF",tower=False,bothOverlays=False)
        self.assertEqual(compare(off,a,"overlays")["experiment"],"overlays")
        with self.assertRaises(ValueError):
            compare(a,a,"overlays")
        with self.assertRaises(ValueError):
            compare(a,a)
        with self.assertRaises(ValueError):
            compare(a,dict(b,inputChannels=list(reversed(range(8)))))
        b["resourceWindows"][9]["positionMs"]+=1001
        with self.assertRaises(ValueError):
            compare(a,b)

    def test_heat_drops_and_anchor_integrity(self):
        run=fixture()
        for row in run["resourceWindows"]:
            row.update(matchedAnchorMs=10000,positionMs=10010)
            for i,s in enumerate(row["samples"]):
                s.update(thermalStatus=3 if i>6 else 0,batteryTemperatureTenthsC=300+i,dropped=i)
        observed=audit(run)["windowTelemetry"][0]
        self.assertEqual(observed["firstSevereMs"],35000)
        self.assertEqual(observed["batteryRiseC"],1.2)
        self.assertEqual(observed["dropped"],12)
        run["resourceWindows"][1]["positionMs"]=10501
        with self.assertRaises(ValueError):
            audit(run)
        run["resourceWindows"][1]["positionMs"]=10000
        run["resourceWindows"][0]["samples"][-1]["dropped"]=0
        with self.assertRaises(ValueError):
            audit(run)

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

    def test_sustained_pairs_do_not_invent_thermal_or_energy_deltas(self):
        from copy import deepcopy
        for mode in ("ENDURANCE", "RACE"):
            a = fixture()
            row = a["resourceWindows"][1]
            a.update(workload=mode, order=[4], resourceWindows=[row], tv=False, layout="MAIN",
                     mapMode="TRACK", tower=True, thermalAdaptation=False, initialPositionMs=0,
                     inputChannels=list(range(4)), replayDurationMs=1805000)
            row.update(positionMs=0, requestedMs=1800000)
            row["samples"] = [dict(row["samples"][0], elapsedMs=i*5000, processCpuMs=i*5000,
                                   frames=i*120, thermalStatus=0, energyNwh=500000-i*120, dropped=0)
                              for i in range(361)]
            row["metrics"].update(renderedFrames=43200, wallMs=1800000,
                                  batteryNwhPerFrame=1, batteryNwhPerMinute=1440)
            b = deepcopy(a)
            b["apkSha256"] = "new"
            target = b["resourceWindows"][0]
            target["samples"][-1].update(thermalStatus=3, dropped=7)
            pair = compare(a,b)
            self.assertEqual(pair["candidateTelemetry"]["firstSevereMs"],1800000)
            delta = pair["candidateMinusControl"][0]
            self.assertIsNone(delta["firstSevereMs"])
            self.assertEqual(delta["dropped"],7)
            self.assertEqual(delta["batteryNwhPerMinute"],0)
            target["metrics"]["batteryNwhPerMinute"] = 99
            with self.assertRaises(ValueError):
                compare(a,b)

    def test_steady_rejects_a_change_of_rust_authority(self):
        report=fixture()
        for row in report["resourceWindows"]:
            for sample in row["samples"]:
                sample["owners"]["rustSelectionEnabled"]=True
        audit(report)
        report["resourceWindows"][0]["samples"][3]["owners"]["rustSelectionEnabled"]=False
        with self.assertRaises(ValueError):
            audit(report)

    def test_steady_owner_and_counter_evidence(self):
        for key,value in (("hostGeneration",8),("audioTracks",2),("audioDecoders",2),
                          ("radio",True),("cast",True),("externalDisplay",True),
                          ("selection",True),("videoDecoders",True)):
            report=fixture()
            report["resourceWindows"][0]["samples"][3]["owners"][key]=value
            with self.subTest(key=key), self.assertRaises(ValueError):
                audit(report)
        report=fixture()
        report["resourceWindows"][0]["metrics"]["resourceScreen"]="OVER_LIMIT"
        with self.assertRaises(ValueError):
            audit(report)

    def test_avc_standbys_separate_player_owners_and_descriptors(self):
        report = fixture()
        for row in report["resourceWindows"]:
            if row["feeds"] == 1:
                continue
            row.update(frameSource="AVC_MOVING_TEXTURE", avcGeneration=12)
            for sample in row["samples"]:
                sample.update(parkedAvcPlayers=2, avcDescriptors=row["feeds"] - 3, avcGaps=4, dropped=0)
                sample["owners"]["localPlayers"] = 3
        result = audit(report)["windowTelemetry"]
        self.assertEqual("MEDIA3_OUTPUT", result[0]["frameSource"])
        self.assertEqual("AVC_MOVING_TEXTURE", result[1]["frameSource"])
        self.assertEqual(1, result[1]["avcDescriptors"])
        self.assertEqual(5, result[2]["avcDescriptors"])
        self.assertEqual(2, result[2]["parkedAvcPlayers"])
        row = report["resourceWindows"][2]
        sample = row["samples"][1]
        for target, key, invalid in ((row, "avcGeneration", 0), (row, "frameSource", "MEDIA3_OUTPUT"),
                                     (sample, "avcDescriptors", 4), (sample, "parkedAvcPlayers", True),
                                     (sample, "avcGaps", 5), (sample, "dropped", 1),
                                     (sample["owners"], "localPlayers", 8), (sample["owners"], "videoDecoders", 2)):
            old = target[key]
            target[key] = invalid
            with self.subTest(key=key), self.assertRaises(ValueError):
                audit(report)
            target[key] = old
        for point in row["samples"]:
            point["avcDescriptors"] = 4
        with self.assertRaises(ValueError):
            audit(report)

    def test_cycle_measurements_match_distinct_edits_and_isolate_growth(self):
        from a4_resources import OWNER_COUNTERS
        report=fixture()
        owners=report["resourceWindows"][0]["samples"][0]["owners"]
        rows=[dict(cycle=i,owners=owners,selectionTrace=i*2) for i in range(101)]
        for i,row in enumerate(rows):
            if i:
                row["addTrace"]=i*2-1
            if i%5==0:
                row["device"]=dict(elapsedMs=1000*i,pssKiB=100000 + (5000 if i==60 else 0))
                row["memoryOwners"]=dict.fromkeys(OWNER_COUNTERS,0)
        report.update(workload="CYCLES",cycleEvidenceVersion=1,completedCycles=100,resourceWindows=rows)
        self.assertEqual("OBSERVED",audit(report)["cycleOwnership"])
        owners["selection"]=True
        self.assertEqual("REVIEW",audit(report)["cycleOwnership"])
        owners["rustSelectionEnabled"]=True
        with self.assertRaises(ValueError):
            audit(report)
        owners["selection"]=False
        self.assertTrue(audit(report)["rustSelectionEnabled"])
        for row in rows[::5]:
            row["memoryOwners"]["allocatorUsedBytes"]=row["cycle"]*4096
        rows[-1]["memoryOwners"].update(graphicsPending=1,allocatorFailures=1)
        result=audit(report)
        self.assertEqual(["allocatorUsedBytes"],result["risingSeries"])
        self.assertEqual(4096,result["ownerSeries"]["allocatorUsedBytes"]["perCycle"])
        self.assertEqual(["allocatorFailures","graphicsPending"],result["retirementFlags"])
        self.assertEqual("REVIEW",result["cycleOwnership"])
        from a4_resources import AVC_COUNTERS
        self.assertNotIn("AVC_DIRECTOwnedBytes", result["ownerSeries"])
        for row in rows[::5]:
            row["memoryOwners"].update(dict.fromkeys(AVC_COUNTERS, 0))
            row["memoryOwners"]["AVC_DIRECTOwnedBytes"] = row["cycle"] * 128
        result = audit(report)
        self.assertIn("AVC_DIRECTOwnedBytes", result["risingSeries"])
        self.assertEqual(128, result["ownerSeries"]["AVC_DIRECTOwnedBytes"]["perCycle"])
        rows[0]["memoryOwners"]["AVC_TEXTURE_PAYLOADPinnedBytes"] = 1
        with self.assertRaises(ValueError):
            audit(report)
        del rows[0]["memoryOwners"]["AVC_TEXTURE_PAYLOADPinnedBytes"]
        with self.assertRaises(ValueError):
            audit(report)
        rows[0]["memoryOwners"]["AVC_TEXTURE_PAYLOADPinnedBytes"] = 0
        for target,field,value in [(rows[88],"addTrace",176),(rows[3],"selectionTrace",5),
                (rows[40]["device"],"elapsedMs",35000),(rows[45]["memoryOwners"],"decoderTextures",False),
                (rows[50]["memoryOwners"],"graphicsFailures",2),(rows[25]["memoryOwners"],"SIDECARPinnedBytes",1)]:
            old=target[field]
            target[field]=value
            with self.subTest(field=field),self.assertRaises(ValueError):
                audit(report)
            target[field]=old
        del report["cycleEvidenceVersion"]
        with self.assertRaises(ValueError):
            audit(report)

    def test_retirement(self):
        report=fixture()
        report.update(workload='CYCLES',completedCycles=100,resourceWindows=[
            dict(cycle=i,owners=dict(videoDecoders=1,localPlayers=1,audioTracks=1,audioDecoders=1,
                                    hostGeneration=7,cast=False,radio=False,externalDisplay=False,selection=False),
                 device=dict(pssKiB=100000+i)) for i in range(101)])
        self.assertEqual(audit(report)['settledDeltaKiB'],90)
        self.assertEqual(audit(report)['cycleOwnership'],'UNVERIFIED_LEGACY')
        report['resourceWindows'][19]['owners']['localPlayers']=2
        with self.assertRaises(ValueError):
            audit(report)
