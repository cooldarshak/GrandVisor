import json
import unittest
from plan_j_physical import audit


class PhysicalLogTest(unittest.TestCase):
    def fixture(self, fallback=False, missing=False):
        lines = []
        for i, t in enumerate(range(0, 120001, 2000)):
            if missing and i == 3:
                continue
            lines.append("PLAN_J_BATTERY_SAMPLE " + json.dumps(dict(
                schema=1, captureId="run", index=i, elapsedMs=t, plugged=0, batteryStatus=3,
                energyNWh=200000000-round(t*100000000/120000))))
        for t in range(0, 120001, 1000):
            status = "FALLBACK_OR_INCONCLUSIVE" if fallback and t == 60000 else "ACTIVATED"
            lines.append(f"PLAN_J_SCENE generation=1 requested=J-MOB-02 status={status} scope=map requestedScope=map feeds=1 speed=1.0 playing=true chrome=false captureId=run uptimeMs={t}")
        for t in range(0,120001,2000):
            lines.append("PLAN_J_PLAYBACK "+json.dumps(dict(captureId="run",elapsedMs=t,model="SM-S908E",sdk=34,abi="arm64-v8a",playing=True,cast=False,speed=1,positionMs=t,decoderCount=1,feeds=[dict(actualWidth=1920,actualHeight=1080)])))
        for t in range(0,120001,10000):
            lines.append(f"GC_PROCESS_MEMORY uptimeMs={t} pssKiB=100000 planJCaptureId=run")
        lines.append("PLAN_J_BATTERY_SUMMARY " + json.dumps(dict(
            schema=1, captureId="run", durationMs=120000, sampleCount=61, sealed=True,
            dropped=0, status="QUALIFIED_GAUGE_WINDOW", selectedSource="ENERGY_COUNTER",
            selectedMWh=100.0, averageMW=3000.0,
            energyCounter=dict(value=100.0, unit="mWh", validMs=120000, reason="QUALIFIED"))))
        return lines

    def test_good_is_screen_only(self):
        self.assertEqual(audit(self.fixture())["captures"][0]["status"], "GAUGE_AND_SCENE_SCREEN_ONLY")

    def test_unavailable_battery_can_screen_but_not_rank_power(self):
        lines=self.fixture()
        seal=json.loads(lines[-1].split(" ",1)[1]);seal.update(status="INCONCLUSIVE",selectedMWh=None,averageMW=None,selectedSource="UNAVAILABLE")
        lines[-1]="PLAN_J_BATTERY_SUMMARY "+json.dumps(seal)
        result=audit(lines)["captures"][0]
        self.assertTrue(result["screenQualified"])
        self.assertEqual(result["status"],"INCONCLUSIVE")
    def test_vendor_current_unit_disagreement_blocks_energy_not_screen(self):
        lines=self.fixture()
        for i,line in enumerate(lines):
            if line.startswith("PLAN_J_BATTERY_SAMPLE "):
                row=json.loads(line.split(" ",1)[1])
                row.update(chargeUAh=3000000-round(row["elapsedMs"]*25000/120000),voltageMV=4000,currentUA=-750)
                lines[i]="PLAN_J_BATTERY_SAMPLE "+json.dumps(row)
        result=audit(lines)["captures"][0]
        self.assertTrue(result["screenQualified"])
        self.assertIn("BATTERY_GAUGE_DISAGREEMENT",result["issues"])
        self.assertEqual(result["status"],"INCONCLUSIVE")
    def test_stage_and_memory_are_not_scanout_or_additive(self):
        lines=self.fixture()
        for t in range(5000,120001,5000):
            lines.append(f"PLAN_J_VIDEO_STAGE captureId=run uptimeMs={t} intervalMs=5000 owner=1 epoch=2 route=SURFACE latched=250 uniqueSubmits=249 maxGapMs=30 callbackGaps=0 duplicateDraws=1 unavailableDraws=0 timestampRegressions=0")
        result=audit(lines)["captures"][0]
        self.assertTrue(result["videoStage"]["qualified"])
        self.assertEqual(result["videoStage"]["uniqueSubmits"],24*249)
        self.assertEqual(result["videoStage"]["physicalPresentation"],"UNKNOWN")
        self.assertIsNone(result["memoryCategories"]["rssKiB"])
        self.assertIsNone(result["playbackEvents"]["rebufferMs"])
    def test_fallback_rejected(self):
        self.assertIn("RENDERER_NOT_ACTIVATED", audit(self.fixture(fallback=True))["captures"][0]["issues"])

    def test_missing_sample_rejected(self):
        self.assertIn("MISSING_OR_DUPLICATE_SAMPLES", audit(self.fixture(missing=True))["captures"][0]["issues"])

    def test_no_seal_rejected(self):
        self.assertIn("MISSING_OR_DUPLICATE_SEAL", audit(self.fixture()[:-1])["captures"][0]["issues"])


if __name__ == "__main__":
    unittest.main()
