import unittest
from plan_a2_isolated_ui_qualification import startup_fields,meminfo_fields,paired_resource_screen
class IsolatedUiTests(unittest.TestCase):
    def test_startup_and_actual_process_scope(self):
        self.assertEqual(45,startup_fields("Status: ok\nTotalTime: 45\nWaitTime: 60\n")["TotalTime"])
        report="** MEMINFO in pid 123 [app.grandvisor.a2.compose] **\nTOTAL PSS: 80100 TOTAL RSS: 140000"
        self.assertEqual(80100,meminfo_fields(report,123,"app.grandvisor.a2.compose")["pssKiB"])
        for bad in ("Status: timeout\nTotalTime: 1", "Status: ok\n"):
            with self.assertRaises(ValueError):startup_fields(bad)
        with self.assertRaises(ValueError):meminfo_fields(report,124,"app.grandvisor.a2.compose")
        with self.assertRaises(ValueError):meminfo_fields(report,123,"app.grandvisor.a2.slint")


    def test_screen_never_selects_partial_or_unretired_attempts(self):
        from plan_a2_physical_campaign import schedule
        rows=[]
        for pair,arm in schedule(5,3):
            rows.append({"pair":pair,"arm":arm,"result":"OBSERVED_STARTUP_PSS_ONLY",
                         "cleanup":"PROCESS_EXIT_CONFIRMED",
                         "startup":{"TotalTime":100 if arm=="CONTROL" else 70},
                         "medianPssKiB":1000 if arm=="CONTROL" else 990})
        result=paired_resource_screen(rows,5)
        self.assertEqual("PROMISING_RESOURCE_SCREEN_ONLY",result["verdict"])
        self.assertEqual(30,result["medianImprovementPercent"]["startupMs"])
        self.assertEqual("INCOMPLETE",paired_resource_screen(rows[:-1],5)["verdict"])
        rows[0]["cleanup"]="UNVERIFIED"
        self.assertEqual("INCOMPLETE",paired_resource_screen(rows,5)["verdict"])
        rows[0]["cleanup"]="PROCESS_EXIT_CONFIRMED"
        for row in rows:row["startup"]["TotalTime"]=100
        self.assertEqual("NO_20_PERCENT_RESOURCE_SCREEN_GAIN",paired_resource_screen(rows,5)["verdict"])
