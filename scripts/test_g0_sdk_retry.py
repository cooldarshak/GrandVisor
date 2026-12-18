import unittest
from subprocess import CalledProcessError
from run_g0_emulator_worker import install_sdk
class SdkRetryTest(unittest.TestCase):
    def test_transient_download_retries_then_succeeds(self):
        calls=[]
        def runner(args,env,timeout):
            calls.append(args)
            if len(calls)==1:raise CalledProcessError(1,args)
        install_sdk(["emulator","system-images;android-31;android-tv;x86"],{},runner,lambda _:None)
        self.assertEqual(len(calls),2)
        self.assertEqual(calls[0],calls[1])
    def test_persistent_error_still_fails(self):
        calls=[]
        def runner(args,env,timeout):
            calls.append(args);raise CalledProcessError(1,args)
        with self.assertRaises(CalledProcessError):
            install_sdk(["emulator"],{},runner,lambda _:None)
        self.assertEqual(len(calls),3)
if __name__=="__main__":unittest.main()
