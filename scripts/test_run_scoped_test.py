from pathlib import Path
import json
import subprocess
import sys
import unittest


@unittest.skipUnless(sys.platform.startswith("linux"), "Linux only")
class ScopedCommand(unittest.TestCase):
    def call(self,*argv):
        return subprocess.run([sys.executable,str(Path(__file__).with_name("run_scoped_test.py")),*argv],
                              text=True,capture_output=True,timeout=10)

    def test_adopted_processes_collected_before_command_finishes(self):
        result=self.call(sys.executable,"-c","""
import os,time,sys
for _ in range(6):
    reader,writer=os.pipe()
    child=os.fork()
    if child==0:
        os.close(reader)
        grandchild=os.fork()
        if grandchild==0:
            os._exit(0)
        os.write(writer,str(grandchild).encode())
        os._exit(0)
    os.close(writer)
    os.waitpid(child,0)
    pid=int(os.read(reader,100))
    os.close(reader)
    end=time.monotonic()+1
    while os.path.exists(f"/proc/{pid}") and time.monotonic()<end:
        time.sleep(0.005)
    assert not os.path.exists(f"/proc/{pid}")
sys.exit(7)
""")
        self.assertEqual(7,result.returncode,result.stderr)
        self.assertEqual({"adoptedChildrenCollected":6,"directExit":7},json.loads(result.stderr))

    def test_no_shell_interpretation_and_no_false_green(self):
        result=self.call(sys.executable,"-c","import sys;print(sys.argv[1])","$HOME *")
        self.assertEqual(0,result.returncode)
        self.assertEqual("$HOME *",result.stdout.strip())
        self.assertEqual(127,self.call("/no/such/test-command").returncode)
