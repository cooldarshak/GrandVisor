import json
import unittest

from plan_a31_ownership import audit
from plan_a31_routes import sink_progress, output_callbacks, route_audit, series, snapshot, transitions


class SinkReceipts(unittest.TestCase):
    def test_clock_progress_and_disruptions(self):
        a = dict(owner=2, pauses=0, flushes=0, discontinuities=0, regressions=0,
                 acceptedBytes=100, sampledNs=25, positionUs=200)
        b = dict(a, acceptedBytes=150, sampledNs=50, positionUs=300)
        self.assertEqual("ADVANCING", sink_progress(a, b))
        for key in ("pauses","flushes","discontinuities","regressions"):
            self.assertEqual("DISRUPTION", sink_progress(a, dict(b, **{key:1})))
        for key in ("acceptedBytes","sampledNs","positionUs"):
            self.assertEqual("NO_PROGRESS", sink_progress(a, dict(b, **{key:a[key]})))
        self.assertEqual("UNVERIFIED", sink_progress(a, dict(b, sampledNs=5)))
        self.assertEqual("UNVERIFIED", sink_progress(a, None))
        self.assertEqual("OWNER_CHANGED", sink_progress(a, dict(b, owner=4)))


def frame(**extra):
    values = dict(route="CLEAR_FINITE", decoderMode="SINGLE", feedCount=4,
                  localActiveVideoDecoders=1, hostGeneration=10, installedAtlasGeneration=2,
                  submittedAtlasGeneration=2, submittedAtlasFrames=50, decodedAtlasSourceCount=4,
                  installedAtlasCodecFormatId="group", presentedCodecFormatId="group",
                  elapsedMs=10, monoNs=100, seekDispatch=1,
                  finiteReplayMetadataPayloadOwnership=dict(heapBytes=5, nativeLeaseBytes=4, logicalBytes=9))
    values.update(extra)
    return values


