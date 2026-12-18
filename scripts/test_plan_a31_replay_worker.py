"""Crash a child fixture while it holds the production player journal lock."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


@unittest.skipUnless(shutil.which("javac") and shutil.which("java"),"JDK required")
class WorkerLease(unittest.TestCase):
    def test_live_worker_is_exclusive_and_kernel_retires_owner_after_exit(self):
        source=Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor/ReplayWorkerLease.java"
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)
            driver=root/"Owner.java"
            driver.write_text("""
package app.grandvisor;
import java.io.File;
import java.util.concurrent.TimeUnit;
public class Owner {
    public static void main(String[] args) throws Exception {
        try (ReplayWorkerLease owner=ReplayWorkerLease.acquire(new File(args[0]))) {
            if (args.length==2) {
                if (owner==null) throw new AssertionError("missing owner");
                System.out.println("held");
                System.out.flush();
                System.in.read();
                Runtime.getRuntime().halt(37); // Only this fixture process. No finally.
            }
            System.out.println(owner==null ? "busy" : "free");
        }
    }
}
""")
            subprocess.run(["javac","-proc:none","-d",directory,str(source),str(driver)],check=True,timeout=30)
            cmd=["java","-cp",directory,"app.grandvisor.Owner",directory]
            def state():
                return subprocess.check_output(cmd,text=True,timeout=15).strip()
            with subprocess.Popen(cmd+["hold"],text=True,stdin=subprocess.PIPE,stdout=subprocess.PIPE) as child:
                try:
                    self.assertEqual(child.stdout.readline().strip(),"held")
                    self.assertEqual(state(),"busy")
                    child.communicate("x",timeout=15)
                    self.assertEqual(child.returncode,37)
                finally:
                    if child.poll() is None:
                        child.kill()
                    child.wait(timeout=10)
            self.assertEqual(state(),"free")

    def test_isolated_worker_failsafe_releases_lease_at_each_stalled_phase(self):
        """Use actual phase budgets and locks, with simulated elapsed time and a blocked writer."""
        import re
        app=Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor"
        activity=(app/"PlanA23ReplayProbeActivity.java").read_text()
        phases=[("SETUP",20000)]
        calls=re.findall(r'(?<![\w.])phase\(([^;\n]+?),\s*([\d_]+)\);',activity)
        for expr,budget in calls:
            labels=re.findall('"([^"]+)"',expr.split("+(i+1)")[0])
            self.assertTrue(labels,expr)
            phases.extend((label.strip(),int(budget)) for label in labels)
        self.assertIn(("Waiting for output surface",15000),phases)
        self.assertIn(("Retiring output",10000),phases)
        self.assertGreaterEqual(len(phases),26)
        phases.extend([("EXPORT",10000),("INTERRUPTED_EXPORT",3000)])
        with tempfile.TemporaryDirectory() as directory:
            driver=Path(directory)/"Stalled.java"
            driver.write_text("""
package app.grandvisor;
import app.grandvisor.probe.WorkerFailsafe;
import java.io.File;
import java.util.concurrent.atomic.AtomicLong;
public class Stalled {
    public static void main(String[] args) throws Exception {
        try (ReplayWorkerLease lease=ReplayWorkerLease.acquire(new File(args[0]))) {
            if (lease==null) throw new AssertionError("prior worker still owns journal");
            if (args.length==1) return;
            AtomicLong now=new AtomicLong(1);
            ReplayPhaseDeadline phase=new ReplayPhaseDeadline();
            long budget=Long.parseLong(args[2]);
            if (!phase.enter(args[1],1,budget)) throw new AssertionError();
            WorkerFailsafe guard=new WorkerFailsafe(now::get,phase::deadlineMs,()->Runtime.getRuntime().halt(43));
            boolean exporting=args[1].endsWith("EXPORT");
            if (exporting) guard.terminal(budget);
            synchronized (phase) {
                // No monitor, UI callback or finally can run to release the lease.
                guard.start();
                now.set(1+budget+(exporting?0:3000));
                Thread.sleep(8000);
                throw new AssertionError("retirement blocked on journal");
            }
        }
    }
}
""")
            command=["java","-Xms8m","-Xmx48m","-XX:ActiveProcessorCount=1","-cp",directory,
                     "app.grandvisor.Stalled",directory]
            subprocess.run(["javac","-proc:none","-d",directory,str(app/"ReplayWorkerLease.java"),
                            str(app/"ReplayPhaseDeadline.java"),str(app/"probe/WorkerFailsafe.java"),str(driver)],
                           check=True,timeout=30)
            for name,budget in phases:
                with self.subTest(stage=name):
                    child=subprocess.run(command+[name,str(budget)],capture_output=True,text=True,timeout=15)
                    self.assertEqual(child.returncode,43,child.stderr)
            subprocess.run(command,check=True,timeout=15)
