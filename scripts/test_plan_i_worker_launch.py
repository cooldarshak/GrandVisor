"""Regression for the emulator-runner action's line-by-line script contract."""
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path
import plan_i_reuse as reuse

ROOT=Path(__file__).resolve().parents[1]
WF=(ROOT/reuse.WORKFLOW).read_text()
STAGES=("priority_tv","priority_phone","breadth","repeat","endurance")
SCRIPT=ROOT/"scripts/run_plan_i_worker.sh"

class WorkerLaunchTests(unittest.TestCase):
    def test_every_action_input_is_one_complete_shell_command(self):
        for stage in STAGES:
            block=reuse.job_text(WF,"campaign_"+stage)
            scripts=re.findall(r"^          script: (.+)$",block,re.M)
            self.assertEqual(1,len(scripts),stage)
            command=scripts[0]
            self.assertTrue(command.startswith("bash scripts/run_plan_i_worker.sh "),stage)
            self.assertIn(' "$PLAN_JOB" '+stage+' "$RUNNER_TEMP/plan-i-raw" ',command)
            # Substitute Actions expressions before invoking the exact one-line
            # shell parser, which is what android-emulator-runner does.
            for mode in ("campaign-tranche","campaign-pilot","campaign"):
                line=re.sub(r"\$\{\{ inputs\.plan_i_phase \}\}",mode,command)
                line=re.sub(r"\$\{\{ \(needs\.campaign_validate\.outputs\.measured_source \|\| github\.sha\) \}\}","a"*40,line)
                self.assertNotIn("${{",line)
                self.assertEqual(0,subprocess.run(["sh","-n","-c",line],capture_output=True).returncode)
        self.assertEqual(0,subprocess.run(["bash","-n",str(SCRIPT)]).returncode)

    def test_wrapper_routes_all_stages_and_preserves_original_source_and_status(self):
        with tempfile.TemporaryDirectory() as d:
            base=Path(d);selection=base/"with spaces.json";selection.touch()
            bundle=base/"g0 stage.gpg";bundle.touch()
            fake=base/"python3";fake.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\nexit "$FAKE_RC"\n')
            fake.chmod(0o755)
            out=base/"raw evidence";source="a"*40
            for mode in ("campaign-tranche","campaign-pilot","campaign"):
                for stage in STAGES:
                    for rc in (0,7):
                        env=dict(os.environ,PATH=str(base)+os.pathsep+os.environ["PATH"],FAKE_RC=str(rc))
                        args=[mode,str(selection),"worker",stage,str(out),source,str(bundle)]
                        p=subprocess.run(["bash",str(SCRIPT),*args],env=env,text=True,capture_output=True)
                        self.assertEqual(rc,p.returncode,p.stderr)
                        target="plan_i_tranche.py" if mode=="campaign-tranche" else "plan_i_campaign.py"
                        self.assertEqual([str(ROOT/"scripts"/target),"run",*args[1:]],p.stdout.splitlines())
                        self.assertIn("qualification=LAUNCH_DIAGNOSTIC_ONLY",(out/"worker-launch.txt").read_text())
            for i,value in ((0,"none"),(3,"unknown"),(5,"HEAD"),(1,"missing.json")):
                args=["campaign-tranche",str(selection),"worker","breadth",str(out),source,str(bundle)]
                args[i]=value
                p=subprocess.run(["bash",str(SCRIPT),*args],env=env,text=True,capture_output=True)
                self.assertEqual(2,p.returncode)
                self.assertEqual("",p.stdout)

if __name__=="__main__":unittest.main()
