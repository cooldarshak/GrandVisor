import unittest
from plan_a31_confirmation import estimate, paired_metrics


def capture(cpu):
    return dict(cadenceStable=True, actualOwnerVerified=True, observerNoisePoints=1.5, samples=[
        dict(processCpuMs=i*cpu, elapsedMs=i*60000, thermalStatus=1, pssKiB=409600,
             batteryPlugged=0, energyNwh=8000000-i*50000) for i in range(3)])


class Confirmation(unittest.TestCase):
    def test_endurance_counts_frozen_intervals_and_keeps_severe_stops_separate(self):
        from plan_a31_confirmation import endurance_window
        data=capture(60000)
        for i,r in enumerate(data["samples"]):
            r.update(renderedFrames=min(i,1)*3000,elapsedMs=i*300000,batteryTemperatureDeciC=300+i)
        data["samples"][-1]["thermalStatus"]=3
        window=endurance_window(data,600000)
        self.assertEqual(600000,window["firstSevereSampleMs"])
        self.assertEqual(0,window["slowestIntervalFps"])
        self.assertAlmostEqual(0.12,window["milliJoulesPerFrame"])
        self.assertAlmostEqual(0.2,window["batteryRiseC"])
        data["samples"][1]["batteryPlugged"]=1
        data["samples"][1]["thermalStatus"]=None
        window=endurance_window(data,600000)
        self.assertFalse(window["thermalCoverage"])
        self.assertIsNone(window["joulesPerMinute"])
        with self.assertRaises(ValueError):
            endurance_window(data,599999)

    def test_endurance_is_bound_to_the_original_pair_and_keeps_partial_stress_data(self):
        import json
        from pathlib import Path
        import tempfile
        from plan_a2_physical_campaign import seal
        from plan_a2_qualification import digest
        from plan_a31_confirmation import analyze
        campaign = seal(dict(appSourceSha="a"*40, apkSha256="b"*64),
                        dict(appSourceSha="c"*40, apkSha256="d"*64), 11, 6)
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)
            rows=[]
            for i,entry in enumerate(campaign["schedule"]):
                if not entry["cell"].startswith("ENDURANCE-"):
                    continue
                f=root/f"endurance-{i}-a31-metrics.json"
                row=dict(entry, **campaign[entry["arm"].lower()], scopeSha256="e"*64,
                         outcome="OBSERVED", captureOrdinal=i,physicalDeviceTag="test-phone",
                         bootEpochTag="boot",startMonotonicNs=i*601_000_000_000,
                         endMonotonicNs=i*601_000_000_000+600_000_000_000)
                data=capture(100000)
                for j,s in enumerate(data["samples"]):
                    s.update(elapsedMs=j*300000,renderedFrames=j*15000)
                f.write_text(json.dumps({**row, **data}))
                rows.append(dict(row, artifacts={f.name:digest(f)}))
                if len(rows)==2:
                    break
            comparison=analyze(campaign,rows,root)["endurance"]["attempts"][0]
            self.assertEqual(50,comparison["CANDIDATE"]["meanFps"])
            self.assertEqual(0,comparison["candidateMinusControl"]["joulesPerMinute"])
            last=json.loads(f.read_text())
            last["samples"][1]["thermalStatus"]=3
            f.write_text(json.dumps(last))
            rows[-1].update(artifacts={f.name:digest(f)},outcome="FAILED")
            stress=analyze(campaign,rows,root)["endurance"]["attempts"][0]
            self.assertEqual("THERMAL_STRESS_ONLY",stress["comparison"])
            self.assertNotIn("candidateMinusControl",stress)
            self.assertEqual(300000,stress[rows[-1]["arm"]]["firstSevereSampleMs"])

    def test_external_tv_meter_cannot_mix_sources_or_replace_missing_samples_with_cpu(self):
        import json
        from pathlib import Path
        import tempfile
        from plan_a2_qualification import digest
        from plan_a31_confirmation import meter_window,endurance_window
        with tempfile.TemporaryDirectory() as d:
            root=Path(d)
            cal=root/"reference.json"
            cal.write_text(json.dumps(dict(meterTag="meter",referenceTag="standard",
                                           meterMilliJoules=900,referenceMilliJoules=1000)))
            raw=root/"meter.json"
            arm=dict(appSourceSha="a"*40,apkSha256="b"*64,physicalDeviceTag="TV",bootEpochTag="boot",
                     scopeSha256="c"*64,arm="CONTROL",cell="TCL",pair=1,
                     startMonotonicNs=10,endMonotonicNs=120000000010)
            data=dict(**arm,scope="WHOLE_DEVICE",meterTag="meter",clock="BOOTTIME",readings=[
                dict(monotonicNs=10,milliJoules=100),dict(monotonicNs=120000000010,milliJoules=108100)])
            raw.write_text(json.dumps(data))
            arm.update(artifacts={raw.name:digest(raw)})
            a=capture(60000)
            for s in a["samples"]:
                s.pop("energyNwh")
            a.update(externalPower=dict(file=raw.name,calibration=cal.name,calibrationSha256=digest(cal)))
            m=meter_window(a,arm,root)
            self.assertEqual(120000,m["milliJoules"])
            self.assertEqual(60,endurance_window(a,120000,m)["joulesPerMinute"])
            self.assertEqual(1000,paired_metrics(a,a,(m,m))["control"]["meanDeviceMw"])
            self.assertEqual("POWER_SOURCE_MISMATCH",paired_metrics(a,a,(None,m))["reason"])
            for change in (dict(physicalDeviceTag="other"),dict(startMonotonicNs=11)):
                with self.assertRaises(ValueError):
                    meter_window(a,dict(arm,**change),root)
            data.update(clock="METER_MONOTONIC",readings=[
                dict(monotonicNs=1000+i,milliJoules=e,bootBeforeNs=t-1,bootAfterNs=t+1)
                for i,(t,e) in enumerate(((5,100),(13,109),(120000000000,108100),(120000000020,108109)))])
            def read():
                raw.write_text(json.dumps(data))
                arm["artifacts"][raw.name]=digest(raw)
                return meter_window(a,arm,root)
            bounded=read()
            self.assertIsNone(bounded["milliJoules"])
            self.assertEqual([119990,120010],bounded["milliJoulesBounds"])
            both=paired_metrics(a,a,(bounded,bounded))
            self.assertIsNone(both["powerDeltaMw"])
            self.assertAlmostEqual(-1/6,both["powerDeltaBoundsMw"][0])
            self.assertAlmostEqual(1/6,both["powerDeltaBoundsMw"][1])
            self.assertIsNone(endurance_window(a,120000,bounded)["joulesPerMinute"])
            self.assertEqual("POWER_SOURCE_MISMATCH",paired_metrics(a,a,(m,bounded))["reason"])
            for index,key,value in ((0,"bootAfterNs",11),(2,"bootBeforeNs",9),
                                    (1,"monotonicNs",1000),(3,"bootAfterNs",None)):
                old=data["readings"][index][key]
                data["readings"][index][key]=value
                with self.assertRaises(ValueError):
                    read()
                data["readings"][index][key]=old
            read()
            cal.write_text("{}")
            with self.assertRaises(ValueError):
                meter_window(a,arm,root)

    def test_power_units_and_missing_energy(self):
        a, b = capture(60000), capture(48000)
        result = paired_metrics(a, b)
        self.assertAlmostEqual(-20, result["cpuRelativePct"])
        self.assertEqual(400, result["control"]["peakPssMiB"])
        self.assertEqual(3, result["candidate"]["meanDeviceMw"])
        a["samples"][1]["batteryPlugged"] = 1
        self.assertIsNone(paired_metrics(a, b)["powerDeltaMw"])

    def test_device_energy_and_temperature_are_independent_of_cpu(self):
        a, b = capture(60000), capture(48000)
        for i, row in enumerate(a["samples"]):
            row.update(renderedFrames=i*3000, batteryTemperatureDeciC=300+i*10)
        result = paired_metrics(a, b)
        self.assertEqual(.06, result["control"]["deviceMilliJoulesPerFrame"])
        self.assertEqual(.18, result["control"]["deviceJoulesPerMinute"])
        self.assertEqual(2, result["control"]["batteryRiseC"])
        self.assertIsNone(result["candidate"]["deviceMilliJoulesPerFrame"])
        self.assertIsNone(result["batteryRiseDeltaC"])

    def test_increment_requires_overlay_off_and_matching_workload(self):
        from plan_a31_confirmation import overlay_contrasts
        cells = {k: dict(device="s22",network="wifi",feeds=4,speed=1,overlays=k) for k in ("MAP","OFF")}
        valid = {k: [dict(workload="same",boot="one",pair=i, order="AB" if i%2 else "BA",
                          **paired_metrics(capture(a),capture(b))) for i in range(6)]
                 for k,a,b in (("MAP",78000,66000),("OFF",60000,54000))}
        summary = overlay_contrasts(valid,cells)["MAP"]
        self.assertTrue(summary["mapCpuTargetObserved"])
        self.assertAlmostEqual(-100/3,summary["relativePct"]["median"])
        valid["OFF"][0]["workload"] = "different"
        self.assertFalse(overlay_contrasts(valid,cells)["MAP"]["mapCpuTargetObserved"])

    def test_all_app_overlay_cost_catches_shift_to_workers_and_requires_all_four_clocks(self):
        from plan_a31_confirmation import overlay_contrasts
        cells={k:dict(device="s22",network="wifi",feeds=4,speed=1,overlays=k) for k in ("MAP","OFF")}
        def trace(cpu):
            return dict(appCpuPct=cpu,cpuLimits=dict(complete=True,usedCpus={
                0:dict(initialKhz=800000,minKhz=800000,maxKhz=800000)}))
        valid={k:[dict(workload="same",boot="one",pair=i,order="AB" if i%2 else "BA",
                       observerCalibration=[True,True],scheduling=[trace(a),trace(b)],
                       **paired_metrics(capture(a*1000),capture(b*1000))) for i in range(6)]
               for k,a,b in (("MAP",78,66),("OFF",60,54))}
        def report():
            return overlay_contrasts(valid,cells)["MAP"]
        self.assertTrue(report()["allApp"]["calibratedMapCpuTargetObserved"])
        for r in valid["MAP"]:
            r["scheduling"][1]["appCpuPct"]+=10
        self.assertTrue(report()["mapCpuTargetObserved"])
        self.assertFalse(report()["allApp"]["calibratedMapCpuTargetObserved"])
        self.assertEqual(4,report()["allApp"]["deltaPoints"]["median"])
        for r in valid["MAP"]:
            r["scheduling"][1]["appCpuPct"]-=10
        valid["OFF"][0]["observerCalibration"][1]=False
        self.assertFalse(report()["allApp"]["calibratedMapCpuTargetObserved"])
        valid["OFF"][0]["observerCalibration"][1]=True
        for t in valid["OFF"][0]["scheduling"]:
            t["cpuLimits"]["usedCpus"][0].update(initialKhz=500000,minKhz=500000,maxKhz=500000)
        self.assertFalse(report()["allApp"]["calibratedMapCpuTargetObserved"])

    def test_off_retains_raw_heat_including_unknown_and_keeps_clock_guards(self):
        for value in (None,-1,0,1,2,3,4,5,6):
            a,b = capture(60000),capture(48000)
            for sample in a["samples"]+b["samples"]:
                sample["thermalPlaybackAdaptation"]=False
            b["samples"][1]["thermalStatus"]=value
            result=paired_metrics(a,b)
            self.assertEqual(value,result["candidate"]["thermal"][1])
            self.assertEqual("MATCHED" if value==1 else "MIXED_OR_UNKNOWN",result["thermalContext"])
            b["samples"][1]["processCpuMs"]=9999999
            self.assertEqual("COUNTER_RESET",paired_metrics(a,b)["reason"])

    def test_drift_thermal_and_timing(self):
        a, b = capture(60000), capture(48000)
        for key, value, reason in [("thermalStatus", 2, "THERMAL_DRIFT"), ("thermalStatus", 3, "THERMAL_STRESS_OR_UNKNOWN"),
                                   ("processCpuMs", 9999999, "COUNTER_RESET"), ("elapsedMs", 59000, "SAMPLING_MISMATCH")]:
            b = capture(48000)
            b["samples"][1][key] = value
            self.assertEqual(reason, paired_metrics(a, b)["reason"])

    def test_app_battery_fields_are_measured_without_overriding_conflicting_receipts(self):
        a, b = capture(60000), capture(48000)
        for i,row in enumerate(b["samples"]):
            row["deviceEvidence"] = dict(batteryPlugged=row.pop("batteryPlugged"))
            row["batteryTemperatureTenthsC"] = 320+i
        result = paired_metrics(a,b)
        self.assertEqual(3,result["candidate"]["meanDeviceMw"])
        self.assertAlmostEqual(.2,result["candidate"]["batteryRiseC"])
        b["samples"][1].update(batteryPlugged=4,batteryTemperatureDeciC=400)
        result = paired_metrics(a,b)
        self.assertIsNone(result["candidate"]["meanDeviceMw"])
        self.assertIsNone(result["candidate"]["batteryRiseC"])

    def test_sample_jitter_uses_each_real_denominator_and_bounds_power(self):
        a, b = capture(60000), capture(48000)
        b["samples"][1]["elapsedMs"] += 46
        b["samples"][2]["elapsedMs"] += 200
        meter = dict(clock="METER_MONOTONIC", calibration="fixture",
                     milliJoules=None, milliJoulesBounds=[117000, 123000])
        candidate = dict(meter, milliJoulesBounds=[99000, 105000])
        r = paired_metrics(a,b,(meter,candidate))
        self.assertEqual(200,r["sampleClockMaxSkewMs"])
        self.assertEqual(120200,r["candidate"]["wallMs"])
        self.assertAlmostEqual(9600000/120200,r["candidate"]["cpuPct"])
        self.assertIsNone(r["powerDeltaMw"])
        self.assertAlmostEqual(1000*(105000/120200-117000/120000),r["powerDeltaUpperMw"])
        b["samples"][2]["elapsedMs"] += 100
        self.assertEqual("SAMPLING_MISMATCH",paired_metrics(a,b)["reason"])

    def test_both_orders_needed_and_bootstrap_repeatable(self):
        rows = [dict(order=order, x=delta) for order in ("AB","BA") for delta in (-10,-11,-12)]
        self.assertNotIn("median", estimate(rows[:-1], "x"))
        self.assertEqual(estimate(rows, "x"), estimate(rows, "x"))
        self.assertEqual(-11, estimate(rows, "x")["median"])
        rows[-1]["x"] = None
        self.assertNotIn("median", estimate(rows, "x"))

    def test_attached_signed_scope_requires_all_six_pairs_and_unique_raw_artifacts(self):
        import json
        import tempfile
        from pathlib import Path
        from plan_a2_physical_campaign import seal
        from plan_a2_qualification import digest
        from plan_a31_confirmation import analyze

        campaign = seal(dict(appSourceSha="a"*40, apkSha256="b"*64),
                        dict(appSourceSha="c"*40, apkSha256="d"*64), 11, 6)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            receipts = []
            for i, entry in enumerate(campaign["schedule"][:12]):
                file = root / f"sample-{i}-a31-metrics.json"
                row = dict(entry, **campaign[entry["arm"].lower()], scopeSha256="e"*64,
                           outcome="OBSERVED", captureOrdinal=i, physicalDeviceTag="test-phone",
                           bootEpochTag="boot", startMonotonicNs=i*121_000_000_000,
                           endMonotonicNs=i*121_000_000_000+120_000_000_000)
                file.write_text(json.dumps({**row, **capture(60000 if entry["arm"] == "CONTROL" else 48000)}))
                receipts.append(dict(row, artifacts={file.name: digest(file)}))
            report = analyze(campaign, receipts, root)
            cell = receipts[0]["cell"]
            self.assertTrue(report["steadyCells"][cell]["cpuResourceThresholds"])
            self.assertFalse(report["steadyCells"][cell]["calibratedResourceThresholds"])
            self.assertFalse(report["steadyCells"][cell]["allAppCalibratedResourceThresholds"])
            missing=analyze(campaign,receipts,root,processor=Path("unused"))
            self.assertEqual(6,missing["excludedPairs"]["INCOMPLETE_SCHEDULER_TRACE"])
            self.assertNotIn(cell,missing["steadyCells"])
            self.assertEqual("PENDING", report["physicalAcceptance"])
            partial = analyze(campaign, receipts[:-1], root)
            self.assertFalse(partial["steadyCells"][cell]["cpuResourceThresholds"])
            stale=json.loads(file.read_text())
            stale["appSourceSha"]="0"*40
            file.write_text(json.dumps(stale))
            receipts[-1]["artifacts"][file.name]=digest(file)
            changed=analyze(campaign,receipts,root)
            self.assertEqual(1,changed["excludedPairs"]["MISSING_OR_MISMATCHED_METRIC_ARTIFACT"])
            file.write_text("{}")
            with self.assertRaises(ValueError):
                analyze(campaign, receipts, root)
