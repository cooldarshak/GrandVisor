import unittest
from types import SimpleNamespace as S
from plan_a2_simpleperf import summarize

ID = "0123456789abcdef0123456789abcdef"
def symbol(module, name, length=8):
    return S(dso_name=module, symbol_name=name, symbol_len=length)

def sample(pid=50, name="app.grandvisor", time=120, tid=51, thread="GV-gl-map", period=10,
           leaf=None, chain=(), event="cpu-clock"):
    return S(pid=pid, process=name, time=time, tid=tid, thread_comm=thread, period=period,
             leaf=leaf or symbol("/system/lib/libGLES.so","draw"), chain=chain, event=event)

class Report:
    def __init__(self, samples, *, build=ID, cmd="simpleperf record -e cpu-clock --clockid monotonic"):
        self.samples=iter(samples);self.build=build;self.cmd=cmd
    def GetRecordCmd(self):return self.cmd
    def GetNextSample(self):self.current=next(self.samples,None);return self.current
    def GetProcessNameOfCurrentSample(self):return self.current.process
    def GetEventOfCurrentSample(self):return S(name=self.current.event)
    def GetSymbolOfCurrentSample(self):return self.current.leaf
    def GetCallChainOfCurrentSample(self):return S(nr=len(self.current.chain),entries=[S(symbol=s) for s in self.current.chain])
    def GetBuildIdForPath(self,path):return self.build

class SimpleperfTests(unittest.TestCase):
    def analyze(self,*samples,**kwargs):return summarize(Report(samples,**kwargs),50,100,200,ID)
    def test_exact_window_roles_native_and_inclusive_nonadditive(self):
        native=symbol("/data/app/base.apk!/lib/arm64-v8a/libpitwall_g0.so","native_pose")
        result=self.analyze(sample(time=99),sample(time=200),sample(chain=(native,native)),
                            sample(tid=50,period=5),sample(pid=222,name="surfaceflinger"))
        self.assertEqual(result["nativeSamples"],1)
        self.assertEqual(result["roles"]["HUD_GL_MAP"]["samplePeriodNs"],10)
        self.assertEqual(result["roles"]["MAIN"]["samplePeriodNs"],5)
        self.assertEqual(sum(x["samplePeriodNs"] for x in result["roles"]["HUD_GL_MAP"]["leafTop"]),10)
        self.assertEqual(sum(x["samplePeriodNs"] for x in result["roles"]["HUD_GL_MAP"]["inclusiveTopNonAdditive"]),20)
        self.assertEqual(result["nativeBuildId"],ID)
    def test_no_native_is_unknown_not_build_proof(self):
        self.assertIsNone(self.analyze(sample())["nativeBuildId"])
    def test_reject_wrong_owner_scope_and_missing(self):
        for item in (sample(pid=51),sample(name="other"),sample(event="cpu-cycles"),sample(time=500)):
            with self.assertRaises(ValueError):self.analyze(item)
        with self.assertRaises(ValueError):self.analyze(sample(),cmd="simpleperf record -e cpu-cycles --clockid monotonic")
    def test_reject_wrong_native_even_when_non_leaf(self):
        native=symbol("/lib/libpitwall_g0.so","pose")
        with self.assertRaises(ValueError):self.analyze(sample(chain=(native,)),build="ff"*20)
if __name__=="__main__":unittest.main()
