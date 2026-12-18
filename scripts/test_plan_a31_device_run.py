import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import zipfile

import plan_a31_device_run as runner


class Device:
    taps = 0
    def process(self):
        return 102

    def apk(self):
        return "a"*64

    def files(self):
        return set()

    def shell(self, *args):
        if args[0] == "uiautomator":
            return '<hierarchy><node package="app.grandvisor" enabled="true" bounds="[20,40][120,60]" text="Run remaining benchmark tests"/></hierarchy>'
        if args[0] == "dumpsys":
            return "mCurrentFocus=Window{ff u0 app.grandvisor/.MainActivity}"
        if args == ("input","tap","70","50"):
            self.taps += 1
        else:
            raise AssertionError(args)

    def journal(self,action):
        if not self.taps:
            return {}
        return dict(events=[dict(request="one",action=action,tapElapsedMs=2,eventElapsedMs=3,
                                 phase=p) for p in ("CHECKING","BLOCKED")])


class DeviceRun(unittest.TestCase):
    def test_refusal_is_terminal_and_never_triggers_a_second_tap(self):
        device = Device()
        result = runner.run(device,"REMAINING",None,[])
        self.assertEqual(1,device.taps)
        self.assertEqual("BLOCKED",result["launch"]["state"])
        self.assertFalse(result["publicationAndExit"])
        with self.assertRaises(ValueError):
            runner.run(device,"COMPLETE",None,[])
        self.assertEqual(1,device.taps)

    def test_tv_launch_sends_one_dpad_center_to_the_focused_action(self):
        device = Device()
        inputs = []

        def shell(*args):
            if args[0] == "uiautomator":
                return (Device.shell(device, *args).replace('enabled="true"', 'enabled="true" focused="true"')
                        .replace(runner.LABELS["REMAINING"], runner.LABELS["QUALIFICATION_REMAINING"]))
            if args[0] == "input":
                inputs.append(args)
                device.taps += 1
                return ""
            return Device.shell(device, *args)

        device.shell = shell
        result = runner.run(device, "QUALIFICATION_REMAINING", None, [], dpad=True, expected_apk_sha256="a" * 64)
        self.assertEqual([("input", "keyevent", "KEYCODE_DPAD_CENTER")], inputs)
        self.assertEqual("BLOCKED", result["launch"]["state"])

    def test_tv_launch_refuses_wrong_disabled_or_ambiguous_focus(self):
        for xml in (
            '<node package="app.grandvisor" enabled="true" focused="false" '
            'bounds="[20,40][120,60]" text="Run remaining benchmark tests"/>',
            '<node package="app.grandvisor" enabled="false" focused="true" '
            'bounds="[20,40][120,60]" text="Run remaining benchmark tests"/>',
            '<node package="app.grandvisor" enabled="true" focused="true" '
            'bounds="[20,40][120,60]" text="Run remaining benchmark tests"/>'
            '<node package="app.grandvisor" enabled="true" focused="true" '
            'bounds="[20,60][120,80]" text="Run complete Plan A2.6 benchmark (20 min)"/>',
            '<node package="app.grandvisor" enabled="true" focused="false" '
            'bounds="[20,40][120,60]" text="Run remaining benchmark tests"/>'
            '<node package="app.grandvisor" enabled="true" focused="true" '
            'bounds="[20,60][120,80]" text="Run complete Plan A2.6 benchmark (20 min)"/>',
        ):
            with self.subTest(xml=xml):
                device = Device()

                def shell(*args):
                    if args[0] == "uiautomator":
                        return f"<hierarchy>{xml}</hierarchy>"
                    return Device.shell(device, *args)

                device.shell = shell
                with self.assertRaisesRegex(ValueError, "Focus the requested"):
                    runner.run(device, "REMAINING", None, [], dpad=True)
                self.assertEqual(0, device.taps)

    def test_unexpected_installed_apk_refuses_before_any_device_input(self):
        device = Device()
        with patch.object(device, "shell") as shell, patch.object(device, "journal") as journal:
            with self.assertRaisesRegex(ValueError, "differs from the requested candidate"):
                runner.run(device, "REMAINING", None, [], expected_apk_sha256="b" * 64)
            with self.assertRaisesRegex(ValueError, "64 lowercase hexadecimal"):
                runner.run(device, "REMAINING", None, [], expected_apk_sha256="not-a-digest")
            shell.assert_not_called()
            journal.assert_not_called()

    def test_player_requires_fresh_token_same_package_and_released_surface(self):
        device=Device()
        before=dict(token="previous")
        after=dict(token="current",result="COMPLETE_WITH_UNVERIFIED_PAIRS",apkSha256=device.apk(),
                   sourceSha="b"*40,sampleSha256="c"*64,surfaceReleased=True,
                   scope="AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP")
        def shell(*args):
            if args[0]=="uiautomator":
                return Device.shell(device,*args).replace(runner.LABELS["REMAINING"],runner.LABELS["PLAYER"])
            return Device.shell(device,*args)
        device.shell=shell
        device.files=lambda: {"GrandVisor-A23-player-1.zip"} if device.taps else set()
        device.journal=lambda action: after if device.taps else before
        with TemporaryDirectory() as tmp:
            def pull(name,directory):
                path=directory/name
                with zipfile.ZipFile(path,"w") as archive:
                    archive.writestr("summary.json",json.dumps(after))
                return path
            device.pull=pull
            result=runner.run(device,"PLAYER",Path(tmp),[])
            self.assertTrue(result["publicationAndExit"])
            self.assertEqual(16,result["audit"]["principalVideoCoverage"]["unresolvedScoredPairs"])
            device.taps=0
            after["apkSha256"]="0"*64
            with self.assertRaises(ValueError):
                runner.run(device,"PLAYER",Path(tmp),[])

    def test_stale_and_concurrent_requests(self):
        with patch.object(runner.time,"monotonic",side_effect=[0,1,13]):
            device=Device()
            device.taps=1
            self.assertEqual("NO_SAVED_ADMISSION",runner.run(device,"REMAINING",None,[])["reason"])
        with self.assertRaises(ValueError):
            runner.new_request([dict(request="a"),dict(request="b")],set(),"COMPLETE")

    def test_process_replacement_cannot_complete_an_unfinished_request(self):
        device=Device()
        device.process=lambda: 200 if device.taps else 100
        def journal(action):
            if not device.taps:
                return {}
            return dict(events=[dict(request="first",action=action,tapElapsedMs=10,eventElapsedMs=10+i,phase=p)
                                for i,p in enumerate(("CHECKING","STARTING","RUNNING"))])
        device.journal=journal
        device.recovery=lambda attempt,digest: dict(currentCheckpoint=True,savedPairCount=9)
        result=runner.run(device,"REMAINING",None,[])
        self.assertEqual(1,device.taps)
        self.assertEqual("PROCESS_EXIT_OR_REPLACEMENT",result["reason"])
        self.assertFalse(result["publicationAndExit"])
        self.assertEqual(9,result["recovery"]["savedPairCount"])

    def test_real_button_path_retains_storage_failure_evidence(self):
        device=Device()
        def journal(action):
            if not device.taps:
                return {}
            return dict(events=[dict(request="first",action=action,tapElapsedMs=10,eventElapsedMs=10+i,phase=phase)
                                for i,phase in enumerate(("CHECKING","STARTING","RUNNING","FINISHED"))])
        device.journal=journal
        device.recovery=lambda attempt,digest: dict(currentCheckpoint=True,savedPairCount=5,
                                                    publicationConfirmed=False)
        result=runner.run(device,"REMAINING",None,[])
        self.assertEqual(1,device.taps)
        self.assertEqual("GrandVisor-A22-10.zip",result["missing"])
        self.assertFalse(result["publicationAndExit"])
        self.assertEqual(5,result["recovery"]["savedPairCount"])

    def test_missing_public_receipt_preserves_current_progress_and_ignores_older_result(self):
        apk="b"*64
        request=dict(request="fresh",run=20)
        saved=dict(run=20,apkSha256=apk,sourceSha="a"*40,admissionRequest="fresh",
                   sealedPairReceipts=[{},{}],resumeSchema=31,terminalAttempt="try1",
                   lastStage="test",resumeScope=dict(apkSha256=apk,sourceSha="a"*40))
        terminal=dict(run=20,apkSha256=apk,sourceSha="a"*40,terminalAttempt="try1",terminalPhase="FINISHED",
                      result="PARTIAL",checkpointSaved=True,zipPublished=True,archiveReadbackVerified=True,
                      terminalReceiptSaved=True,publicReceiptSaved=True,publicCompletionSaved=False)
        def read():
            return runner.recovery_state(dict(report=saved),terminal,request,apk)
        self.assertTrue(read()["canInspectResume"])
        self.assertEqual(2,read()["savedPairCount"])
        self.assertFalse(read()["publicationConfirmed"])
        terminal["publicCompletionSaved"]=True
        self.assertTrue(read()["publicationConfirmed"])
        terminal["terminalAttempt"]="older"
        self.assertNotIn("terminalResult",read())
        saved["admissionRequest"]="previous"
        self.assertFalse(read()["currentCheckpoint"])
        self.assertNotIn("savedPairCount",read())

    def test_one_tap_fresh_and_resumed_paths_to_final_receipt(self):
        actions = ("COMPLETE", "REMAINING", "QUALIFICATION", "QUALIFICATION_REMAINING")
        for action, focused in [(name, False) for name in actions] + [("QUALIFICATION_REMAINING", True)]:
            with self.subTest(action=action, focused=focused), TemporaryDirectory() as tmp:
                directory=Path(tmp)
                device=Device()
                apk=device.apk()
                short = action in runner.SHORT_ACTIONS
                stem = f"{'GrandVisor-A31' if short else 'GrandVisor-A22'}-300"
                report=dict(run=300,admissionRequest="first",sourceSha="a"*40,apkSha256=apk,
                            resumeSchema=31,resumeScope=dict(apkSha256=apk,sourceSha="a"*40),
                            campaignMode="QUALIFICATION" if short else "COMPLETE",
                            terminalProtocol=1,terminalAttempt="attempt",
                            terminalViewerSelectionCleared=True,cleanupStartedMs=100,cleanupFinishedMs=200,
                            catalogueFrameMs=250, result="PARTIAL")
                phases=["STARTING","RUNNING","FINISHED"]
                if action.endswith("REMAINING"):
                    if not focused:
                        report["originalRun"]=100
                    phases.insert(0,"CHECKING")
                if focused:
                    report.update(focusedFollowUp=True, scheduledPairs=["A3_METADATA_PAYLOAD_4"],
                                  plannedContinuityArms=2)
                path=directory/(stem+".zip")
                with zipfile.ZipFile(path,"w") as archive:
                    archive.writestr("summary.json",json.dumps(report))
                    if short:
                        archive.writestr("build-identity.json", json.dumps({
                            "apkSha256": "b" * 64 if action.endswith("REMAINING") else apk,
                            "sourceSha": report["sourceSha"],
                        }))
                        archive.writestr("a31-ownership-manifest.json", json.dumps(runner.authority.load_manifest()))
                        archive.writestr("logs/segment-0.log",
                            "A31_OWNER session=fixture operation=selection.begin owner=1 generation=3 ticket=3 "
                            "sequence=1 invoked=true accepted=true consumed=true reference=false route=ORDINARY reason=NONE\n")
                receipt=dict(**report,terminalPhase="FINISHED",budgetMs=600000 if short else 1200000,
                             archiveReadbackVerified=True,
                             archiveSha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                             elapsedThroughZipPublicationMs=300,elapsedThroughReceiptAttemptMs=330,
                             elapsedThroughNotificationMs=350,notificationDispatched=True,
                             terminalWithinBudget=True,publicReceiptSaved=True,checkpointSaved=True,
                             terminalReceiptSaved=True,zipPublished=True,withinBudget=True,measurementResult="PARTIAL")
                (directory/(stem+"-completion.json")).write_text(json.dumps(receipt))
                (directory/(stem+"-receipt.json")).write_text(
                    json.dumps(dict(receipt,terminalPhase="ZIP_FINISHED")))
                def shell(*args):
                    text=Device.shell(device,*args)
                    if args[0]=="uiautomator":
                        return text.replace(runner.LABELS["REMAINING"],runner.LABELS[action])
                    return text
                device.shell=shell
                device.journal=lambda _: dict(events=[dict(request="first",action=action,tapElapsedMs=300,
                    eventElapsedMs=300+i,phase=phase) for i,phase in enumerate(phases)]) if device.taps else {}
                device.files=lambda: {p.name for p in directory.iterdir()} if device.taps else set()
                device.pull=lambda name,d: d/name
                journal = "plan-a31-last" if short else "plan-a22-last"
                device.private_json=lambda name: (dict(report=report) if name==journal
                                                  else dict(receipt,publicCompletionSaved=True))
                device.recovery=lambda attempt,digest: runner.Device.recovery(device,attempt,digest)
                checked=runner.run(device,action,directory,[])
                self.assertEqual(1,device.taps)
                self.assertTrue(checked["publicationAndExit"])
                self.assertTrue(checked["recovery"]["canInspectResume"])
                self.assertEqual("PARTIAL",checked["recovery"]["terminalResult"])
                self.assertFalse(checked["audit"]["gates"]["allCurrentPairs"])
                if action == "QUALIFICATION":
                    audit = checked["ownershipAudit"]
                    self.assertEqual("APK_HASH_MATCHES_EXPORTS", audit["receiptAudit"]["packageBinding"])
                    self.assertEqual(1, audit["receiptAudit"]["operations"]["selection.begin"]["consumed"])
                    self.assertEqual("PROCESS_COUNTERS_ONLY", audit["windowAudit"]["scope"])
                elif action == "QUALIFICATION_REMAINING":
                    if focused:
                        self.assertEqual("FOCUSED_FOLLOW_UP", checked["audit"]["resume"]["mode"])
                        self.assertEqual(["A3_METADATA_PAYLOAD_4"], checked["audit"]["openPairs"])
                        self.assertEqual(2, len(checked["audit"]["switches"]["rounds"]))
                    audit = checked["ownershipAudit"]["receiptAudit"]
                    self.assertEqual("FAIL", audit["packageBinding"])
                    self.assertEqual("EXPORTED_APK_MISMATCH", audit["evidenceInputs"][0]["reason"])
                else:
                    self.assertNotIn("ownershipAudit", checked)

    def test_zip_receipt_notification_and_request_must_all_match(self):
        with TemporaryDirectory() as tmp:
            directory=Path(tmp)
            request=dict(request="first",run=10,state="FINISHED",action="COMPLETE")
            report=dict(terminalProtocol=1,terminalAttempt="attempt",terminalViewerSelectionCleared=True,
                        cleanupStartedMs=10,cleanupFinishedMs=20,catalogueFrameMs=30,run=10,
                        sourceSha="a"*40,apkSha256="b"*64,admissionRequest="first",campaignMode="COMPLETE")
            path=directory/"GrandVisor-A22-10.zip"
            with zipfile.ZipFile(path,"w") as archive:
                archive.writestr("summary.json",json.dumps(report))
            receipt=dict(**report, terminalPhase="FINISHED",budgetMs=1_200_000,
                         archiveSha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                         elapsedThroughZipPublicationMs=40,elapsedThroughReceiptAttemptMs=50,
                         elapsedThroughNotificationMs=60,notificationDispatched=True,
                         terminalWithinBudget=True,publicReceiptSaved=True,checkpointSaved=True,
                         terminalReceiptSaved=True,archiveReadbackVerified=True,zipPublished=True,
                         withinBudget=True,measurementResult="COMPLETE_SCREEN_ONLY")
            (directory/"GrandVisor-A22-10-receipt.json").write_text(json.dumps(dict(receipt,terminalPhase="ZIP_FINISHED")))
            final=directory/"GrandVisor-A22-10-completion.json"
            final.write_text(json.dumps(receipt))
            check=runner.inspect_campaign(directory,request,[])
            self.assertTrue(check["publicationAndExit"])
            with self.assertRaises(ValueError):
                runner.inspect_campaign(directory,dict(request,action="REMAINING"),[])
            self.assertFalse(check["audit"]["gates"]["allCurrentPairs"])
            with self.assertRaises(ValueError):
                runner.inspect_campaign(directory,dict(request,request="other"),[])
            final.write_text(json.dumps(dict(receipt,notificationDispatched=False)))
            self.assertFalse(runner.inspect_campaign(directory,request,[])["publicationAndExit"])
            final.write_text(json.dumps(dict(receipt,archiveSha256="f"*64)))
            with self.assertRaises(ValueError):
                runner.inspect_campaign(directory,request,[])
