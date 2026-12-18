import pathlib
import unittest

ROOT=pathlib.Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor"

class PhoneFeedbackTests(unittest.TestCase):
    def test_renderer_status_stacked_and_apply_closes_viewer(self):
        s=(ROOT/"Sheets.kt").read_text()
        self.assertIn('SettingsSubheading("Last recorded activation")',s)
        self.assertIn('SettingsHint(s.planJRuntimeStatus)',s)
        self.assertNotIn('SettingRow("Last recorded activation",s.planJRuntimeStatus)',s)
        self.assertIn('if(s.applyPlanJSelection(draft)&&closeViewerOnApply)',s)
        self.assertNotIn('Apply with compatible docked layout',s)

    def test_saved_toast_follows_seal_and_flush(self):
        s=(ROOT/"DiagnosticLogs.kt").read_text()
        start=s.index('val saved=sealBatteryLocked(context,true)')
        flush=s.index('flushSummariesLocked(context,token)',start)
        toast=s.index('recording complete. Saved in Download/Pitwall.',flush)
        self.assertLess(start,flush)
        self.assertLess(flush,toast)
        self.assertIn('val flushed=saved && runCatching',s)
        self.assertIn('return result.isSuccess && sealed && latestWindowSeal!=null',s)

    def test_no_forced_docking_and_raw_texture_preserves_layer_order(self):
        self.assertNotIn('preparePlanJDockedLayout',(ROOT/"AppState.kt").read_text())
        host=(ROOT/"OverlaySpriteRenderer.kt").read_text()
        self.assertIn('texture_acquired composition=',host)
        self.assertIn('onTexturePresented={shown->',host)
        self.assertIn('coordinated=vector.coordinated||vector.combinedRaw',host)
        self.assertIn('val combinedGeometry:PlanJCombinedGeometry?=null',(ROOT/"Viewer.kt").read_text())

    def test_named_hwui_uses_embedded_real_draw_commit(self):
        host=(ROOT/"PlanJEmbeddedHwui.kt").read_text()
        tower=(ROOT/"Laptop.kt").read_text()
        self.assertIn('PlanJEmbeddedHwui("tower",scene,"HWUI"',tower)
        self.assertIn('LocalPlanJHostedDrawProof provides drawProof',host)
        self.assertIn('registerFrameCommitCallback',host)
        self.assertIn('!presented&&proof.ready',host)
        self.assertNotIn('SurfaceView(',host)
    def test_shizuku_service_is_scoped_and_optional(self):
        service=(ROOT/"PitwallShellDiagnosticsService.kt").read_text()
        client=(ROOT/"ShizukuDiagnostics.kt").read_text()
        logs=(ROOT/"DiagnosticLogs.kt").read_text()
        self.assertIn('Binder.getCallingUid()==appUid',service)
        self.assertIn('android.os.Process.myUid()==2000',service)
        self.assertIn('data.enforceInterface(DESCRIPTOR)',service)
        self.assertIn('check(data.dataAvail()==0)',service)
        self.assertIn('check(identity.exit==0&&identity.text.trim()==pid.toString())',service)
        self.assertNotIn('listOf("sh",',service)
        self.assertIn('Shizuku.requestPermission(REQUEST)',client)
        self.assertIn('DiagnosticLogs.planJWindowBusy',client)
        self.assertIn('writeShellSnapshotLocked(context,id,"START",result)',logs)
        self.assertIn('writeShellSnapshotLocked(context,id,"END",result)',logs)

    def test_advanced_trace_modes_scoped_and_bounded(self):
        service=(ROOT/"PitwallShellDiagnosticsService.kt").read_text()
        client=(ROOT/"ShizukuDiagnostics.kt").read_text()
        self.assertIn('android.heapprofd',service)
        self.assertIn('android.java_hprof',service)
        self.assertIn('verifyPid(j.pid)',service)
        self.assertEqual(service.count('max_file_size_bytes: $TRACE_MAX'),3)
        self.assertIn('TRACE_MAX=1024L*1024*1024',service)
        self.assertIn('TRACE_STORAGE_RESERVE=2*TRACE_MAX+128L*1024*1024',service)
        self.assertIn('TraceMode.NATIVE',(ROOT/"Viewer.kt").read_text())
        self.assertIn('TraceMode.JAVA',(ROOT/"Viewer.kt").read_text())
        self.assertIn('producer=$producer',client)
        self.assertIn('PlanJTraceCoverage.inspect(j.file,mode,j.pid)',service)
        self.assertIn('hash==expectedHash',client)

    def test_both_hwui_hosts_rearm_lost_commit_and_cancel_on_retirement(self):
        for name in ("HudPanelSurface.kt","PlanJEmbeddedHwui.kt"):
            s=(ROOT/name).read_text()
            self.assertNotIn('commitCallback===completed',s)
            self.assertIn('now-commitPendingSince>=500L',s)
            self.assertIn('unregisterFrameCommitCallback',s)
            self.assertIn('cancelProof()',s)
            self.assertIn('registerFrameCommitCallback(callback)',s)
        legacy=(ROOT/"HudPanelSurface.kt").read_text()
        self.assertIn('proof.ready&&draws>0',legacy)
        self.assertIn('main.postDelayed(timeout,10_000L)',legacy)
        self.assertIn('published=true;cancelProof()',legacy)
        self.assertIn('touchRoot.postInvalidateOnAnimation()',legacy)

    def test_delayed_commit_remains_valid_for_same_live_epoch(self):
        embedded=(ROOT/"PlanJEmbeddedHwui.kt").read_text()
        legacy=(ROOT/"HudPanelSurface.kt").read_text()
        self.assertIn('!released&&current==epoch&&isAttachedToWindow&&width>0&&height>0&&child===v&&viewTreeObserver===tree&&!presented&&proof.ready',embedded)
        self.assertIn('if(onPresented())',embedded)
        self.assertIn('rootView.postInvalidateOnAnimation()',embedded)
        self.assertIn('epoch==generation&&host===actual&&view.viewTreeObserver===observer&&!published',legacy)
        self.assertIn('PLAN_J_FIRST_DRAW_TIMEOUT',(ROOT/"PlanJRenderScope.kt").read_text())
