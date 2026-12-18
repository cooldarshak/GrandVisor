"""Inject one defect into identical app, physical confirmation and endurance records."""
from copy import deepcopy
import unittest

from plan_a31_confirmation import paired_metrics, endurance_window
from plan_a31_evidence import pair_report, retirement_memory
from plan_a31_player import evaluate
from test_plan_a31_confirmation import capture
from test_plan_a31_evidence import fixture
from test_plan_a31_player import pair, MATCH


def window():
    data = capture(66000)
    for i, row in enumerate(data["samples"]):
        process = dict(pid=1, self=True, startTicks=7, cpuTicks=i*6600, pssKiB=row["pssKiB"])
        row.update(renderedFrames=i*3000, thermalPlaybackAdaptation=True, thermalPolicyGenerationNs=7,
                   actualOwner="native", clockDomain="BOOTTIME", bootEpochTag="boot1", workloadSha256="e"*64,
                   batteryTemperatureTenthsC=300+i,
                   deviceEvidence=dict(batteryPlugged=0, processInventory=dict(ticksPerSecond=100, processes=[process])))
    return data


def screen(candidate):
    raw = fixture()
    for row, data in zip(raw["cells"], [candidate, window()]):
        row.update(systemSamples=data["samples"], cpuMs=132000, cpuObservationMs=120000)
    return pair_report(raw, "MAP_POSE_1")


class CrossMetrics(unittest.TestCase):
    def test_identical_samples_and_one_fault_at_a_time(self):
        clean = window()
        self.assertEqual(110, screen(clean)["arms"][0]["cpuPct"])
        self.assertEqual(110, paired_metrics(window(),clean)["candidate"]["cpuPct"])
        self.assertEqual(50, endurance_window(clean,120000)["meanFps"])
        for path, value in [
                ("clockDomain","MONOTONIC"), ("bootEpochTag","boot2"), ("actualOwner","fallback"),
                ("workloadSha256","a"*64), ("thermalPolicyGenerationNs",8),
                ("thermalPlaybackAdaptation",False), ("elapsedMs",0), ("processCpuMs",132001),
                ("renderedFrames",6001), ("pssKiB",True), ("pssKiB",0),
                ("inventory.ticksPerSecond",1000), ("process.startTicks",8), ("process.pid",2),
                ("process.self",False), ("process.cpuTicks",13201), ("process.pssKiB",1)]:
            with self.subTest(path=path, value=value):
                data = deepcopy(clean)
                middle = data["samples"][1]
                inventory = middle["deviceEvidence"]["processInventory"]
                target = {"process":inventory["processes"][0], "inventory":inventory}.get(path.split(".")[0],middle)
                target[path.split(".")[-1]] = value
                self.assertEqual("UNVERIFIED",screen(data)["screen"])
                self.assertIn("reason",paired_metrics(clean,data))
                with self.assertRaises(ValueError):
                    endurance_window(data,120000)

    def test_sensor_conflicts_do_not_create_a_power_win_or_invalidate_cpu(self):
        for key, value in (("batteryPlugged",True),("batteryPlugged",1),("energyNwh",None),
                           ("energyNwh",9000000),("batteryTemperatureDeciC",444)):
            with self.subTest(sensor=key):
                data = window()
                data["samples"][1][key] = value
                short = screen(data)
                long = paired_metrics(window(),data)
                endurance = endurance_window(data,120000)
                self.assertEqual("PAIRED_SCREEN_ONLY",short["screen"])
                self.assertEqual(110,long["candidate"]["cpuPct"])
                if key == "batteryTemperatureDeciC":
                    for result in (short["arms"][0],long["candidate"],endurance):
                        self.assertIsNone(result["batteryRiseC"])
                else:
                    self.assertIsNone(short["arms"][0]["deviceDischargeMWh"])
                    self.assertIsNone(long["candidate"]["meanDeviceMw"])
                    self.assertIsNone(endurance["joulesPerMinute"])

    def test_non_additive_memory_and_retirement_coverage(self):
        data = window()
        rows = data["samples"]
        for i, row in enumerate(rows):
            row["deviceEvidence"].update(javaHeapPssKiB=1024, nativeHeapPssKiB=2048, graphicsPssKiB=1024*i)
        def check(graphics):
            short = screen(data)["arms"][0]
            long = paired_metrics(window(),data)["candidate"]
            for report in (short,long):
                self.assertEqual(400,report["peakPssMiB"])
                self.assertEqual(dict(javaHeapPssMiB=1,nativeHeapPssMiB=2,graphicsPssMiB=graphics),
                                 report["componentPeaks"])
        check(2)
        for bad in (None, True, -1, 500000):
            rows[1]["deviceEvidence"]["graphicsPssKiB"] = bad
            check(None)
        report = dict(singleFeedRetirement=dict(afterRestore=rows[0],afterTenSecondObservation=rows[-1]))
        rows[-1]["pssKiB"] = 350*1024
        process = rows[-1]["deviceEvidence"]["processInventory"]["processes"][0]
        process["pssKiB"] = rows[-1]["pssKiB"]
        self.assertEqual(-50,retirement_memory(report)["deltaMiB"])
        rows[-1]["elapsedMs"] = 9999
        self.assertEqual("SHORT_OBSERVATION",retirement_memory(report)["status"])
        rows[-1]["elapsedMs"] = 10000
        process["startTicks"] += 1
        self.assertNotIn("deltaMiB",retirement_memory(report))

    def test_switch_matrix_across_all_temperature_classes(self):
        for enabled in (True,False):
            for raw in range(-1,7):
                with self.subTest(enabled=enabled,raw=raw):
                    a,b = window(),window()
                    rows = pair()
                    for r in rows:
                        r.update(thermalPlaybackAdaptation=enabled,thermalStart=raw,thermalEnd=raw)
                    for r in a["samples"] + b["samples"]:
                        r.update(thermalPlaybackAdaptation=enabled,thermalStatus=raw)
                    report = fixture()
                    for cell in report["cells"]:
                        cell["systemSamples"] = a["samples"]
                    allowed = not enabled or raw in (0,1,2)
                    self.assertEqual(allowed, "reason" not in paired_metrics(a,b))
                    self.assertEqual(allowed, pair_report(report,"MAP_POSE_1")["screen"] == "PAIRED_SCREEN_ONLY")
                    self.assertEqual(allowed, evaluate(rows,MATCH,"primary") is None)
