package app.grandvisor

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class PlanA22ResumeTest {
    @Test fun steadyProtectionCannotChangeWithinOrAcrossWindows() {
        for (route in listOf("DRM","CLEAR")) {
            val scope = JSONObject().put("videoProtection",route)
            val report = JSONObject().put("resumeScope",scope)
            val samples = JSONArray().put(scope).put(scope)
            val row = JSONObject().put("start",scope).put("end",scope).put("samples",samples)
            fun result() = PlanA22Resume.windowResult(report,row,"OBSERVED")
            assertEquals("OBSERVED",result())
            for (other in listOf("UNKNOWN",if (route=="DRM") "CLEAR" else "DRM","")) {
                val changed = JSONObject().put("videoProtection",other)
                samples.put(1,changed)
                assertEquals("VIDEO_PROTECTION_UNVERIFIED",result())
                samples.put(1,scope)
                for (key in listOf("start","end")) {
                    row.put(key,changed)
                    assertEquals("VIDEO_PROTECTION_UNVERIFIED",result())
                    row.put(key,scope)
                }
            }
            row.put("samples",JSONArray())
            assertEquals("VIDEO_PROTECTION_UNVERIFIED",result())
            assertEquals("WARMUP_STALLED",PlanA22Resume.windowResult(report,row,"WARMUP_STALLED"))
        }
    }

    @Test fun productionSelectionSurvivesContinuitySetupAndRecovery() {
        for(name in listOf("A22_RESET_1","A22_CONTINUITY_0_TO_1","A22_REPLACE_2",
            "A22_RAPID_RESTORE_ONE_1","A22_BASELINE_RESTORE_ONE","A31_REPLACE_RECOVERY_3",
            "A31_RECOVERY_1_2")) assertTrue(name,PlanA22CampaignMode.productionSelection(name))
        for(name in listOf("A3_METADATA_WARM_RELEASE_1","A2_RESTORE_ONE","COLD_COMPOSITION_4"))
            assertFalse(name,PlanA22CampaignMode.productionSelection(name))
    }

    @Test fun publicationChecksEveryByteIncludingArchiveTail() {
        val bytes = ByteArray(200_000) { it.toByte() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        assertTrue(PlanA22Zip.verifyArchive(bytes.inputStream(),digest))
        assertFalse(PlanA22Zip.verifyArchive(bytes.copyOf(bytes.lastIndex).inputStream(),digest))
        bytes[180_000] = 1
        assertFalse(PlanA22Zip.verifyArchive(bytes.inputStream(),digest))
    }

    private fun scope()=JSONObject().put("resumeScope",JSONObject().put("sourceSha","a".repeat(40))
        .put("apkSha256","b".repeat(64)).put("networkKey","route").put("content",3).put("anchor",400L))
    @Test fun legacyEnvelopeRequiresExactIdentityAndLeavesOriginalUntouched() {
        val mode = PlanA22CampaignMode.COMPLETE
        val legacy = scope().put("run",123).put("campaignMode",mode.name)
        val current = scope()
        val before = legacy.toString()
        check(PlanA22Resume.admit(legacy,current,mode,mode.pairs(123)) is PlanA22Resume.Admission.Continue)
        check(current.getInt("migratedResumeSchema") == 0 && legacy.toString() == before)
        check(!PlanA22Resume.recognizedEnvelope(legacy.put("resumeSchema",32)))
        legacy.put("resumeSchema",30).getJSONObject("resumeScope").remove("networkKey")
        check(PlanA22Resume.admit(legacy,scope(),mode,mode.pairs(123)) is PlanA22Resume.Admission.Blocked)
    }

    @Test fun focusedUpgradeKeepsEarlierPairSeparateAndRunsOnlyThreeCases() {
        val mode = PlanA22CampaignMode.QUALIFICATION
        val pairs = mode.pairs(123)
        val metadata = pairs.single { it.factor == PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD }
        val selection = pairs.single { it.factor == PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE }
        val previous = scope().put("campaignMode", mode.name).put("run", 123)
        previous.getJSONObject("resumeScope").put("videoProtection", "CLEAR")
        val previousReceipts = JSONArray()
        PlanA22Resume.seal(previousReceipts, qualifiedPair(selection), selection, 123, true, true)
        assertEquals(1, previousReceipts.length())
        previous.put("sealedPairReceipts", previousReceipts)

        val current = scope().put("focusedFollowUp", true).put("artifactIdentityVerified", true)
            .put("networkRouteStable", true)
        current.getJSONObject("resumeScope").put("videoProtection", "CLEAR")
            .put("sourceSha", "c".repeat(40)).put("apkSha256", "d".repeat(64))
        val admitted = PlanA22Resume.admitFocused(previous, current, pairs) as PlanA22Resume.Admission.Continue
        assertEquals(0, admitted.receipts.length())
        val baseline = current.getJSONObject("focusedBaseline")
        assertEquals("b".repeat(64), baseline.getString("apkSha256"))
        assertEquals(selection.id, baseline.getJSONArray("pairIds").getString(0))
        val qualification = PlanA31Qualification.evaluate(current, pairs)
        assertEquals(metadata.id, qualification.getJSONArray("missingPairs").getString(0))
        assertEquals(1, qualification.getJSONArray("missingPairs").length())
        assertEquals(2, qualification.getJSONArray("missingContinuityRounds").length())
        assertEquals("PARTIAL", qualification.getString("screenResult"))
    }

    @Test fun focusedResumeReusesOnlyCurrentBuildMetadataAndNeverAcrossProtection() {
        val mode = PlanA22CampaignMode.QUALIFICATION
        val pairs = mode.pairs(123)
        val metadata = pairs.single { it.factor == PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD }
        val previous = scope().put("campaignMode", mode.name).put("run", 123)
        previous.getJSONObject("resumeScope").put("videoProtection", "CLEAR")
        val receipts = JSONArray()
        PlanA22Resume.seal(receipts, qualifiedPair(metadata), metadata, 123, true, true)
        assertEquals(1, receipts.length())
        previous.put("sealedPairReceipts", receipts)
        val clear = scope()
        clear.getJSONObject("resumeScope").put("videoProtection", "CLEAR")
        val same = PlanA22Resume.admitFocused(previous, clear, pairs) as PlanA22Resume.Admission.Continue
        assertEquals(setOf(metadata.id), PlanA22Resume.ids(same.receipts))
        val drm = scope()
        drm.getJSONObject("resumeScope").put("videoProtection", "DRM")
        val protected = PlanA22Resume.admitFocused(previous, drm, pairs) as PlanA22Resume.Admission.Continue
        assertEquals(0, protected.receipts.length())
        assertFalse(drm.optBoolean("adaptiveCanvasPreviouslyObserved"))
    }

    private fun qualifiedPair(pair: PlanA2AutomaticSchedule.Pairing): JSONArray {
        val renditions = JSONObject()
        repeat(pair.count) { renditions.put("channel-$it", JSONArray().put(1920).put(1080)) }
        val window = JSONObject().put("videoProtection", "CLEAR").put("presentationPath", "TEXTURE_VIEW")
            .put("outputDisplayId", 0).put("sourceRenditions", renditions).put("route", "LOCAL")
        val device = JSONObject().put("displayEvidenceScope", "ATTACHED_VIDEO_OUTPUT")
            .put("displayId", 0).put("displayModeId", 1).put("displayRefreshHz", 60)
        val sample = JSONObject().put("thermalStatus", 0).put("deviceEvidence", device)
        return JSONArray(listOf(false, true).map { candidate ->
            JSONObject().put("cell", pair.armId(candidate)).put("feeds", pair.count)
                .put("result", "OBSERVED").put("geometryVerdict", "PASS")
                .put("activationEvidence", if (candidate) "ACTUAL_PROCESS_EVENT_OBSERVED" else "CONTROL_REQUEST_ONLY")
                .put("durationMs", 12_000).put("advancedMs", 12_000).put("cpuMs", 500)
                .put("windowStartMediaMs", 4_000).put("targetMeasurementStartMs", 4_000)
                .put("start", window).put("end", window).put("samples", JSONArray().put(window))
                .put("systemSamples", JSONArray().put(sample))
        })
    }

    @Test fun exactScopeRequired() {
        assertTrue(PlanA22Resume.matches(scope(),scope()))
        for(key in listOf("sourceSha","apkSha256","networkKey","content","anchor")){
            val changed=scope()
            changed.getJSONObject("resumeScope").put(key,"changed")
            assertFalse(PlanA22Resume.matches(scope(),changed))
        }
        val invalid=scope().apply{getJSONObject("resumeScope").put("apkSha256",JSONObject.NULL)}
        assertFalse(PlanA22Resume.matches(invalid,invalid))
    }
    @Test fun mismatchReportsOnlyFieldNames() {
        val changed=scope().apply{getJSONObject("resumeScope").put("networkKey","different").put("extra","private")}
        assertEquals(listOf("extra","networkKey"),PlanA22Resume.mismatchKeys(scope(),changed))
        assertTrue(PlanA22Resume.mismatchKeys(scope(),scope()).isEmpty())
    }
    @Test fun persistedIntegralPlaybackSpeedMatchesLiveFloat() {
        val live=scope().apply{getJSONObject("resumeScope").put("speed",1f)}
        val persisted=JSONObject(live.toString()).apply{getJSONObject("resumeScope").put("speed",1)}
        assertTrue(PlanA22Resume.matches(persisted,live))
        persisted.getJSONObject("resumeScope").put("speed",1.5)
        assertEquals(listOf("speed"),PlanA22Resume.mismatchKeys(persisted,live))
        persisted.getJSONObject("resumeScope").put("speed","1")
        assertFalse(PlanA22Resume.matches(persisted,live))
    }

    @Test fun resumeNeverTurnsAnIncompatibleEmptyCheckpointIntoAFreshCampaign() {
        val saved = scope().put("resumeSchema",31).put("campaignMode","COMPLETE")
        val current = scope().apply { getJSONObject("resumeScope").put("content",4) }
        val result = PlanA22Resume.admit(saved,current,PlanA22CampaignMode.COMPLETE,
            PlanA22CampaignMode.COMPLETE.pairs(100)) as PlanA22Resume.Admission.Blocked
        assertTrue(result.reason.contains("content"))
        assertFalse(current.has("previousScenarioEvidence"))
        assertFalse(saved.has("resumeMismatchKeys"))
    }

    @Test fun compatibleCheckpointWithNoCompletedArmsStillContinuesItsOwnCampaign() {
        val saved = scope().put("resumeSchema",31).put("campaignMode","COMPLETE")
        val current = scope()
        val result = PlanA22Resume.admit(saved,current,PlanA22CampaignMode.COMPLETE,
            PlanA22CampaignMode.COMPLETE.pairs(100)) as PlanA22Resume.Admission.Continue
        assertEquals(0,result.receipts.length())
        assertTrue(current.has("previousScenarioEvidence"))
    }

    @Test fun apkUpgradeUsesPreviousReportOnlyForScheduling() {
        val prior=scope().put("campaignMode","COMPLETE")
        val current=scope()
        current.getJSONObject("resumeScope").put("sourceSha","c".repeat(40)).put("apkSha256","d".repeat(64))
        assertTrue(PlanA22Resume.followsPreviousBuild(prior,current))
        assertFalse(PlanA22Resume.matches(prior,current))
        current.getJSONObject("resumeScope").put("content",4)
        assertFalse(PlanA22Resume.followsPreviousBuild(prior,current))
    }

    @Test fun geometryNeedsEveryDistinctPositionAndItsOwnEdgeAndLockEvidence() {
        val positions=JSONArray()
        for (x in listOf(0,.5,1)) for (y in listOf(0,.5,1))
            for (s in listOf(.5,1,1.5)) for (r in listOf(0,45,90,180))
                positions.put(JSONObject().put("x",x).put("y",y).put("scale",s).put("turn",r)
                    .put("inside",true).put("edgeReached",true).put("result","GEOMETRY_PASS"))
        val geometry=JSONObject().put("result","PASS_INTERNAL_GEOMETRY").put("lockPreserved",true)
            .put("snapshotRoundTrip",true).put("positions",positions)
        geometry.put("referenceCanvases",PlanA31MapGeometry.run(floatArrayOf(0f,0f,120f,30f,99f,80f,0f,0f),
            androidx.compose.ui.unit.Density(2f),12f,1280f,600f,480f,330f))
        val report=JSONObject().put("mapGeometry",geometry)
        assertTrue(PlanA22Resume.completedGeometry(JSONObject(report.toString())))
        geometry.put("lockPreserved",false)
        assertFalse(PlanA22Resume.completedGeometry(report))
        geometry.put("lockPreserved",true)
        positions.getJSONObject(77).put("edgeReached",false)
        assertFalse(PlanA22Resume.completedGeometry(report))
        positions.getJSONObject(77).put("edgeReached",true)
        positions.put(107,positions.getJSONObject(0))
        assertFalse(PlanA22Resume.completedGeometry(report))
    }

    @Test fun observedHudLabelsCannotReplaceFullMatchedWindows() {
        val names=PlanA22CampaignMode.hudWindows.map { it.first }
        val windows=JSONArray()
        PlanA22CampaignMode.hudWindows.forEachIndexed { i,(name,flags) ->
            windows.put(JSONObject().put("name",name).put("result","OBSERVED").put("feeds",4)
                .put("map",flags.first).put("tower",flags.second).put("renderedBuffers",580)
                .put("requestedWindowMs",12000).put("windowStartElapsedMs",13000*i)
                .put("windowEndElapsedMs",13000*i+12000).put("durationMs",12000)
                .put("cpuObservationMs",12000).put("cpuMs",700).put("advancedMs",11990))
        }
        val report=JSONObject().put("baselineWindows",windows)
        assertTrue(PlanA22Resume.completedHud(report,names))
        val first = scope().put("baselineWindows",windows).put("networkRouteStable",true).put("artifactIdentityVerified",true)
        fun next(saved:JSONObject,mode:PlanA22CampaignMode=PlanA22CampaignMode.COMPLETE)=scope().also {
            PlanA22Resume.inheritPhases(saved,it,mode,false)
        }
        for (route in listOf("DRM","CLEAR")) {
            fun scoped() = scope().also { it.getJSONObject("resumeScope").put("videoProtection",route) }
            fun resume(saved: JSONObject) = scoped().also {
                PlanA22Resume.inheritPhases(saved,it,PlanA22CampaignMode.COMPLETE,false)
            }
            val source = JSONObject(first.toString()).put("resumeScope",scoped().getJSONObject("resumeScope"))
            assertFalse(resume(source).getBoolean("hudPreviouslyObserved"))
            for (i in names.indices) {
                val format = JSONObject().put("videoProtection",route)
                source.getJSONArray("baselineWindows").getJSONObject(i)
                    .put("start",format).put("end",format).put("samples",JSONArray().put(format))
            }
            val inherited = resume(resume(source))
            assertTrue(inherited.getBoolean("hudPreviouslyObserved"))
            inherited.getJSONObject("previousScenarioEvidence").getJSONArray("baselineWindows")
                .getJSONObject(0).getJSONArray("samples").getJSONObject(0).put("videoProtection","UNKNOWN")
            assertFalse(resume(inherited).getBoolean("hudPreviouslyObserved"))
        }
        val second = next(first)
        val third = next(JSONObject(second.toString()))
        assertTrue(third.getBoolean("hudPreviouslyObserved"))
        assertFalse(next(first,PlanA22CampaignMode.EXTENDED).getBoolean("hudPreviouslyObserved"))
        assertFalse(next(scope().put("hudPreviouslyObserved",true)).getBoolean("hudPreviouslyObserved"))
        third.getJSONObject("previousScenarioEvidence").getJSONArray("baselineWindows")
            .getJSONObject(0).put("cpuObservationMs",100)
        assertFalse(next(third).getBoolean("hudPreviouslyObserved"))
        val row=windows.getJSONObject(1)
        for ((key,value) in mapOf("durationMs" to 11999,"windowStartElapsedMs" to 200,
            "cpuObservationMs" to 0,"renderedBuffers" to 0,"feeds" to 1,"tower" to false,"name" to "AA_FIRST")) {
            val original=row.get(key)
            row.put(key,value)
            assertFalse(key,PlanA22Resume.completedHud(report,names))
            row.put(key,original)
        }
    }

    @Test fun aReadyLabelCannotReplaceAnActualQualityRestore() {
        val report=JSONObject()
        val data=JSONObject().put("sourceHeight",1080).put("requestedHeight",540).put("feedCount",4)
            .put("result","READY")
        report.put("exactRenditionTransition",data)
        assertFalse(PlanA22Resume.completedRendition(report))
        data.put("restored",true)
        assertTrue(PlanA22Resume.completedRendition(report))
        data.put("requestedHeight",720)
        assertFalse(PlanA22Resume.completedRendition(report))
        data.put("requestedHeight",540).put("result","INAPPLICABLE_NO_EXACT_1080_TO_540")
        assertFalse(PlanA22Resume.completedRendition(report))
    }

    private fun recordedCanvas():JSONObject {
        val counts=PlanA22CampaignMode.adaptiveProofCounts(8)
        val entries=JSONArray()
        counts.forEachIndexed { index,n ->
            entries.put(JSONObject().put("feeds",n).put("decodedSources",n).put("codedWidth",1920*n)
                .put("codedHeight",1088).put("exact1080And540Requested",index<3)
                .put("graphAndOutputsRetained",true).put("activeSourceHeights",JSONArray(
                    List(n){ if(it==0)1080 else 540 })))
        }
        return JSONObject().put("result","OBSERVED_INTERNAL_ONLY").put("actions",entries)
            .put("plannedCounts",JSONArray(listOf(1)+counts))
    }

    private fun action(name:String,count:Int,kept:Int):JSONObject {
        val windows=JSONArray()
        repeat(count) { index ->
            windows.put(JSONObject().put("source",index).put("expectedSource",index).put("tile",index)
                .put("retained",index<kept).apply {
                    if (index<kept) put("previousSource",index).put("previousTile",index)
                        .put("preCommandSwapUs",-5).put("previousSwapUs",10).put("previousPtsUs",90)
                        .put("retainedPtsAdvanced",true).put("retainedSwitchGapUs",90)
                }.put("firstPtsUs",100).put("secondPtsUs",200).put("firstSwapUs",100)
                .put("secondSwapUs",200).put("maxAdvancingGapUs",100).put("submittedFrames",2))
        }
        return JSONObject().put("result","READY").put("action",name)
            .put("uiVisibilityDurationMs",JSONObject(PlanA22UiVisibility.waitRoles.associateWith { 0 }))
            .put("programmeAudioContinuity",JSONObject().put("result","NO_AUDIO_DISRUPTION_EVENT_OBSERVED"))
            .put("motionEvidence",JSONObject().put("peakActiveVideoDecoders",1).put("ownerChanges",0)
                .put("eglWindowEvidence",JSONObject().put("sourceRevision",1).put("expectedRevision",1)
                    .put("result","ADVANCING_SUBMISSIONS").put("windows",windows)))
    }

    @Test fun protectedCampaignNeverRetriesOrCreditsTheClearOnlyCanvas() {
        fun report(route:String)=scope().also {
            it.getJSONObject("resumeScope").put("videoProtection",route)
            it.put("adaptiveCanvasSelection",recordedCanvas())
        }
        val drm=report("DRM")
        assertFalse(PlanA22Resume.completedCanvas(drm))
        assertEquals("REQUIRES_SEPARATE_CLEAR_REPLAY", PlanA22Resume.canvasDisposition(drm))
        assertEquals("REQUIRES_SEPARATE_CLEAR_REPLAY", PlanA22Resume.canvasDisposition(
            drm.put("adaptiveCanvasPreviouslyObserved",true)))
        assertEquals("OBSERVED_INTERNAL_ONLY",PlanA22Resume.canvasDisposition(report("CLEAR")))
        assertEquals("UNVERIFIED",PlanA22Resume.canvasDisposition(report("UNKNOWN")))
        assertFalse(PlanA22Resume.matches(report("UNKNOWN"),report("UNKNOWN")))
        assertFalse(PlanA22Resume.completedCanvas(report("UNKNOWN")))
        assertTrue(PlanA22Resume.matches(report("DRM"),report("DRM")))
    }

    private fun rapidProof(route:String)=JSONObject().put("seekDispatchObserved",true)
        .put("seekIssued",true).put("admitted",true).put("compositionPreparationObserved",true)
        .put("videoProtection",route).put("seekTargetMs",2000L)
        .put("firstPositionMs",2050L).put("lastPositionMs",2110L)
        .put("firstElapsedMs",100L).put("lastElapsedMs",160L).put("renderedDelta",2)

    @Test fun dispatchAloneCannotQualifyRapidRecoveryOnEitherRoute() {
        for (route in listOf("CLEAR","DRM")) {
            fun valid(p:JSONObject)=PlanA22Resume.rapidVerified(p,route)
            assertTrue(valid(JSONObject(rapidProof(route).toString())))
            assertFalse(valid(JSONObject().put("seekDispatchObserved",true)))
            assertFalse(valid(rapidProof(route).put("compositionPreparationObserved",false)))
            assertFalse(valid(rapidProof(route).put("videoProtection","UNKNOWN")))
            assertFalse(valid(rapidProof(route).put("lastPositionMs",2050)))
            assertFalse(valid(rapidProof(route).put("lastPositionMs",3000)))
            assertFalse(valid(rapidProof(route).put("renderedDelta",0)))
            assertFalse(valid(rapidProof(route).put("renderedDelta","2")))
        }
    }

    @Test fun protectedRoundNeedsMatchingVideoFormatsAndCannotQualifyClearCanvas() {
        fun route(name:String)=scope().also{it.getJSONObject("resumeScope").put("videoProtection",name)}
        val prior=route("DRM")
        assertFalse(PlanA22Resume.matches(prior,route("CLEAR")))
        assertFalse(PlanA22Resume.matches(prior,scope()))
        val rows=JSONArray()
        val mode=PlanA22CampaignMode.COMPLETE
        var last=1
        val growth=PlanA22CampaignMode.adaptiveProofCounts(8)
        PlanA22CampaignMode.continuityCounts(growth).forEachIndexed { index,count ->
            rows.put(action("A22_CONTINUITY_0_TO_$count",count,minOf(last,count)))
            last=count
            if(index==growth.size) rows.put(action("A22_REPLACE_0",4,3)).put(action("A22_RESTORE_AFTER_REPLACE_0",4,3))
        }
        val arm=JSONObject().put("index",0).put("candidate",false).put("result","OBSERVED_INTERNAL_ONLY")
            .put("actionStart",0).put("actionEnd",rows.length()).put("unsupportedCounts",JSONArray())
            .put("videoProtection","DRM").put("drmStartReady",true).put("adaptiveStartReady",false)
            .put("rapidSupersession",rapidProof("DRM"))
        prior.put("actions",rows).put("continuity",JSONArray().put(arm))
        fun verified()=PlanA22Resume.completedContinuity(prior,mode)
        assertTrue(verified().isEmpty())
        for(i in 0 until rows.length()) rows.getJSONObject(i).put("videoBefore","DRM").put("videoAfter","DRM")
        assertEquals(setOf(0),verified())
        assertFalse(PlanA22Resume.completedCanvas(prior))
        arm.put("drmStartReady",false)
        assertTrue(verified().isEmpty())
        arm.put("drmStartReady",true)
        rows.getJSONObject(1).put("videoAfter","CLEAR")
        assertTrue(verified().isEmpty())
    }

    @Test fun followupRechecksChangedPlaybackAndKeepsSameBuildReceipts() {
        val prior=scope().put("networkRouteStable",true).put("artifactIdentityVerified",true)
            .put("adaptiveCanvasSelection",recordedCanvas())
            .put("exactRenditionTransition",JSONObject().put("result","READY").put("restored",true)
                .put("sourceHeight",1080).put("requestedHeight",540).put("feedCount",4))
            .put("continuity",JSONArray().put(JSONObject().put("index",0).put("result","OBSERVED_INTERNAL_ONLY"))
                .put(JSONObject().put("index",1).put("result","OBSERVED_INTERNAL_ONLY"))
                .put(JSONObject().put("index",2).put("result","NOT_RUN_BUDGET")))
        val actions=JSONArray()
        prior.put("actions",actions)
        for (index in 0..1) {
            val arm=prior.getJSONArray("continuity").getJSONObject(index)
            arm.put("actionStart",actions.length()).put("adaptiveStartReady",true)
                .put("candidate",index==1).put("unsupportedCounts",JSONArray())
                .put("rapidSupersession",JSONObject().put("seekDispatchObserved",true))
            val canvas=if(index==0) PlanA22CampaignMode.adaptiveProofCounts(8) else emptyList()
            var previous=1
            PlanA22CampaignMode.continuityCounts(canvas).forEachIndexed { ordinal,n ->
                actions.put(action("A22_CONTINUITY_${index}_TO_$n",n,minOf(n,previous)))
                previous=n
                if (ordinal==canvas.size) {
                    actions.put(action("A22_REPLACE_$index",4,3)).put(action("A22_RESTORE_AFTER_REPLACE_$index",4,3))
                }
            }
            arm.put("actionEnd",actions.length())
        }
        val mode=PlanA22CampaignMode.QUALIFICATION
        val history=JSONObject(prior.toString()).put("run",123L).put("campaignMode",mode.name)
            .put("focusedFollowUp",true).put("requiresCacheableResponsePairs",JSONArray().put("A3_METADATA_PAYLOAD_4"))
        fun nextBuild(): JSONObject {
            val current=scope().put("focusedFollowUp",true)
            current.getJSONObject("resumeScope").put("sourceSha","d".repeat(40)).put("apkSha256","c".repeat(64))
            assertTrue(PlanA22Resume.admitFocused(history,current,mode.pairs(123)) is PlanA22Resume.Admission.Continue)
            return current
        }
        val focused=nextBuild()
        assertTrue(focused.optBoolean("metadataOnlyFollowUp"))
        assertFalse(focused.has("previouslyObservedContinuity"))
        assertEquals(2,PlanA31Qualification.evaluate(focused,mode.pairs(123)).getJSONArray("missingContinuityRounds").length())
        history.getJSONArray("actions").getJSONObject(0).getJSONObject("motionEvidence").put("ownerChanges",1)
        assertFalse(nextBuild().optBoolean("metadataOnlyFollowUp"))
        prior.put("geometryPreviouslyObserved",true)
        val upgraded=scope()
        PlanA22Resume.inheritPhases(prior,upgraded,PlanA22CampaignMode.COMPLETE,true)
        assertFalse(upgraded.getBoolean("geometryPreviouslyObserved"))
        assertFalse(upgraded.getBoolean("adaptiveCanvasPreviouslyObserved"))
        assertEquals("[]",upgraded.getJSONArray("previouslyObservedContinuity").toString())
        val sameBuild=scope()
        PlanA22Resume.inheritPhases(prior,sameBuild,PlanA22CampaignMode.COMPLETE,false)
        assertTrue(sameBuild.getBoolean("adaptiveCanvasPreviouslyObserved"))
        assertEquals("[0,1]",sameBuild.getJSONArray("previouslyObservedContinuity").toString())
        val second=scope()
        val handoff=JSONObject(sameBuild.toString())
        PlanA22Resume.inheritPhases(handoff,second,PlanA22CampaignMode.COMPLETE,false)
        assertEquals("[0,1]",second.getJSONArray("previouslyObservedContinuity").toString())
        val proof=second.getJSONObject("previousScenarioEvidence")
        assertFalse(proof.has("previousScenarioEvidence"))
        assertEquals(29,proof.getJSONArray("actions").length())
        proof.getJSONObject("exactRenditionTransition").put("restored",false)
        val third=scope()
        PlanA22Resume.inheritPhases(second,third,PlanA22CampaignMode.COMPLETE,false)
        assertEquals("[0]",third.getJSONArray("previouslyObservedContinuity").toString())
        assertFalse(third.getBoolean("renditionPreviouslyObserved"))
        proof.getJSONArray("actions").getJSONObject(0).getJSONObject("motionEvidence").put("ownerChanges",1)
        val broken=scope()
        PlanA22Resume.inheritPhases(second,broken,PlanA22CampaignMode.COMPLETE,false)
        assertEquals("[]",broken.getJSONArray("previouslyObservedContinuity").toString())
        prior.getJSONObject("adaptiveCanvasSelection").getJSONArray("actions").getJSONObject(0)
            .getJSONArray("activeSourceHeights").put(1,1080)
        assertFalse(PlanA22Resume.completedCanvas(prior))
        assertEquals(setOf(1),PlanA22Resume.completedContinuity(prior,PlanA22CampaignMode.COMPLETE))
        actions.getJSONObject(actions.length()-1).getJSONObject("motionEvidence").put("ownerChanges",1)
        assertTrue(PlanA22Resume.completedContinuity(prior,PlanA22CampaignMode.COMPLETE).isEmpty())
    }
}