class Routes(unittest.TestCase):
    def test_avc_handoff_reconciles_external_codec_without_promoting_transition_samples(self):
        player = dict(id=42, materialized=True, protectedOffer=False, videoDecoders=0, audioDecoders=1,
                      videoEvents=2, audioEvents=1, roles=["SELECTED"], output="UNATTACHED")
        codec = dict(generation=7, owned=1, live=[7], running=[7], releaseFailures=0)
        active = frame(route="AVC_SINGLE_ACTIVE", archiveCompatibility="SINGLE_ACTIVE", avcDecoderOwners=codec,
                       localPlaybackOwners=[player], videoProtection="CLEAR")
        observed = snapshot(active)
        self.assertEqual([], observed["findings"])
        self.assertEqual("AVC_SINGLE_ACTIVE", observed["route"])
        self.assertEqual("SINGLE_RUNNING_AT_SAMPLE", observed["avcDecoderState"])
        self.assertEqual("UNKNOWN", observed["localFormatProtection"])
        self.assertEqual(codec, observed["avcDecoderOwners"])
        idle = dict(generation=0, owned=0, live=[], running=[], releaseFailures=0)
        for phase, receipt, ordinary in (("PREPARING", idle, 1), ("OVERLAP", codec, 1),
                                         ("HANDOFF", idle, 0), ("RETIRING", dict(codec, running=[]), 0)):
            data = dict(active, route="AVC_"+phase, archiveCompatibility=phase, avcDecoderOwners=receipt,
                        localPlaybackOwners=[dict(player, videoDecoders=ordinary)],
                        localActiveVideoDecoders=ordinary+receipt["owned"])
            with self.subTest(phase=phase):
                self.assertEqual([], snapshot(data)["findings"])
                self.assertEqual("TRANSITION", snapshot(data)["avcDecoderState"])
                self.assertEqual(data["route"], snapshot(data)["route"])
        self.assertIn("UNKNOWN_ROUTE", snapshot(dict(active, route="AVC_ACTIVE"))["findings"])
        self.assertIn("AVC_PHASE_MISMATCH", snapshot(dict(active, archiveCompatibility="HANDOFF"))["findings"])
        legacy = dict(active, avcCodecOwnership="generation=7 owned=1 running=1")
        del legacy["avcDecoderOwners"]
        self.assertEqual(["AVC_SINGLE_ACTIVE_UNVERIFIED"], snapshot(legacy)["findings"])
        self.assertEqual("UNVERIFIED", snapshot(legacy)["avcDecoderState"])
        for change in (dict(localPlaybackOwners=None), dict(localActiveVideoDecoders=True),
                       dict(avcGeneration=8), dict(decoderMode="MULTIPLE"),
                       dict(avcDecoderOwners=dict(codec, generation=8)),
                       dict(avcDecoderOwners=dict(codec, running=[])),
                       dict(localPlaybackOwners=[dict(player, videoDecoders=1)])):
            self.assertIn("AVC_SINGLE_ACTIVE_UNVERIFIED", snapshot(dict(active, **change))["findings"])
        self.assertIn("DECODER_OWNER_COUNT_MISMATCH", snapshot(dict(active, localActiveVideoDecoders=2))["findings"])
        failure = dict(codec, releaseFailures=1, owned=2)
        bad = snapshot(dict(active, avcDecoderOwners=failure, localActiveVideoDecoders=2))
        self.assertIn("AVC_DECODER_RELEASE_FAILURE", bad["findings"])
        self.assertNotIn("DECODER_OWNER_COUNT_MISMATCH", bad["findings"])
        self.assertIn("AVC_SINGLE_ACTIVE_UNVERIFIED", bad["findings"])

    def test_avc_generation_receipts_are_validated_before_comparing_samples(self):
        codec = dict(generation=7, owned=1, live=[7], running=[7], releaseFailures=0)
        before = frame(route="AVC_HANDOFF", avcDecoderOwners=codec)
        after = dict(before, elapsedMs=20, monoNs=200, avcDecoderOwners=dict(codec, generation=8, live=[8], running=[8]))
        self.assertIn("AVC_GENERATION_CHANGED", transitions(before, after))
        self.assertIn("AVC_GENERATION_RESET", transitions(after, before))
        self.assertEqual({"TRANSITION": 2}, series([before, after])["avcDecoderStates"])
        for invalid in (None, {}, dict(codec, live=[True]), dict(codec, live=[0]), dict(codec, running=[8]),
                        dict(codec, generation=True), dict(codec, owned=True), dict(codec, owned=2),
                        dict(codec, releaseFailures=-1), dict(codec, releaseFailures=False),
                        dict(codec, live=[7, 6], owned=2), dict(codec, live=[7, 7], owned=2),
                        dict(codec, running=[7, 7]), dict(codec, running=[[]]), dict(codec, running=[6]),
                        dict(codec, generation=6), dict(codec, generation=1, owned=2, live=[], running=[], releaseFailures=2)):
            wrong = dict(before, avcDecoderOwners=invalid)
            self.assertIn("INVALID_AVC_DECODER_OWNERS", snapshot(wrong)["findings"])
            self.assertIsNone(snapshot(wrong)["avcDecoderOwners"])
            self.assertNotIn("AVC_GENERATION_CHANGED", transitions(wrong, after))

    def test_avc_callbacks_follow_codec_generation_and_leave_video_output_unverified(self):
        codec = dict(generation=7, owned=1, live=[7], running=[7], releaseFailures=0)
        player = dict(id=42, videoDecoders=0, videoEvents=4, playing=True,
                      output="DIRECT_SURFACE_VIEW", surfaceGeneration=3, displayId=0)
        edge = dict(avcPhase="SINGLE_ACTIVE", avcDecoderOwners=codec, video=player, activeVideoDecoders=1, monoNs=101)
        def callbacks(**changes):
            return output_callbacks(dict(tapMonotonicNs=100, outputCallbacksBefore=edge,
                                         outputCallbacksAfter=dict(edge, monoNs=125, **changes)))
        same = callbacks()
        self.assertTrue(same["oneDecoderEndpoints"])
        self.assertEqual("AVC_SAME_GENERATION_AT_ENDPOINTS", same["decoder"]["state"])
        self.assertEqual("AVC_OUTPUT_UNVERIFIED", same["video"])
        recycled = callbacks(avcDecoderOwners=dict(codec, generation=8, live=[8], running=[8]))
        self.assertEqual("AVC_GENERATION_CHANGED", recycled["decoder"]["state"])
        self.assertEqual(8, recycled["decoder"]["afterGeneration"])
        for change in (dict(avcPhase=None), dict(avcPhase="OVERLAP"), dict(video=dict(player, videoDecoders=1)),
                       dict(avcDecoderOwners=None), dict(avcDecoderOwners=dict(codec, running=[])),
                       dict(activeVideoDecoders=2), dict(avcGeneration=6)):
            result = callbacks(**change)
            self.assertEqual("AVC_ENDPOINTS_UNVERIFIED", result["decoder"]["state"])
            self.assertFalse(result["oneDecoderEndpoints"])
        ordinary = dict(edge, avcPhase=None, avcDecoderOwners=dict(codec, owned=0, live=[], running=[]),
                        video=dict(player, videoDecoders=1))
        direct = output_callbacks(dict(tapMonotonicNs=100, outputCallbacksBefore=ordinary,
                                       outputCallbacksAfter=dict(ordinary, monoNs=120)))
        self.assertEqual("NO_OBSERVED_RECREATION", direct["decoder"]["state"])
        changed = dict(ordinary, monoNs=120, avcDecoderOwners=dict(ordinary["avcDecoderOwners"], generation=8))
        interval = output_callbacks(dict(tapMonotonicNs=100, outputCallbacksBefore=ordinary,
                                         outputCallbacksAfter=changed))
        self.assertEqual("AVC_ENDPOINTS_UNVERIFIED", interval["decoder"]["state"])

    def test_graph_name_and_licence_offer_are_not_decoder_protection(self):
        rolling = frame(route="PROTECTED_REPLAY", videoProtection="CLEAR", protectedOffer=True)
        drm = dict(rolling, elapsedMs=20, monoNs=200, videoProtection="DRM")
        self.assertEqual("CLEAR", snapshot(rolling)["localFormatProtection"])
        self.assertEqual("UNKNOWN", snapshot(frame(route="PROTECTED_REPLAY"))["localFormatProtection"])
        self.assertEqual("UNKNOWN", snapshot(dict(drm, localActiveVideoDecoders=0))["localFormatProtection"])
        self.assertEqual("REMOTE_UNVERIFIED", snapshot(dict(drm, route="GOOGLE_CAST"))["localFormatProtection"])
        self.assertIn("CLEAR_GRAPH_WITH_DRM_FORMAT", snapshot(frame(videoProtection="DRM"))["findings"])
        window = series([rolling, drm])
        self.assertEqual({"CLEAR": 1, "DRM": 1}, window["localFormatProtection"])
        self.assertEqual(1, window["changes"]["LOCAL_FORMAT_PROTECTION_CHANGED"])
        self.assertNotIn("LOCAL_FORMAT_PROTECTION_CHANGED", transitions(rolling, frame()))

    def test_programme_restart_is_distinct_from_unchanged_video_owner(self):
        owner=dict(id=5,videoEvents=3,audioEvents=1,audioTrackEvents=1,audioPositionStarts=2,
                   audioUnderruns=0,audioSinkErrors=0,audioTracks=1,playing=True,
                   output="COMPOSED_TEXTURE_VIEW",surfaceGeneration=1,displayId=0)
        edge=dict(activeVideoDecoders=1,audible=True,video=owner,programme=dict(owner,id=7))
        before=dict(edge,monoNs=101)
        after=dict(edge,monoNs=110,programme=dict(edge["programme"],audioTrackEvents=3))
        trace=dict(tapMonotonicNs=100,outputCallbacksBefore=before,outputCallbacksAfter=after)
        result=output_callbacks(trace)
        self.assertTrue(result["oneDecoderEndpoints"])
        self.assertEqual("NO_CHANGE_IN_SAMPLED_CALLBACKS",result["video"])
        self.assertEqual("CALLBACK_CHANGE",result["programme"])
        self.assertEqual(2,result["programmeDeltas"]["audioTrackEvents"])
        after["programme"]=dict(edge["programme"],playing=False)
        after["video"]=dict(owner,surfaceGeneration=2)
        result=output_callbacks(trace)
        self.assertEqual("PLAYOUT_UNOBSERVED",result["programme"])
        self.assertEqual("OUTPUT_CHANGED_OR_UNATTACHED",result["video"])
        self.assertIsNone(output_callbacks(dict(trace,tapMonotonicNs=105)))

    def test_same_owner_recreation_cannot_hide_behind_one_decoder_endpoints(self):
        player=dict(id=7,videoEvents=3,videoDecoders=1)
        edge=dict(activeVideoDecoders=1,video=player,monoNs=104)
        def inspect_decoder(**changes):
            trace=dict(tapMonotonicNs=100,outputCallbacksBefore=edge,
                       outputCallbacksAfter=dict(edge,monoNs=118,video=dict(player,**changes)))
            return output_callbacks(trace)["decoder"]
        self.assertEqual("NO_OBSERVED_RECREATION",inspect_decoder()["state"])
        self.assertEqual(dict(state="RECREATION_CONSISTENT",events=4,callbackPairs=2),
                         inspect_decoder(videoEvents=7))
        self.assertEqual("UNBALANCED_CALLBACKS",inspect_decoder(videoEvents=4)["state"])
        self.assertEqual("COUNTER_RESET",inspect_decoder(videoEvents=1)["state"])
        self.assertEqual("VIDEO_OWNER_CHANGED",inspect_decoder(id=8)["state"])
        for value in (0,2,True,None):
            self.assertEqual("SINGLE_DECODER_ENDPOINTS_UNPROVEN",inspect_decoder(videoDecoders=value)["state"])

    def test_live_snapshot_never_substitutes_for_final_receipt(self):
        player=dict(id=3,videoEvents=1,videoDecoders=1)
        edge=dict(activeVideoDecoders=1,video=player,monoNs=120)
        trace=dict(id=6,tapMonotonicNs=100,outcome="IN_PROGRESS",outputCallbacksBefore=edge,
                   outputCallbacksAtSnapshot=dict(edge,monoNs=150,video=dict(player,videoEvents=3)))
        self.assertEqual("SAME_TAP_IN_PROGRESS",output_callbacks(trace)["scope"])
        self.assertEqual("RECREATION_CONSISTENT",output_callbacks(trace)["decoder"]["state"])
        self.assertIsNone(output_callbacks(dict(trace,outcome="COMPLETE")))
        self.assertIsNone(output_callbacks(dict(trace,outputCallbacksAtSnapshot=edge)))
        trace["outputCallbacksAfter"]=dict(edge,monoNs=200)
        self.assertEqual("NO_OBSERVED_RECREATION",
                         output_callbacks(dict(trace,outcome="COMPLETE"))["decoder"]["state"])

    def test_remote_sender_relay_and_viewer_are_distinct(self):
        owner=dict(viewerOutput="RECEIVER",castSender="PITWALL_CAST",selectionOwner="KOTLIN",
                   senderSources=["ARCHIVE_RELAY"],radioPlayer=False,radioPlaying=False,externalDisplayRequested=False)
        old=frame(routeOwners=dict(owner,viewerOutput="PIP",castSender="NONE",senderSources=[]))
        new=frame(routeOwners=owner,receiverHandedOff=True)
        self.assertIn("viewerOutput_CHANGED",transitions(old,new))
        self.assertIn("senderSources_CHANGED",transitions(old,new))
        self.assertEqual(["ARCHIVE_RELAY"],snapshot(new)["routeOwners"]["senderSources"])
        self.assertIn("RETAINED_CAST_SOURCE_AFTER_SENDER",
                      snapshot(frame(routeOwners=dict(owner,castSender="NONE")))["findings"])

    def test_requested_rust_owner_does_not_hide_a_platform_fallback(self):
        owner = dict(viewerOutput="VIEWER",castSender="NONE",senderSources=[],radioPlayer=False,
                     radioPlaying=False,externalDisplayRequested=False,selectionOwner="KOTLIN",
                     selectionOwnerRequested="RUST_CANDIDATE",
                     selectionAuthority=dict(epoch=3,nativeDecisions=2,referenceDecisions=4))
        observed = snapshot(frame(routeOwners=owner))
        self.assertEqual("KOTLIN",observed["routeOwners"]["selectionOwner"])
        self.assertIn("SELECTION_AUTHORITY_FALLBACK",observed["findings"])
        owner["selectionAuthority"]["nativeDecisions"] = True
        self.assertIn("INVALID_SELECTION_AUTHORITY_RECEIPT",snapshot(frame(routeOwners=owner))["findings"])

    def test_google_receiver_samples_bind_a_fresh_counter_to_the_exact_load(self):
        receipt = dict(scope="SAMPLED_RECEIVER_MEDIA", loadId="current-load", sequence=1,
                       receiverElapsedMs=1000, senderArrivalElapsedMs=4600, ageMs=150,
                       positionMs=100, bufferedAheadMs=6000, readyState=4, paused=0, seeking=0,
                       totalFrames=100, droppedFrames=2)
        before = frame(route="GOOGLE_CAST", receiverLoadId="current-load", googleReceiverMedia=receipt,
                       localActiveVideoDecoders=0, receiverConfirmed=True, receiverHandedOff=True)
        later = dict(receipt, sequence=2, receiverElapsedMs=6000, senderArrivalElapsedMs=9600, totalFrames=350)
        after = dict(before, googleReceiverMedia=later)
        self.assertEqual(350,snapshot(after)["googleReceiverMedia"]["totalFrames"])
        self.assertNotIn("loadId",snapshot(after)["googleReceiverMedia"])
        self.assertIn("GOOGLE_RECEIVER_FRAME_COUNTER_ADVANCED",transitions(before,after))
        self.assertIn("GOOGLE_RECEIVER_SAMPLE_REORDERED",transitions(after,before))
        for invalid in (dict(later,loadId="old-load"),dict(later,ageMs=12001),dict(later,totalFrames=True)):
            wrong = snapshot(dict(after,googleReceiverMedia=invalid))
            self.assertIsNone(wrong["googleReceiverMedia"])
            self.assertIn("INVALID_GOOGLE_RECEIVER_MEDIA_RECEIPT",wrong["findings"])

    def test_pitwall_decoder_receipts_keep_load_epoch_and_generation_together(self):
        receipt = dict(scope="SAMPLED_RECEIVER_DECODER_CALLBACKS", loadId="receiver-load", clockEpoch=4,
                       receiverElapsedMs=1000, senderArrivalElapsedMs=4600, ageMs=100, generation=2,
                       activeVideoDecoders=1, renderedVideoBuffers=100, droppedVideoBuffers=2)
        before = frame(route="PITWALL_CAST", receiverLoadId="receiver-load", receiverClockEpoch=4,
                       localActiveVideoDecoders=0, receiverConfirmed=True, receiverHandedOff=True, pitwallReceiverDecoder=receipt)
        later = dict(receipt, receiverElapsedMs=1250, senderArrivalElapsedMs=4850, renderedVideoBuffers=110)
        after = dict(before, pitwallReceiverDecoder=later)
        self.assertIn("PITWALL_RECEIVER_SINGLE_DECODER_BUFFERS_ADVANCED",transitions(before,after))
        new_owner = dict(after, pitwallReceiverDecoder=dict(later,generation=3))
        self.assertNotIn("PITWALL_RECEIVER_SINGLE_DECODER_BUFFERS_ADVANCED",transitions(before,new_owner))
        bad_epoch = snapshot(dict(after, receiverClockEpoch=5))
        self.assertIn("INVALID_PITWALL_RECEIVER_DECODER_RECEIPT",bad_epoch["findings"])
        two = snapshot(dict(after,pitwallReceiverDecoder=dict(later,activeVideoDecoders=2)))
        self.assertIn("MULTIPLE_PITWALL_RECEIVER_VIDEO_DECODERS",two["findings"])

    def test_counted_once_and_conflicting_copy_never_selected(self):
        item = dict(actionId="521:2", action="CHANGE", result="FAILED", before=frame(),
                    after=frame(feedCount=8, decodedAtlasSourceCount=2))
        report = dict(run=521, actions=[item], cells=[dict(cell="one", actions=[dict(item)])])
        summary = audit(report)["sampledRoutes"]
        self.assertEqual(1, summary["copiesIgnored"])
        self.assertEqual(1, summary["endpointFindings"]["CODED_SLOTS_DIFFER_FROM_SELECTION"])
        self.assertEqual(1, summary["metadataEndpoints"])
        self.assertIn("SELECTION_SIZE_CHANGED", summary["actions"][0]["changes"])
        report["cells"][0]["actions"][0]["after"] = frame(localActiveVideoDecoders=True)
        result = route_audit(report)
        self.assertEqual(["521:2"], result["conflicts"])
        self.assertEqual([], result["actions"])
        self.assertEqual([], route_audit(dict(actions=[item, item]))["actions"])

    def test_same_count_and_generation_do_not_hide_a_failed_replacement(self):
        def change(n, action, fmt, result):
            return dict(actionId=f"5:{n}", action=action, result=result, before=frame(),
                        after=frame(installedAtlasCodecFormatId=fmt))
        report = route_audit(dict(actions=[
            change(1, "A22_REPLACE_1", "new", "READY"),
            change(2, "A22_RESTORE_AFTER_REPLACE_1", "group", "FAILED"),
            change(3, "A22_REPLACE_2", None, "FAILED")]))
        self.assertEqual({"CHANGED":1,"UNCHANGED":1,"UNOBSERVED":1},report["replacementFormats"])
        self.assertEqual(["INSTALLED_FORMAT_CHANGED"], report["actions"][0]["changes"])
        self.assertEqual({"READY":1, "FAILED":2}, report["actionOutcomes"])
        self.assertEqual("UNVERIFIED",report["visualContinuity"])

    def test_direct_multiview_is_different_from_intentional_multiple(self):
        direct = frame(route="DIRECT_REPLAY")
        self.assertIn("MULTIVIEW_ON_DIRECT_ROUTE", snapshot(direct)["findings"])
        allowed = snapshot(dict(direct, decoderMode="MULTIPLE", localActiveVideoDecoders=3))
        self.assertEqual("MULTIPLE_REPLAY", allowed["route"])
        self.assertFalse(allowed["findings"])
        for route in ("DIRECT_LIVE", "PROTECTED_LIVE", "PROTECTED_REPLAY"):
            self.assertEqual(route, snapshot(frame(route=route, feedCount=1))["route"])

    def test_receiver_handoff_is_distinct_and_raw_load_id_is_not_reprinted(self):
        for route in ("PITWALL_CAST", "GOOGLE_CAST"):
            f = frame(route=route, receiverHandedOff=True, receiverLoadId="private", receiverConfirmed=True)
            output = snapshot(f)
            self.assertNotIn("private", json.dumps(output))
            self.assertEqual(["LOCAL_DECODER_AFTER_HANDOFF"], output["findings"])
            self.assertEqual([], snapshot(dict(f, localActiveVideoDecoders=0))["findings"])
            self.assertIn("UNCONFIRMED_HANDOFF",snapshot(dict(f,receiverConfirmed=False))["findings"])
        self.assertIn("CONFLICTING_LOCAL_AND_REMOTE_ROLE", snapshot(frame(receiverHandedOff=True))["findings"])

    def test_codec_inventory_requires_distinct_owner_rows_and_reconciles_counts(self):
        row = dict(id=42, materialized=True, protectedOffer=False, videoDecoders=1, audioDecoders=1,
                   videoEvents=2, audioEvents=4, roles=["SELECTED"],output="DIRECT_SURFACE_VIEW")
        old = frame(localPlaybackOwners=[row])
        self.assertEqual([row],snapshot(old)["localOwners"])
        with_dupe = frame(localPlaybackOwners=[row,row])
        self.assertIn("INVALID_DECODER_OWNER_INVENTORY",snapshot(with_dupe)["findings"])
        self.assertIsNone(snapshot(with_dupe)["localOwners"])
        extra = dict(row,id=43,roles=[])
        changed = frame(localPlaybackOwners=[row,extra])
        self.assertCountEqual(["DECODER_OWNER_COUNT_MISMATCH","UNSELECTED_VIDEO_OWNER"],snapshot(changed)["findings"])
        self.assertIn("LOCAL_OWNER_SET_CHANGED", transitions(old,changed))
        self.assertIn("LOCAL_OWNER_COUNTER_RESET", transitions(old,frame(localPlaybackOwners=[dict(row,videoEvents=0)])))
        hidden = frame(localPlaybackOwners=[dict(row,materialized=False)])
        self.assertIn("UNMATERIALIZED_PLAYER_OWNS_OUTPUT",snapshot(hidden)["findings"])

    def test_missing_identity_changed_format_and_accounting(self):
        self.assertEqual([], snapshot(frame())["findings"])
        invalid = snapshot(frame(submittedAtlasGeneration=1, localActiveVideoDecoders=2,
                                 presentedCodecFormatId="old", finiteReplayMetadataPayloadOwnership=dict(
                                     heapBytes=5, nativeLeaseBytes=6, logicalBytes=9)))
        self.assertIsNone(invalid["metadataBytes"])
        self.assertCountEqual(["SUBMISSION_GENERATION_DIFFERS", "SINGLE_DECODER_COUNT_MISMATCH",
                               "PRESENTED_FORMAT_DIFFERS", "UNACCOUNTED_METADATA_BYTES"], invalid["findings"])
        self.assertIn("MISSING_LOCAL_DECODER_COUNT", snapshot(frame(localActiveVideoDecoders=True))["findings"])
        self.assertIn("MISSING_SNAPSHOT", snapshot(None)["findings"])
        self.assertIn("CODEC_PRESENTATION_UNOBSERVED",snapshot(frame(presentedCodecFormatId=None))["findings"])

    def test_timing_and_audio_counters_do_not_cross_owner_or_unknown_clock(self):
        before = frame(decoderLifecycle=dict(audioUnderruns=0))
        after = frame(elapsedMs=15, monoNs=200, decoderLifecycle=dict(audioUnderruns=1))
        self.assertIn("audioUnderruns_INCREASE", transitions(before, after))
        self.assertEqual(["HOST_CHANGED"], transitions(before, dict(after,hostGeneration=11)))
        self.assertFalse(series([before,None,after])["changes"])
        window = series([after,before])
        self.assertEqual(1,window["findings"]["SAMPLE_CLOCK_REORDERED"])
        self.assertFalse(window["changes"])

    def test_manual_route_never_confers_packaged_or_physical_acceptance(self):
        report = audit(dict(kind="REAL_ROUTE_OBSERVATION", samples=[frame(), frame(route="MISSING")]))
        self.assertFalse(report["identified"])
        sampled = report["sampledRoutes"]
        self.assertEqual(1, sampled["windows"][0]["findings"]["UNKNOWN_ROUTE"])
        self.assertFalse(sampled["receiverDecodeVerified"])
        self.assertEqual("UNVERIFIED",sampled["visualContinuity"])
        self.assertEqual("UNVERIFIED",sampled["ownershipClosure"])
