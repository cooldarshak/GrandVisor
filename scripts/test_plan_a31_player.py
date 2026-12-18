import unittest
from plan_a31_player import camera_with_programme, streamed_seek, transition_pairs, audio_seek, audit, compare, evaluate, faults, programme_av_pairs


def pair():
    return [dict(arm=k, result="OBSERVED", elapsedMs=1000, processCpuMs=cpu,
                 codecActual="hevc", decoderInitializations=1, audioDecoderInitializations=1, thermalStart=1, thermalEnd=1, thermalChangedDuringArm=False)
            for k,cpu in (("RUST_NDK",500),("MEDIA3",600))]


MATCH = dict(firstEngine="RUST_NDK",status="MATCHED_SCREEN_ONLY")


class Player(unittest.TestCase):
    def test_normal_seek_requires_actual_replay_schedule_for_both_engines(self):
        rows=pair()
        for r in rows:
            r.update(textureTargetsVerified=True,
                     textureClock="MEDIA3_RENDER_TIMESTAMP" if r["arm"]=="MEDIA3" else "NDK_BUFFER_PTS",
                     seekSteps=[dict(targetVerified=True,targetUs=i,firstTargetTexturePtsUs=i,
                                     firstSubmittedPtsUs=i,dispatchToSubmissionMs=1) for i in (3456000,1440000)])
        report=dict(sampleDurationUs=5760000,seekArms=rows,seekPairs=[MATCH])
        self.assertEqual(1,len(compare(report,"seek")["matched"]))
        report["sampleDurationUs"]=3000000
        self.assertEqual(1,compare(report,"seek")["excluded"]["SEEK_SCHEDULE_MISMATCH"])
        rows[1]["seekSteps"]=None
        self.assertEqual(1,compare(report,"seek")["excluded"]["MISSING_SEEK"])

    def test_interrupted_report_separates_raw_arm_slots_from_intact_receipts(self):
        report=dict(scope="AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP",sourceSha="a"*40,
                    apkSha256="b"*64,sampleSha256="c"*64,
                    arms=pair()+[None,None]+[pair()[0]],pairs=[MATCH,MATCH])
        data=audit(report)
        self.assertEqual(2,data["principalVideoCoverage"]["savedPairs"])
        self.assertEqual(1,data["principalVideoCoverage"]["intactPairReceipts"])
        issues=data["coverageReconciliation"]["incompletePairReceipts"]
        self.assertEqual(16,len(issues))
        self.assertEqual(dict(phase="primary",pair=2,reason="MISSING_OR_DUPLICATE_ENGINE",arms=2),issues[0])
        self.assertEqual(1,issues[1]["arms"])

    def test_ordinary_av_fallback_cannot_qualify_a_camera_with_audio(self):
        def rows():
            return [dict(r,cameraCutoverObserved=True,lastOldCameraPtsUs=960000,firstNewCameraPtsUs=1000000,
                         releaseRequestGapUs=40000,firstNewCameraReleaseRequestMs=980) for r in pair()+pair()[::-1]]
        camera=dict(boundaryUs=1000000,sha256="a"*64)
        av=dict(arms=rows(),http=dict(arms=rows()),cameraCutoverUs=1000000,cameraVideoSha256="a"*64)
        def check():
            return camera_with_programme(camera,av,*[dict(matched=True)]*3)
        self.assertTrue(check()["matched"])
        for key, invalid in (("cameraVideoSha256","b"*64),("cameraCutoverUs",None),("cameraCutoverUs",999999)):
            old=av[key]
            av[key]=invalid
            self.assertFalse(check()["matched"])
            av[key]=old
        for section in (av,av["http"]):
            for key, invalid in (("cameraCutoverObserved",False),("lastOldCameraPtsUs",1000000),
                                 ("firstNewCameraPtsUs",999999),("releaseRequestGapUs",9809999),
                                 ("firstNewCameraReleaseRequestMs",1001)):
                old=section["arms"][2][key]
                section["arms"][2][key]=invalid
                self.assertFalse(check()["matched"])
                section["arms"][2][key]=old

    def test_publication_requires_real_motion_on_both_orders_and_exact_bytes(self):
        rows=pair()+pair()[::-1]
        for row in rows:
            row.update(sampleSha256="c"*64,scheduleSha256="d"*64,firstWriteUs=10,lastWriteUs=3000200,
                publishedUs=3000200,motionUs=450000,blockedUs=2500000,prefixBytes=50000,waitsDuringMotion=5,
                httpRequests=2,httpBytes=51000,decodedFrames=40,textureUpdates=39,firstTextureUpdateMs=400,
                maxTextureUpdateGapMs=80,httpFaultMode="NONE",httpOriginErrors=0,outputAfterFinalRelease=True,
                elapsedMs=4500,httpSource="MEDIA3_HTTP" if row["arm"]=="MEDIA3" else "RUST_SEEKABLE_HTTP_DESCRIPTOR")
        trial=dict(scope="CLEAR_REPLAY_CLOCKED_PUBLICATION",result="MATCHED_SCREEN_ONLY",arms=rows,
            pairs=[MATCH,dict(MATCH,firstEngine="MEDIA3")],scheduleSha256="d"*64,durationUs=3000000,
            mediaBytes=50000,sampleSha256="c"*64)
        report=dict(scope="AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP",publication=trial,sourceSha="a"*40,
            sampleFrames=40,sampleBytes=51000,requestedCodec="hevc",apkSha256="b"*64,sampleSha256="c"*64,surfaceReleased=True)
        self.assertTrue(audit(report)["publicationScreen"]["matched"])
        self.assertEqual("UNVERIFIED",audit(report)["publicationScreen"]["providerLiveAbr"])
        for key,bad in (("prefixBytes",49999),("motionUs",3000000),("waitsDuringMotion",0),
                        ("outputAfterFinalRelease",False),("scheduleSha256","e"*64),("decoderInitializations",2),
                        ("httpSource","MEDIA3_HTTP"),("textureUpdates",30)):
            old=rows[0][key]
            rows[0][key]=bad
            self.assertFalse(audit(report)["publicationScreen"]["matched"],key)
            rows[0][key]=old
        trial["pairs"]=[MATCH,MATCH]
        self.assertFalse(audit(report)["publicationScreen"]["matched"])

    def test_saved_does_not_imply_verified_or_released(self):
        report = dict(scope="AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP",sourceSha="a"*40,
                      apkSha256="b"*64,sampleSha256="c"*64,arms=[{}, {}, {}])
        stats = audit(report)["principalVideoCoverage"]
        self.assertEqual(1,stats["savedPairs"])
        self.assertEqual(16,stats["unresolvedScoredPairs"])
        self.assertFalse(stats["released"])

    def test_counter_reconciliation_does_not_turn_pairs_without_arms_into_results(self):
        report = dict(scope="AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP",pairs=[MATCH,MATCH],
                      seekPairs=[dict(reason="SEEK_UNAVAILABLE"),dict(reason="TIMEOUT")])
        result = audit(report)["coverageReconciliation"]
        self.assertEqual("NOT_EXPORTED",result["counterCheck"])
        self.assertEqual(4,result["pairsWithoutBothArms"])
        self.assertEqual(1,result["matchedButNotIndependentlyVerified"])
        report["principalVideoCoverage"]=result["serialized"]
        self.assertEqual("MATCH",audit(report)["coverageReconciliation"]["counterCheck"])
        report["principalVideoCoverage"]["matchedScoredPairs"]=True
        self.assertEqual(["matchedScoredPairs"],audit(report)["coverageReconciliation"]["inconsistentFields"])
        self.assertFalse(audit(report)["programmeSeek"]["matched"])

    def test_summary_cannot_hide_duplicate_engines_or_wrong_first_engine(self):
        data=dict(scope="AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP",seekArms=pair()+pair()[::-1],
                  seekPairs=[MATCH,dict(MATCH,firstEngine="MEDIA3")])
        check=audit(data)["coverageReconciliation"]
        self.assertNotIn("seek",check["invalidArmPhases"])
        data["principalVideoCoverage"]=check["serialized"]
        data["seekArms"][1]["arm"]="RUST_NDK"
        check=audit(data)["coverageReconciliation"]
        self.assertEqual(["invalidArmPhases"],check["inconsistentFields"])
        self.assertIn("seek",check["invalidArmPhases"])
        data["seekArms"]=pair()[::-1]+pair()[::-1]
        self.assertIn("seek",audit(data)["coverageReconciliation"]["invalidArmPhases"])

    def test_temperature_override_preserves_other_evidence_checks(self):
        for status in range(-1, 7):
            rows = pair()
            rows[0].update(thermalStart=status, thermalEnd=6, thermalChangedDuringArm=True)
            self.assertEqual("THERMAL_MISMATCH_OR_UNKNOWN", evaluate(rows, MATCH, "primary"))
            for row in rows:
                row["thermalPlaybackAdaptation"] = False
            self.assertIsNone(evaluate(rows, MATCH, "primary"))
            rows[0]["processCpuMs"] = -1
            self.assertEqual("INCOMPLETE_COUNTERS", evaluate(rows, MATCH, "primary"))


    def test_reused_primary_never_changes_current_cpu_or_uses_another_original(self):
        token="aaaaaaaa-0000-0000-0000-000000000001"
        common=dict(probeSchema=31,sourceSha="a"*40,sampleSha256="b"*64,apkSha256="c"*64,
                    sourceIdentity="d"*64,requestedCodec="hevc",device="fixture",feedCount=4,
                    sampleDurationUs=5760000,group=12,sampleFrames=288,rustFirst=True)
        warm=[dict(r,cohort="WARM") for r in pair()[::-1]]
        pairs=[MATCH,dict(MATCH,firstEngine="MEDIA3")]
        original=dict(common,token=token,result="INCOMPLETE",arms=pair()+warm,pairs=pairs)
        current=[dict(r,cohort="WARM",processCpuMs=400) for r in pair()]
        copied=[dict(r,originRun=token) for r in warm]
        report=dict(common,token=token[:-1]+"2",resumedWarmPairs=1,arms=pair()+copied+current,pairs=pairs+[MATCH])
        result=compare(report,"",[original])
        self.assertEqual(0,result["medianRustMinusMedia3Points"])
        self.assertEqual([2],[r["index"] for r in result["matched"]])
        self.assertEqual(-10,result["verifiedEarlierPairs"][0]["cpuPoints"])
        for history in ([],[original,original],[dict(original,result="COMPLETE_SCREEN_ONLY")],
                        [dict(original,group=8)],[dict(original,sourceIdentity="e"*64)],
                        [dict(original,arms=pair()+warm[:1])]):
            self.assertFalse(compare(report,"",history)["verifiedEarlierPairs"])
        for patch in (dict(decoderInitializations=True),dict(decoderInitializations=2),
                      dict(processCpuMs=0),dict(originRun=None),dict(cohort="INITIAL_PAIR"),
                      dict(originRun=report["token"]),dict(codecActual="other")):
            bad=dict(report,arms=pair()+[dict(copied[0],**patch),copied[1]]+current)
            self.assertFalse(compare(bad,"",[original])["verifiedEarlierPairs"])
        for patch in (dict(resumedWarmPairs=0),dict(rustFirst=False),dict(resumedWarmPairs=True)):
            self.assertFalse(compare(dict(report,**patch),"",[original])["verifiedEarlierPairs"])


    def test_camera_and_resize_recheck_both_orders_and_raw_decoder_receipts(self):
        for resize in (True,False):
            arms=pair()+pair()[::-1]
            for row in arms:
                row.update(decoderInitializations=1,decodedFrames=100,textureUpdates=98,maxTextureUpdateGapMs=45,
                    firstTextureUpdateMs=40,outputWidthRuns=3,firstThreeOutputWidths=[1280,640,1280],
                    cutoverEvidence="CODEC_RELEASE_REQUEST_NOT_PHYSICAL_PRESENTATION",
                    lastOldCameraPtsUs=460000,firstNewCameraPtsUs=500000,releaseRequestGapUs=35000,
                    firstNewCameraReleaseRequestMs=510,httpRequests=1,httpBytes=2000,httpOriginErrors=0)
            stage=dict(sha256="1"*64,frames=100,boundaryUs=500000,programmeGroupUs=500000,replacedSlot=1,
                       candidateGroup=2,candidateBytes=1000,groupCapBytes=2000,expectedWidths=[1280,640,1280],
                       arms=arms,pairs=[MATCH,dict(MATCH,firstEngine="MEDIA3")],
                       result="MATCHED_SCREEN_ONLY" if resize else "MATCHED_CAMERA_CUTOVER_SCREEN")
            report=dict(requestedCodec="hevc",cameraCutover=stage,adaptiveRendition=dict(continuousDecoder=stage))
            self.assertTrue(transition_pairs(report,resize)["matched"])
            changes=dict(outputWidthRuns=4,firstThreeOutputWidths=[1280,640,640]) if resize else dict(
                lastOldCameraPtsUs=500000,firstNewCameraPtsUs=900000,httpOriginErrors=1,releaseRequestGapUs=-1)
            for key,value in dict(changes,decoderInitializations=2,textureUpdates=12,thermalEnd=3).items():
                old=arms[3][key]
                arms[3][key]=value
                self.assertFalse(transition_pairs(report,resize)["matched"],key)
                arms[3][key]=old
            arms.pop()
            self.assertFalse(transition_pairs(report,resize)["matched"])

    def test_combined_seek_rechecks_epoch_timing_codec_lifetime_and_audio_drain(self):
        arms=pair()+pair()[::-1]
        for a in arms:
            a.update(audioCodecActual="aac",avRebased=True,sampleRate=48000,channels=2,firstSinkProgressMs=100,
                     nativeStatus=0,sinkXruns=0,sinkUnderruns=0,sinkFramesWritten=1600,sinkFramesPresented=1600,
                     videoDecoderInitializations=1,audioDecoderInitializations=1,decodedFrames=100,clockedFrames=95,
                     worstVideoToAudioSkewUs=40000,textureUpdates=98,ended=True,pcmSink=True,
                     seekSteps=[dict(targetUs=t,obsoleteUs=1700000,firstAcceptedPcmPtsUs=t,
                                     firstVideoPtsUs=t+10000,dispatchToVideoSubmissionMs=50,
                                     priorTexturePtsUs=400000 if t==1100000 else 1400000,
                                     firstTexturePtsUs=t+10000,nextTexturePtsUs=t+30000,textureSwitchGapUs=50000,
                                     firstTextureStampNs=(t+10000)*1000 if a["arm"]=="RUST_NDK" else 9_000_000_000-t,
                                     dispatchToSinkProgressMs=40) for t in (1100000,400000)])
            a.update(seekTextureResult="BOTH_TARGETS_ADVANCING",
                     textureClock="BUFFER_PTS_NS" if a["arm"]=="RUST_NDK" else "MEDIA3_RELEASE_NS")
        report=dict(seekScope="CLEAR_LOCAL_AV_SINK_AND_VIDEO_SUBMISSION",sha256="d"*64,seekWindowUs=2000000,
                    requestedCodec="hevc",requestedAudioCodec="aac",frames=100,videoEndUs=2000000,audioEndsUs=2010000,
                    seekMatched=True,seekPairs=[MATCH,dict(MATCH,firstEngine="MEDIA3")],seekArms=arms)
        self.assertTrue(audio_seek(report,True)["matched"])
        self.assertFalse(audio_seek(report)["matched"])
        remote=[dict(row,sampleSha256=report["sha256"],httpOriginErrors=0,httpPausePlacement="BEFORE_FIRST_TEXTURE",
            httpFaultMode="BEFORE_OUTPUT",httpInterruptionReached=True,httpInterruptionAtBytes=0,
            httpTruncatedFileOffset=-1,httpFaultFileOffset=0,httpBytes=60000,httpRequests=2,
            httpSource="MEDIA3_HTTP" if row["arm"]=="MEDIA3" else "RUST_CUSTOM_RANGE_SOURCE") for row in arms]
        report["httpSeek"]=dict(scope="SAME_AV_FIXTURE_SUPERSEDED_HTTP_SEEKS",sha256=report["sha256"],
            result="MATCHED_SCREEN_ONLY",seekMatched=True,seekPairs=report["seekPairs"],seekArms=remote)
        self.assertTrue(streamed_seek(report)["matched"])
        for field,bad in (("sinkXruns",1),("httpFaultFileOffset",2),("httpRequests",0),("httpSource","LOCAL"),
                          ("sampleSha256","b"*64),("httpPausePlacement","DURING_TEXTURE_OUTPUT"),("seekTextureResult","STALE")):
            old=remote[0][field]
            remote[0][field]=bad
            self.assertFalse(streamed_seek(report)["matched"],field)
            remote[0][field]=old
        for row,k,v in ((arms[1],"sinkUnderruns",1),(arms[3],"sinkFramesPresented",0),
                        (arms[2]["seekSteps"][1],"firstVideoPtsUs",1700000),
                        (arms[0],"seekTextureResult","SEEK_FIRST_SUBMISSION_NOT_LATCHED"),
                        (arms[1],"textureClock","BUFFER_PTS_NS"),
                        (arms[3]["seekSteps"][1],"firstTextureStampNs",1),
                        (arms[2]["seekSteps"][1],"firstTextureStampNs",1),
                        (arms[0]["seekSteps"][0],"firstTexturePtsUs",1150000),
                        (arms[1]["seekSteps"][0],"nextTexturePtsUs",1110000),
                        (arms[0]["seekSteps"][1],"textureSwitchGapUs",1000001),
                        (arms[0]["seekSteps"][1],"priorTexturePtsUs",1700000),
                        (arms[1]["seekSteps"][0],"dispatchToSinkProgressMs",1100),
                        (arms[3],"videoDecoderInitializations",2),(arms[1],"audioCodecActual","other"),
                        (arms[0],"worstVideoToAudioSkewUs",130000),(arms[3],"textureUpdates",0),
                        (report,"audioEndsUs",1500000),(report,"seekWindowUs",3000000)):
            old=row[k]
            row[k]=v
            self.assertFalse(audio_seek(report,True)["matched"],k)
            row[k]=old

    def test_two_audio_only_pairs_require_the_correct_first_pcm_and_presented_frames(self):
        arms=pair()+pair()[::-1]
        for a in arms:
            a.update(codecActual="aac",sinkRebased=True,sampleRate=48000,channels=2,firstSinkProgressMs=100,
                     nativeStatus=0,sinkXruns=0,sinkUnderruns=0,sinkFramesWritten=1600,
                     sinkFramesPresented=1600,endedPositionMs=2000,
                     seekSteps=[dict(targetUs=t,obsoleteUs=1700000,firstAcceptedPcmPtsUs=t,
                                     dispatchToSinkProgressMs=40) for t in (1100000,400000)])
        report=dict(seekScope="CLEAR_LOCAL_AUDIO_ONLY",sha256="d"*64,durationUs=2000000,requestedCodec="aac",
                    seekMatched=True,seekPairs=[MATCH,dict(MATCH,firstEngine="MEDIA3")],seekArms=arms)
        self.assertTrue(audio_seek(report)["matched"])
        remux=dict(report,durationUs=10_000_000,seekSample=dict(sha256="e"*64,durationUs=2000000,encodedSamples=94))
        for arm in arms:
            arm["sampleSha256"]="e"*64
        self.assertTrue(audio_seek(remux)["matched"])
        arms[1]["sampleSha256"]="f"*64
        self.assertEqual("AUDIO_SEEK_INPUT_UNVERIFIED",audio_seek(remux)["reason"])
        arms[1]["sampleSha256"]="e"*64
        self.assertFalse(audio_seek(dict(report,seekPairs=[MATCH]*2))["matched"])
        for row,k,v in ((arms[1],"sinkUnderruns",1),(arms[3],"sinkFramesPresented",0),
                        (arms[2]["seekSteps"][1],"firstAcceptedPcmPtsUs",1700000),
                        (arms[0]["seekSteps"][0],"dispatchToSinkProgressMs",1001)):
            original=row[k]
            row[k]=v
            self.assertFalse(audio_seek(report)["matched"])
            row[k]=original

    def test_warm_only_and_signed_delta(self):
        result = compare(dict(arms=pair()+pair(), pairs=[MATCH]*2),"")
        self.assertAlmostEqual(-10,result["medianRustMinusMedia3Points"])
        self.assertEqual(1,len(result["matched"]))
        self.assertEqual(1,result["excluded"]["INITIAL_PAIR"])
        self.assertEqual([500,600],[r["cpuMs"] for r in result["initialObservations"]["engines"]])
        self.assertEqual(3,result["excluded"]["MISSING_OR_DUPLICATE_ENGINE"])

    def test_independent_arm_rejection(self):
        for patch in (dict(thermalEnd=3),dict(arm="MEDIA3"),dict(codecActual="avc"),dict(processCpuMs=-1)):
            rows = pair()
            rows[0].update(patch)
            self.assertIsNotNone(evaluate(rows,MATCH,""))
        self.assertEqual("ENGINE_ORDER_MISMATCH",evaluate(pair()[::-1],MATCH,""))

    def test_seek_and_fault_phases(self):
        rows = pair()
        for r in rows:
            r.update(decoderInitializations=1, textureTargetsVerified=True,
                     textureClock="MEDIA3_RENDER_TIMESTAMP" if r["arm"]=="MEDIA3" else "NDK_BUFFER_PTS",
                     httpCodecClockUs=40_000, httpCodecQueuedUs=60_000,
                     httpClientScope="CONTIGUOUS_CLIENT_SAMPLE_HIGH_WATER_MINUS_CODEC_INPUT",
                     httpQueueSampleNs=5000,httpClientSamples=12,httpClientHighUs=220000,httpClientLastSampleEnd=9500,httpClientPrefixEnd=9712,
                     httpBufferScope="QUEUED_INPUT_HIGH_WATER_MINUS_DEQUEUED_OUTPUT",
                     httpPausePlacement="DURING_TEXTURE_OUTPUT", httpFaultMode="DURING_OUTPUT",
                     httpInterruptionAtBytes=10000,httpPacedBandwidthBps=32000,httpOriginErrors=0,
                     seekSteps=[dict(targetVerified=True,targetUs=i,firstTargetTexturePtsUs=i,firstSubmittedPtsUs=i,dispatchToSubmissionMs=1)
                                for i in (100,50)])
        self.assertIsNone(evaluate(rows,MATCH,"seek"))
        self.assertIsNone(evaluate(rows,MATCH,"httpMoving"))
        for field, value in (("httpQueueSampleNs", 5000001), ("decoderInitializations", 0), ("httpClientScope", None), ("httpClientSamples", True),
                             ("httpClientPrefixEnd", 9499), ("httpClientHighUs", 98999)):
            old = rows[1][field]
            rows[1][field] = value
            self.assertEqual("HTTP_CLIENT_WINDOW_MISSING", evaluate(rows,MATCH,"httpMoving"))
            rows[1][field] = old
        rows[1]["httpClientHighUs"]=280001
        self.assertEqual("HTTP_CLIENT_BUFFER_UNMATCHED", evaluate(rows,MATCH,"httpMoving"))
        rows[1]["httpClientHighUs"]=220000
        rows[1]["textureTargetsVerified"]=False
        self.assertEqual("SEEK_TEXTURE_UNVERIFIED",evaluate(rows,MATCH,"seek"))
        rows[1]["httpCodecQueuedUs"]=120_001
        self.assertEqual("HTTP_CODEC_BUFFER_UNMATCHED",evaluate(rows,MATCH,"httpMoving"))
        del rows[1]["httpCodecQueuedUs"]
        self.assertEqual("HTTP_CODEC_WINDOW_MISSING",evaluate(rows,MATCH,"httpMoving"))
        rows[1]["seekSteps"][0]["targetUs"] = 1000
        rows[1]["httpInterruptionAtBytes"] = 11001
        self.assertEqual("SEEK_TARGET_MISMATCH",evaluate(rows,MATCH,"seek"))
        self.assertEqual("UNMATCHED_READ_AHEAD",evaluate(rows,MATCH,"httpMoving"))

    def test_streaming_comparison_requires_actual_range_receipts_from_both_players(self):
        rows = pair()
        for row in rows:
            rust = row["arm"] == "RUST_NDK"
            row.update(httpSource="RUST_CUSTOM_RANGE_SOURCE" if rust else "MEDIA3_HTTP",
                       httpFaultMode="BYTE", httpOriginErrors=0, httpPausePlacement="BEFORE_FIRST_TEXTURE",
                       httpRequests=2, httpBytes=1700, httpInterruptionReached=True, httpInterruptionAtBytes=104,
                       httpFaultFileOffset=104, httpTruncatedFileOffset=104,
                       httpFirstRequestCoveringTruncationOffset=104 if rust else 101,
                       decodedFrames=25, textureUpdates=25)
        report = dict(probeSchema=31,sampleFrames=25,httpRecoveryArms=rows,httpRecoveryPairs=[MATCH])
        self.assertEqual(1,len(compare(report,"httpRecovery")["matched"]))
        for index, field, value, reason in (
            (0,"httpSource","MEDIA3_HTTP","HTTP_SOURCE_UNVERIFIED"),
            (1,"httpInterruptionReached",False,"HTTP_DELIVERY_UNVERIFIED"),
            (0,"httpBytes",104,"HTTP_DELIVERY_UNVERIFIED"),
            (1,"textureUpdates",22,"HTTP_DELIVERY_UNVERIFIED"),
            (0,"httpFirstRequestCoveringTruncationOffset",100,"HTTP_RANGE_UNVERIFIED"),
            (1,"httpFirstRequestCoveringTruncationOffset",105,"HTTP_RANGE_UNVERIFIED"),
            (0,"httpTruncatedFileOffset",105,"HTTP_RANGE_UNVERIFIED"),
        ):
            saved=rows[index][field]
            rows[index][field]=value
            self.assertEqual(1,compare(report,"httpRecovery")["excluded"][reason],field)
            rows[index][field]=saved

    def test_startup_can_pause_before_sending_any_bytes_and_sources_do_not_mix(self):
        rows = pair()+pair()[::-1]
        for i,row in enumerate(rows):
            row.update(httpSource="MEDIA3_HTTP" if row["arm"]=="MEDIA3" else
                       "RUST_SEEKABLE_HTTP_DESCRIPTOR" if i==0 else "RUST_CUSTOM_RANGE_SOURCE",
                       httpFaultMode="BEFORE_OUTPUT", httpOriginErrors=0,
                       httpPausePlacement="BEFORE_FIRST_TEXTURE", httpRequests=1, httpBytes=1700,
                       httpInterruptionReached=True, httpInterruptionAtBytes=0, httpFaultFileOffset=0,
                       httpTruncatedFileOffset=-1, httpFirstRequestCoveringTruncationOffset=-1,
                       decodedFrames=25, textureUpdates=25)
        result = compare(dict(probeSchema=31,sampleFrames=25,httpStartupArms=rows,
                              httpStartupPairs=[MATCH,dict(MATCH,firstEngine="MEDIA3")]),"httpStartup")
        self.assertEqual(2,len(result["matched"]))
        self.assertEqual(["RUST_CUSTOM_RANGE_SOURCE","RUST_SEEKABLE_HTTP_DESCRIPTOR"],result["rustHttpSources"])
        self.assertIsNone(result["medianRustMinusMedia3Points"])

    def test_rapid_seek_checks_exact_clip_schedule_and_reinitialization(self):
        rows = pair()
        for r in rows:
            r.update(textureClock="MEDIA3_RENDER_TIMESTAMP" if r["arm"]=="MEDIA3" else "NDK_BUFFER_PTS",
                     textureTargetsVerified=True,decoderInitializations=1, supersededTargetUs=8_530_000,
                     seekSteps=[dict(targetVerified=True,targetUs=t,firstTargetTexturePtsUs=t,firstSubmittedPtsUs=t,dispatchToSubmissionMs=50)
                                for t in (12_800_000,2_880_000)])
        data = dict(rapidSeekGroupEndsUs=[5_760_000,11_300_000,17_300_000], rapidSeekSampleSha256="e"*64,
                    adaptiveRendition=dict(continuousDecoder=dict(sha256="e"*64,durationUs=17_300_000)),
                    rapidSeekArms=rows,rapidSeekPairs=[MATCH])
        self.assertEqual(1,len(compare(data,"rapidSeek")["matched"]))
        data["rapidSeekSampleSha256"]="d"*64
        self.assertEqual(1,compare(data,"rapidSeek")["excluded"]["RAPID_SEEK_FIXTURE_MISMATCH"])
        rows[1]["decoderInitializations"]=2
        self.assertEqual("RAPID_SEEK_OR_DECODER_UNVERIFIED",evaluate(rows,MATCH,"rapidSeek"))
        rows[0]["seekSteps"][0]["firstSubmittedPtsUs"] += 120_001
        self.assertEqual("SEEK_TARGET_MISMATCH",evaluate(rows,MATCH,"rapidSeek"))

    def test_independent_rapid_fixture_can_qualify_without_resize_and_requires_same_authorized_sample(self):
        rows = pair()
        for row in rows:
            row.update(textureClock="MEDIA3_RENDER_TIMESTAMP" if row["arm"]=="MEDIA3" else "NDK_BUFFER_PTS",
                       textureTargetsVerified=True,decoderInitializations=1,supersededTargetUs=8640000,
                       sampleSha256="e"*64,
                       seekSteps=[dict(targetVerified=True,targetUs=t,firstTargetTexturePtsUs=t,
                                       firstSubmittedPtsUs=t,dispatchToSubmissionMs=50) for t in (12960000,2880000)])
        fixture = dict(scope="REPEATED_AUTHORIZED_CLEAR_GROUP",sourceSha256="a"*64,
                       sha256="e"*64,durationUs=17280000,frames=864)
        report = dict(sampleSha256="a"*64,sampleFrames=288,sampleDurationUs=5760000,
                      rapidSeekSampleSha256="e"*64,rapidSeekGroupEndsUs=[5760000,11520000,17280000],
                      rapidSeekFixture=fixture,rapidSeekArms=rows,rapidSeekPairs=[MATCH])
        self.assertEqual(1,len(compare(report,"rapidSeek")["matched"]))
        rows[1]["sampleSha256"]="f"*64
        self.assertEqual(1,compare(report,"rapidSeek")["excluded"]["RAPID_SEEK_FIXTURE_MISMATCH"])

    def test_incomplete_player_and_synthetic_are_never_promoted(self):
        with self.assertRaises(ValueError):
            audit(dict(scope="SYNTHETIC"))
        data = audit(dict(scope="AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP",
                          adaptiveRendition=dict(decoderTransitions="SEQUENTIAL_VIDEO_REOPEN")))
        self.assertEqual("MEDIA3",data["defaultPlayer"])
        self.assertEqual({},data["comparisons"])
        self.assertEqual("MISSING",data["continuousResize"])
        self.assertEqual("NONE",data["promotion"])

    def test_failed_audio_is_not_zero_underruns(self):
        data = faults(dict(arms=[dict(arm="RUST_NDK",nativeStatus=-33,sinkUnderruns=-1)]))["RUST_NDK"]
        self.assertEqual([-33],data["nativeFailures"])
        self.assertEqual(1,data["unmeasuredUnderruns"])
        self.assertIsNone(data["maxSkewUs"])

    def test_programme_av_pairs_recheck_audible_path_and_the_actual_fault_receipt(self):
        arms = [dict(row, ended=True, pcmSink=True, sinkUnderruns=0, audioCodecActual="aac",
                     firstSinkProgressMs=200, worstVideoToAudioSkewUs=15000,
                     decodedFrames=50, clockedFrames=50, textureUpdates=50, videoDecoderInitializations=1,
                     sampleRate=48000, channels=2, nativeStatus=0, sinkXruns=0,
                     sinkFramesWritten=48000, sinkFramesPresented=48000,
                     httpSource="MEDIA3_HTTP" if row["arm"]=="MEDIA3" else "RUST_SEEKABLE_HTTP_DESCRIPTOR",
                     httpBytes=8000, httpRequests=2, httpOriginErrors=0, httpPauseAtBytes=4000,
                     httpInterruptionReached=True, httpFaultFileOffset=4000,
                     httpPausePlacement="DURING_TEXTURE_OUTPUT") for row in pair()+pair()[::-1]]
        pairs = [MATCH,dict(MATCH,firstEngine="MEDIA3")]
        section = dict(sha256="a"*64, frames=50, requestedCodec="hevc", requestedAudioCodec="aac",
                       http=dict(arms=arms, pairs=pairs))
        result = programme_av_pairs(section, streamed=True)
        self.assertTrue(result["matched"])
        self.assertEqual("UNVERIFIED",result["physicalPresentation"])
        arms[0]["sinkUnderruns"] = 1
        arms[2]["httpInterruptionReached"] = False
        result = programme_av_pairs(section, streamed=True)
        self.assertFalse(result["matched"])
        self.assertEqual(["SINK_UNDERRUN","AV_HTTP_DELIVERY_UNVERIFIED"],[r["reason"] for r in result["rejected"]])
