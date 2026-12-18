package app.grandvisor;

import static org.junit.Assert.*;
import org.junit.Test;

public class ProgrammeSeekTraceTest {
    private ProgrammeSeekTrace textures(boolean ndk, int skip, boolean ambiguous) {
        ProgrammeSeekTrace trace=new ProgrammeSeekTrace(2_000_000,true);
        trace.nativeReceipt(new long[]{0,0,0,0,0,0,0,0,0,0,0,0,35,45,1_100_000,400_000,1_100_001,38,400_011,58,1,1});
        long[] pts={360_000,400_000,1_100_000,1_140_000,1_200_000,1_300_000,1_400_000,400_000,440_000};
        for(int i=0;i<pts.length;i++) {
            long time=9_000_000_000L+i*40_000_000L;
            if (!ndk) {
                trace.textures.scheduled(time,pts[i]);
                if (ambiguous && i==2) trace.textures.scheduled(time,pts[i]+10);
            }
            if (i!=skip) trace.textures.updated(ndk?pts[i]*1000:time,time+1000);
        }
        return trace;
    }

    @Test public void bothEnginesRequireFirstSubmittedPictureAndFollowingTexture() throws Exception {
        for (boolean ndk:new boolean[]{true,false}) {
            ProgrammeSeekTrace trace=textures(ndk,-1,false);
            org.json.JSONArray rows=trace.report();
            assertNull(trace.verifyTextures(ndk,rows));
            assertEquals(1_100_000,rows.getJSONObject(0).getLong("firstTexturePtsUs"));
            assertEquals(1_140_000,rows.getJSONObject(0).getLong("nextTexturePtsUs"));
            assertEquals(400_000,rows.getJSONObject(1).getLong("firstTexturePtsUs"));
            assertEquals(40_000,rows.getJSONObject(1).getLong("textureSwitchGapUs"));
            for(int skip:new int[]{2,7,8}) {
                trace=textures(ndk,skip,false);
                assertNotNull(trace.verifyTextures(ndk,trace.report()));
            }
            trace=textures(ndk,-1,false);
            assertNotNull(trace.verifyTextures(!ndk,trace.report()));
        }
        ProgrammeSeekTrace duplicate=textures(false,-1,true);
        assertEquals("SEEK_AMBIGUOUS_RELEASE",duplicate.verifyTextures(false,duplicate.report()));
    }

    @Test public void combinedRebaseRequiresTwoPicturesAndTwoFreshAudioEpochs() throws Exception {
        ProgrammeSeekTrace t=new ProgrammeSeekTrace(2_000_000,true);
        t.position(400_000,400);
        assertEquals(-1,t.dispatch(402));
        t.video(400_000,403);
        assertEquals(1_100_000,t.dispatch(404));
        t.video(450_000,405); // still belongs to the old drain
        t.flush();
        t.accepted(1_101_000);
        t.position(1_103_000,470);
        t.position(1_401_000,755);
        assertEquals(-1,t.dispatch(756));
        t.video(1_120_000,770);
        t.video(1_400_000,800);
        assertEquals(400_000,t.dispatch(811));
        t.flush();
        t.video(400_000,870);
        assertFalse(t.complete());
        t.accepted(400_000);
        t.position(401_000,885);
        assertTrue(t.complete());
        assertEquals(59,t.report().getJSONObject(1).getLong("dispatchToVideoSubmissionMs"));
        assertEquals(74,t.report().getJSONObject(1).getLong("dispatchToSinkProgressMs"));
    }

    @Test public void cannotHideStaleFirstPictureOrSubstituteAudioOnlyReceipt() {
        ProgrammeSeekTrace t=new ProgrammeSeekTrace(2_000_000,true);
        t.position(410_000,410);
        t.video(405_000,415);
        assertEquals(1_100_000,t.dispatch(420));
        t.flush();
        t.video(1_700_000,480);
        t.video(1_100_000,485);
        t.accepted(1_100_000);
        t.position(1_130_000,490);
        t.position(1_403_000,790);
        t.video(1_410_000,810);
        assertEquals(-1,t.dispatch(820));
        assertFalse(t.complete());
        ProgrammeSeekTrace n=new ProgrammeSeekTrace(2_000_000,true);
        n.nativeReceipt(new long[12]);
        assertFalse(n.complete());
    }

    @Test public void rejectMissingAndRestartedNativeDecoderReceipts() {
        for (int[] starts : new int[][]{{0,1},{1,0},{2,1},{1,2},{-1,-1}}) {
            ProgrammeSeekTrace trace=new ProgrammeSeekTrace(2_000_000,true);
            trace.nativeReceipt(new long[]{0,0,0,0,0,0,0,0,0,0,0,0,35,45,1_110_000,420_000,
                1_100_001,38,400_011,58,starts[0],starts[1]});
            assertFalse(trace.complete());
        }
        ProgrammeSeekTrace audio=new ProgrammeSeekTrace(2_000_000);
        audio.nativeReceipt(new long[]{0,1,1,48000,2,0,1,1,1_100_000,40,400_000,22,2});
        assertFalse(audio.complete());
    }

    @Test public void nativeAvReceiptHasDistinctPcmAndPictureFields() throws Exception {
        long[] r={0,0,0,0,0,0,0,0,0,0,0,0,35,45,1_110_000,420_000,1_100_001,38,400_011,58,1,1};
        ProgrammeSeekTrace n=new ProgrammeSeekTrace(2_000_000,true);
        n.nativeReceipt(r);
        assertTrue(n.complete());
        assertEquals(1_110_000,n.report().getJSONObject(0).getLong("firstVideoPtsUs"));
        assertEquals(38,n.report().getJSONObject(0).getLong("dispatchToSinkProgressMs"));
        r[15]=1_700_000;
        n.nativeReceipt(r);
        assertFalse(n.complete());
    }

    @Test public void needsFreshPcmAndAdvancingAudioAfterBothFlushes() throws Exception {
        ProgrammeSeekTrace a=new ProgrammeSeekTrace(2_000_000);
        assertEquals(-1,a.dispatch(10));
        a.position(100_000,100);
        assertEquals(1_100_000,a.dispatch(110));
        a.accepted(1_100_000);
        a.position(1_200_000,120);
        assertEquals(-1,a.dispatch(130));
        a.flush();
        a.accepted(1_100_000);
        a.position(1_101_000,160);
        a.position(1_210_000,280);
        assertEquals(400_000,a.dispatch(290));
        assertFalse(a.complete());
        a.flush();
        a.accepted(400_000);
        a.position(400_001,330);
        assertTrue(a.complete());
        assertEquals(40,a.report().getJSONObject(1).getLong("dispatchToSinkProgressMs"));
    }

    @Test public void obsoletePtsAndMissingDecoderProgressAreRejected() {
        ProgrammeSeekTrace a=new ProgrammeSeekTrace(2_000_000);
        a.position(100_000,110);
        a.dispatch(120);
        a.flush();
        a.accepted(a.obsolete());
        a.accepted(1_100_000);
        a.position(1_200_000,180);
        assertEquals(-1,a.dispatch(200));
        assertFalse(a.complete());
        assertFalse(ProgrammeSeekTrace.eligible(999_999));
        ProgrammeSeekTrace n=new ProgrammeSeekTrace(2_000_000);
        long[] row={0,1,1,48000,2,0,1,1,1_100_000,40,400_000,-1,1};
        n.nativeReceipt(row);
        assertFalse(n.complete());
        row[11]=20;
        n.nativeReceipt(row);
        assertTrue(n.complete());
    }
}
