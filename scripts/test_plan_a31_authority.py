import hashlib
import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from plan_a31_authority import check_runtime, check_source, load_manifest, reconcile
from plan_a31_taps import input_stages, read


class OwnershipManifestTest(unittest.TestCase):
    def setUp(self):
        self.manifest = load_manifest()

    def test_manifest_anchors_and_unexercised_operations(self):
        self.assertEqual(check_source(self.manifest), {"status": "ANCHORS_PRESENT", "findings": []})
        evidence = reconcile(self.manifest, [])
        self.assertEqual(evidence["status"], "UNVERIFIED")
        self.assertTrue(all(row["status"] == "UNEXERCISED" for row in evidence["operations"].values()))

    def test_avc_hold_keeps_missing_active_routes_and_validates_existing_receipts(self):
        prefix = ("A31_OWNER session=s owner=1 sequence=1 operation=archive.avc.stitch generation=2 ticket=0 "
                  "invoked=true accepted=true consumed=true reference=false route=AVC_VIDEO_QUEUE reason=NONE")
        full = reconcile(self.manifest, [prefix])
        active = reconcile(self.manifest, [prefix], exclude_avc=True)
        self.assertEqual(full["operations"], active["operations"])
        self.assertEqual(full["status"], active["status"])
        self.assertEqual(4, len(active["coverage"]["heldNativeRoutes"]))
        self.assertIn("archive.avc.stitch/AVC_VIDEO_QUEUE", active["coverage"]["heldNativeRoutes"])
        self.assertNotIn("archive.avc.stitch/AVC_VIDEO_QUEUE", active["coverage"]["missingNativeRoutes"])
        self.assertIn("origin.admit/PROGRAMME", active["coverage"]["missingNativeRoutes"])
        self.assertEqual("FAIL", reconcile(self.manifest, [prefix, prefix.replace("sequence=1", "sequence=2")],
                                           exclude_avc=True)["status"])

    def test_avc_consumption_has_one_identity_per_operation_even_with_new_sequence(self):
        def event(seq, operation, route, generation=3, ticket=0):
            return (f"A31_OWNER session=s owner=1 sequence={seq} operation=archive.avc.{operation} "
                    f"generation={generation} ticket={ticket} invoked=true accepted=true consumed=true "
                    f"reference=false route={route} reason=NONE")
        records = [event(1, "timing", "AVC_GOP_PLAN", generation=0, ticket=1),
                   event(2, "stitch", "AVC_VIDEO_QUEUE"),
                   event(3, "planes", "AVC_I420_POOL")]
        # A plane sample may arrive without adjoining queue events. The same
        # token in another operation or codec generation is independent.
        valid = records + [event(7, "planes", "AVC_I420_POOL", generation=4),
                           event(9, "planes", "AVC_I420_POOL", ticket=100),
                           records[2].replace("owner=1", "owner=2"),
                           records[2].replace("session=s", "session=t")]
        report = reconcile(self.manifest, reversed(valid))
        self.assertEqual("OBSERVED_RECEIPTS_ONLY", report["status"])
        self.assertEqual(5, report["operations"]["archive.avc.planes"]["consumed"])
        for i, line in enumerate(records, 1):
            duplicate = line.replace(f"sequence={i}", "sequence=11")
            result = reconcile(self.manifest, [line, duplicate])
            self.assertEqual("FAIL", result["status"])
            self.assertIn("DUPLICATE_AVC_CONSUMPTION", result["findings"][0]["findings"])
            op = result["findings"][0]["operation"]
            self.assertEqual(1, result["operations"][op]["consumed"])
            for bad in (line + " effect=FAILED", line + " effect=COMPLETED",
                        line.replace("route=AVC_", "route=OTHER_"), line.replace("reason=NONE", "reason=STALE"),
                        line.replace("reason=NONE", "reason=NATIVE_REFUSED"), line.replace("invoked=true", "invoked=false"),
                        line.replace("consumed=true", "consumed=false"), line.replace("reference=false", "reference=true")):
                with self.subTest(line=bad):
                    rejected = reconcile(self.manifest, [bad])
                    self.assertEqual("FAIL", rejected["status"])
                    self.assertEqual({"status": "UNEXERCISED"}, rejected["operations"][op])
        for bad in (records[0].replace("ticket=1", "ticket=0"), records[1].replace("generation=3", "generation=0"),
                    records[2].replace("ticket=0", "ticket=00"), records[1].replace("ticket=0", f"ticket={2**63}")):
            self.assertEqual("FAIL", reconcile(self.manifest, [bad])["status"])

    def test_partial_idle_and_historical_avc_do_not_claim_native_coverage(self):
        op = "archive.avc.stitch"
        line = (f"A31_OWNER session=s owner=1 sequence=2 operation={op} generation=2 ticket=0 "
                "invoked=true accepted=true consumed=true reference=false route=AVC_VIDEO_QUEUE reason=NONE")
        old = dict(self.manifest, operations=[r for r in self.manifest["operations"] if op not in r["ids"]])
        self.assertEqual("UNVERIFIED", reconcile(old, [line])["status"])
        for partial in (line.replace(" reason=NONE", ""), line.replace(" route=AVC_VIDEO_QUEUE", ""),
                        line.replace(" ticket=0", ""), line.replace(" consumed=true", ""),
                        line.replace("true", "false").replace("generation=2", "generation=0"),
                        line.replace("accepted=true consumed=true", "accepted=false consumed=false")):
            result = reconcile(self.manifest, [partial])
            self.assertEqual("UNVERIFIED", result["status"])
            self.assertEqual({op: 1}, result["coverage"]["unverifiedAvcReceipts"])
            self.assertIn(op+"/AVC_VIDEO_QUEUE", result["coverage"]["missingNativeRoutes"])
            self.assertEqual({"status": "UNEXERCISED"}, result["operations"][op])
            self.assertEqual("FAIL", reconcile(self.manifest, [partial + " effect=SKIPPED"])["status"])

    def test_metadata_membership_is_distinct_from_payload_and_reference_work(self):
        def lookup(seq, route, flags="invoked=true accepted=true consumed=true reference=false", reason="NONE"):
            return (f"A31_OWNER session=fixture operation=metadata.lookup owner=1 generation=3 ticket={seq} "
                    f"sequence={seq} {flags} route={route} reason={reason}")
        cold = lookup(1, "INIT_COLD_MISS")
        known = lookup(2, "INIT_KNOWN_MISS")
        hit = lookup(3, "PLAYLIST_HIT")
        fallback = lookup(4, "PLAYLIST_REFERENCE", "invoked=true accepted=false consumed=false reference=true",
                          "NATIVE_REFUSED")
        result = reconcile(self.manifest, [cold, known, hit, fallback])
        self.assertEqual("OBSERVED_RECEIPTS_ONLY", result["status"])
        counts = result["operations"]["metadata.lookup"]
        self.assertEqual((3, 1, 1, 1), (counts["consumed"], counts["reference"], counts["INIT_KNOWN_MISS"],
                                        counts["INIT_COLD_MISS"]))
        self.assertIn("metadata.lookup/INIT_HIT", result["coverage"]["missingNativeRoutes"])
        self.assertNotIn("metadata.lookup/PLAYLIST_HIT", result["coverage"]["missingNativeRoutes"])
        mismatch = lookup(5, "INIT_PAYLOAD_MISMATCH", "invoked=true accepted=false consumed=false reference=false",
                          "PAYLOAD_MISMATCH")
        rejected = reconcile(self.manifest, [mismatch])
        self.assertIn("METADATA_PAYLOAD_MISMATCH", rejected["findings"][0]["findings"])
        self.assertEqual("FAIL", rejected["status"])
        for bad in (hit.replace("consumed=true", "consumed=false"), known.replace("ticket=2", "ticket=1"),
                    fallback.replace("NATIVE_REFUSED", "NATIVE_UNAVAILABLE"), known.replace("KNOWN_MISS", "UNKNOWN")):
            self.assertEqual("FAIL", reconcile(self.manifest, [cold, bad])["status"])

    def test_platform_callbacks_never_certify_native_consumption(self):
        record = ("A31_OWNER session=fixture operation=platform.media owner=1 generation=3 ticket=3 "
                  "sequence=1 invoked=false accepted=false consumed=false reference=false "
                  "route=MEDIA3_DIRECT_FRAME reason=NONE effect=COMPLETED")
        evidence = reconcile(self.manifest,[record])
        media = evidence["operations"]["platform.media"]
        self.assertEqual(1, media["platformFrameCallbacks"])
        self.assertEqual(0, media["consumed"])
        for invalid in (record.replace("false","true"), record.replace("COMPLETED","SKIPPED"),
                        record.replace("MEDIA3_DIRECT_FRAME","UNKNOWN")):
            self.assertEqual("FAIL",reconcile(self.manifest,[invalid])["status"])
        for op in ("archive.schedule","archive.stitch","hud.draw"):
            bad = record.replace("platform.media",op).replace("invoked=false accepted=false",
                                                              "invoked=true accepted=true")
            self.assertEqual("FAIL",reconcile(self.manifest,[bad])["status"])

    def test_native_consumption_fallback_and_duplicate_are_distinguishable(self):
        prefix = "A31_OWNER session=fixture operation=selection.begin owner=1 generation=3 ticket=3 "
        native = prefix + "sequence=1 invoked=true accepted=true consumed=true reference=false route=ORDINARY reason=NONE"
        fallback = prefix.replace("ticket=3", "ticket=4") + "sequence=2 invoked=true accepted=false consumed=false reference=true route=ORDINARY reason=NATIVE_REFUSED"
        result = reconcile(self.manifest, [native, fallback])
        self.assertEqual(result["status"], "OBSERVED_RECEIPTS_ONLY")
        self.assertEqual(result["operations"]["selection.begin"]["consumed"], 1)
        self.assertEqual(result["operations"]["selection.begin"]["reference"], 1)
        duplicate = native.replace("reference=false", "reference=true").replace("sequence=1", "sequence=3")
        rejected = reconcile(self.manifest, [duplicate, fallback, fallback])
        self.assertEqual(rejected["status"], "FAIL")
        self.assertEqual(rejected["findings"][0]["findings"],
                         ["DUPLICATE_REFERENCE_WORK", "UNAUTHORIZED_FALLBACK"])
        self.assertEqual(rejected["findings"][1]["findings"], ["DUPLICATE_RECEIPT"])

    def test_native_coverage_cannot_combine_unrelated_tickets_or_platform_effects(self):
        def record(seq, op, ticket, route="ORDINARY"):
            return (f"A31_OWNER session=s operation={op} owner=1 sequence={seq} generation=2 "
                    f"ticket={ticket} invoked=true accepted=true consumed=true reference=false "
                    f"route={route} reason=NONE")
        cases = [record(1, "selection.begin", 3), record(2, "selection.accept", 4),
                 record(3, "session.control", 8), record(4, "archive.schedule", 5, "WARM_LIMIT")]
        skipped = (record(7, "archive.schedule", 6, "MEMORY_LIMIT")
                   .replace("invoked=true accepted=true consumed=true", "invoked=false accepted=false consumed=false")
                   .replace("reason=NONE", "reason=NO_OPTIONAL_CAPACITY"))
        cases.append(skipped)
        coverage = reconcile(self.manifest, cases)["coverage"]
        self.assertEqual(0, coverage["matchedOrdinarySelections"]["selection.accept"])
        self.assertIn("session.control/ORDINARY", coverage["missingNativeRoutes"])
        self.assertIn("archive.schedule/MEMORY_LIMIT", coverage["missingNativeRoutes"])
        self.assertNotIn("archive.schedule/WARM_LIMIT", coverage["missingNativeRoutes"])
        self.assertEqual([{"route": "MEMORY_LIMIT", "reason": "NO_OPTIONAL_CAPACITY", "records": 1}],
                         coverage["archiveScheduleSkips"])
        self.assertEqual([], coverage["fallbacks"])
        malformed = reconcile(self.manifest, [skipped.replace("invoked=false", "invoked=true")])
        self.assertIn("INVALID_ARCHIVE_SCHEDULE_SKIP", malformed["findings"][0]["findings"])
        cases += [record(5, "selection.begin", 4), record(6, "session.control", 9)+" effect=COMPLETED"]
        coverage = reconcile(self.manifest, reversed(cases))["coverage"]
        self.assertEqual(1, coverage["matchedOrdinarySelections"]["selection.accept"])
        self.assertNotIn("session.control/ORDINARY", coverage["missingNativeRoutes"])

    def test_native_origin_wait_and_response_do_not_prove_programme_refill(self):
        def receipt(sequence, owner, ticket, effect, native):
            flags = "true accepted=true consumed=true" if native else "false accepted=false consumed=false"
            return (f"A31_OWNER session=s operation=origin.admit owner={owner} generation=3 "
                    f"ticket={ticket} sequence={sequence} invoked={flags} reference=false "
                    f"route=PROGRAMME reason=NONE effect={effect}")
        rows = [receipt(1, 1, 1, "WAIT", True), receipt(2, 1, 1, "GRANTED", True),
                receipt(3, 1, 1, "RESPONSE_ONLY", False),
                receipt(4, 2, 1, "BODY_PROGRESS", False)]
        coverage = reconcile(self.manifest, rows)["coverage"]
        self.assertIn("origin.admit/PROGRAMME", coverage["missingNativeRoutes"])
        self.assertEqual(1, coverage["unmatchedOriginProbes"])
        rows += [receipt(5, 1, 2, "GRANTED", True), receipt(6, 1, 2, "BODY_PROGRESS", False)]
        result = reconcile(self.manifest, reversed(rows))
        self.assertEqual([], result["findings"])
        self.assertEqual({"PROGRAMME": 1}, result["coverage"]["nativeOriginBodyProgressByRoute"])
        self.assertNotIn("origin.admit/PROGRAMME", result["coverage"]["missingNativeRoutes"])

    def test_retired_origin_probes_are_terminal_without_body_credit(self):
        grant = ("A31_OWNER session=s operation=origin.admit owner=1 generation=3 ticket=1 sequence=1 "
                 "invoked=true accepted=true consumed=true reference=false route=PREPARATION reason=NONE effect=GRANTED")
        terminal = ("A31_OWNER session=s operation=origin.admit owner=1 generation=3 ticket=1 sequence=2 "
                    "invoked=false accepted=false consumed=false reference=false route=PREPARATION ")
        self.assertEqual(1, reconcile(self.manifest, [grant])["coverage"]["unfinishedOriginProbes"])
        for reason in ("SUPERSEDED", "NETWORK_CHANGED"):
            result = reconcile(self.manifest, [grant, terminal + f"reason={reason} effect=CANCELLED"])
            self.assertEqual([], result["findings"])
            self.assertEqual(0, result["coverage"]["unfinishedOriginProbes"])
            self.assertEqual({}, result["coverage"]["nativeOriginBodyProgressByRoute"])
            forged = reconcile(self.manifest, [grant, terminal + f"reason={reason} effect=BODY_PROGRESS"])
            self.assertEqual("FAIL", forged["status"])

    def test_publications_are_independent_of_selection_terminal_and_handle_snapshot(self):
        def publish(seq, ticket, route="ORDINARY"):
            return (f"A31_OWNER session=s operation=selection.publish owner=1 sequence={seq} generation=0 "
                    f"ticket={ticket} invoked=true accepted=true consumed=true reference=false "
                    f"route={route} reason=NONE")
        first = publish(1, 1)
        other = publish(2, 2, "CANDIDATE")
        refused = publish(3, 3).replace("accepted=true consumed=true reference=false",
                                        "accepted=false consumed=false reference=true").replace("NONE", "NATIVE_REFUSED")
        platform = refused.replace("invoked=true", "invoked=false").replace("ORDINARY", "PLATFORM").replace(
            "NATIVE_REFUSED", "PLATFORM_ROUTE").replace("sequence=3", "sequence=4").replace("ticket=3", "ticket=4")
        shadow = refused.replace("ORDINARY", "SHADOW").replace("NATIVE_REFUSED", "SHADOW").replace(
            "sequence=3", "sequence=5").replace("ticket=3", "ticket=5")
        stale = publish(6, 6).replace("consumed=true", "consumed=false").replace("NONE", "STALE")
        cases = [other, refused, platform, shadow, stale]
        partial = reconcile(self.manifest, cases)
        self.assertFalse(partial["findings"])
        self.assertIn("selection.publish/ORDINARY", partial["coverage"]["missingNativeRoutes"])
        terminal = publish(7, 1).replace("selection.publish", "selection.cancel")
        result = reconcile(self.manifest, cases + [first, publish(8, 7), terminal])
        self.assertFalse(result["findings"])
        self.assertNotIn("selection.publish/ORDINARY", result["coverage"]["missingNativeRoutes"])
        self.assertEqual(3, result["operations"]["selection.publish"]["consumed"])
        self.assertEqual(3, result["operations"]["selection.publish"]["reference"])
        self.assertEqual(0, result["coverage"]["matchedOrdinarySelections"]["selection.cancel"])
        for invalid in (publish(9, 1), publish(9, 0), publish(9, 2, "SHADOW"),
                        publish(9, 2).replace("consumed=true", "consumed=false"),
                        publish(9, 2) + " effect=COMPLETED"):
            self.assertEqual("FAIL", reconcile(self.manifest, [first, invalid])["status"])

    def test_permissions_require_the_exact_selection_or_reservation_and_one_grant(self):
        def event(seq, op, route="ORDINARY", ticket=3):
            return (f"A31_OWNER session=s operation={op} owner=1 sequence={seq} generation=3 "
                    f"ticket={ticket} invoked=true accepted=true consumed=true reference=false "
                    f"route={route} reason=NONE")
        start = event(1, "selection.begin")
        restore = event(2, "selection.restore") + " effect=GRANTED"
        end = event(3, "selection.accept")
        reserve = event(4, "session.reserve", "ORDINARY_QUALITY", 5) + " effect=GRANTED"
        claim = event(5, "session.claim", "ORDINARY_QUALITY", 5) + " effect=GRANTED"
        stale = claim.replace("sequence=5", "sequence=6").replace("accepted=true consumed=true",
            "accepted=false consumed=false").replace("NONE", "STALE").replace("GRANTED", "DENIED")
        result = reconcile(self.manifest, [stale, claim, reserve, end, restore, start])
        self.assertEqual("OBSERVED_RECEIPTS_ONLY", result["status"])
        self.assertEqual(1, result["operations"]["session.claim"]["consumed"])
        self.assertIn("session.claim/ORDINARY_COMMENTARY", result["coverage"]["missingNativeRoutes"])
        self.assertNotIn("session.claim/ORDINARY_QUALITY", result["coverage"]["missingNativeRoutes"])
        for partial in ([restore], [claim], [reserve, claim.replace("owner=1", "owner=2")],
                        [reserve, claim.replace("generation=3", "generation=4")]):
            evidence = reconcile(self.manifest, partial)
            self.assertEqual("UNVERIFIED", evidence["status"])
            self.assertEqual(1, evidence["coverage"]["unmatchedPermissions"])
        for records in ([start, end, restore.replace("sequence=2", "sequence=4")],
                        [start, restore, restore.replace("sequence=2", "sequence=4")],
                        [reserve, claim, claim.replace("sequence=5", "sequence=6")],
                        [reserve, claim.replace("QUALITY", "COMMENTARY")],
                        [reserve, claim.replace("ORDINARY", "CANDIDATE")],
                        [reserve, claim.replace("GRANTED", "COMPLETED")]):
            self.assertEqual("FAIL", reconcile(self.manifest, records)["status"])

    def test_generation_and_terminal_receipts(self):
        def event(seq, op="accept", gen=3):
            return (f"A31_OWNER session=fixture operation=selection.{op} owner=1 generation={gen} "
                    f"ticket=3 sequence={seq} invoked=true accepted=true consumed=true reference=false "
                    "route=ORDINARY reason=NONE")
        result = reconcile(self.manifest, [event(1), event(2, "cancel", 4)])
        self.assertEqual([g["consumed"] for g in result["generations"]], [1, 1])
        self.assertFalse(result["findings"])
        conflict = reconcile(self.manifest, [event(1), event(2, "cancel")])
        self.assertIn("CONFLICTING_SELECTION_OUTCOMES", conflict["findings"][0]["findings"])
        unused = event(3).replace("consumed=true", "consumed=false")
        self.assertEqual(reconcile(self.manifest, [unused])["status"], "FAIL")
        stale = reconcile(self.manifest, [unused.replace("reason=NONE", "reason=STALE")])
        self.assertEqual(stale["generations"][0]["acceptedUnused"], 1)
        self.assertFalse(stale["findings"])

    def test_archive_wait_can_repeat_but_only_one_grant_is_consumed(self):
        def event(sequence, route, effect, ticket=2):
            return (f"A31_OWNER session=fixture operation=archive.admit owner=1 generation=3 "
                    f"ticket={ticket} sequence={sequence} invoked=true accepted=true consumed=true reference=false "
                    f"route={route} reason=NONE effect={effect}")
        records = [
            event(1, "FOREGROUND_ENTER", "QUEUED"),
            event(2, "FOREGROUND_TRY_CLAIM", "WAIT"),
            event(3, "FOREGROUND_TRY_CLAIM", "WAIT"),
            event(4, "FOREGROUND_TRY_CLAIM", "ACTIVE"),
            event(5, "PREFETCH_ENTER", "ACTIVE", ticket=3),
        ]
        result = reconcile(self.manifest, records)
        self.assertFalse(result["findings"])
        self.assertEqual(2, result["operations"]["archive.admit"]["nativeGrants"])
        self.assertNotIn("archive.admit/PREFETCH_ENTER", result["coverage"]["missingNativeRoutes"])
        self.assertEqual(result, reconcile(self.manifest, reversed(records)))
        duplicate = reconcile(self.manifest, records + [event(6, "FOREGROUND_TRY_CLAIM", "ACTIVE")])
        self.assertIn("DUPLICATE_ARCHIVE_GRANT", duplicate["findings"][0]["findings"])
        invalid = reconcile(self.manifest, [event(7, "FOREGROUND_ENTER", "WAIT")])
        self.assertIn("INVALID_ARCHIVE_ADMISSION", invalid["findings"][0]["findings"])

    def test_archive_claim_needs_same_queued_entry_and_cannot_regain_native_authority(self):
        prefix = ("A31_OWNER session=s operation=archive.admit owner=1 generation=3 ticket=7 "
                  "invoked=true accepted=true consumed=true reference=false reason=NONE ")
        queued = prefix + "sequence=9 route=PREFETCH_ENTER effect=QUEUED"
        claim = prefix + "sequence=10 route=PREFETCH_TRY_CLAIM effect=ACTIVE"
        route = "archive.admit/PREFETCH_TRY_CLAIM"
        for effect in ("ACTIVE", "CLOSED", "WAIT"):
            for enter in (None, queued.replace("session=s", "session=t"), queued.replace("owner=1", "owner=2"),
                          queued.replace("generation=3", "generation=4"), queued.replace("ticket=7", "ticket=8")):
                with self.subTest(effect=effect, enter=enter):
                    events = [claim.replace("ACTIVE", effect)] + ([enter] if enter else [])
                    partial = reconcile(self.manifest, events)
                    self.assertEqual("UNVERIFIED", partial["status"])
                    self.assertEqual(1, partial["coverage"]["unmatchedArchiveClaims"])
                    self.assertIn(route, partial["coverage"]["missingNativeRoutes"])
                    self.assertEqual(0, partial["operations"]["archive.admit"]["nativeGrants"])
                    self.assertFalse(any(g["route"].endswith("_TRY_CLAIM") for g in partial["generations"]))
        for enter in (queued.replace("PREFETCH", "FOREGROUND"), queued.replace("QUEUED", "FULL"),
                      queued.replace("QUEUED", "CLOSED"), queued.replace("QUEUED", "ACTIVE")):
            rejected = reconcile(self.manifest, [claim, enter])
            self.assertEqual("FAIL", rejected["status"])
            self.assertIn(route, rejected["coverage"]["missingNativeRoutes"])
        valid = reconcile(self.manifest, [claim, queued])
        self.assertEqual("OBSERVED_RECEIPTS_ONLY", valid["status"])
        self.assertEqual(1, valid["operations"]["archive.admit"]["nativeGrants"])
        self.assertNotIn(route, valid["coverage"]["missingNativeRoutes"])
        wait = claim.replace("ACTIVE", "WAIT").replace("sequence=10", "sequence=11")
        for terminal in (claim, claim.replace("ACTIVE", "CLOSED")):
            self.assertEqual("FAIL", reconcile(self.manifest, [wait, terminal, queued])["status"])
        fallback = wait.replace("accepted=true consumed=true reference=false reason=NONE",
                                "accepted=false consumed=false reference=true reason=NATIVE_REFUSED")
        self.assertEqual("OBSERVED_RECEIPTS_ONLY", reconcile(self.manifest, [fallback, queued])["status"])
        late = claim.replace("sequence=10", "sequence=12")
        partial = reconcile(self.manifest, [late, wait])
        self.assertEqual("UNVERIFIED", partial["status"])
        self.assertEqual(2, partial["coverage"]["unmatchedArchiveClaims"])
        self.assertEqual(0, partial["operations"]["archive.admit"]["nativeGrants"])
        self.assertIn(route, partial["coverage"]["missingNativeRoutes"])
        self.assertEqual("FAIL", reconcile(self.manifest, [claim, late])["status"])
        self.assertEqual("FAIL", reconcile(self.manifest, [claim, queued.replace("sequence=9", "sequence=11")])["status"])
        invalid = reconcile(self.manifest, [late, fallback, queued])
        self.assertEqual("FAIL", invalid["status"])
        self.assertIn(route, invalid["coverage"]["missingNativeRoutes"])

    def test_rotated_a4_capture_requires_matching_session_source_and_inventory(self):
        digest = "a" * 64
        source = "b" * 40
        report = dict(kind="A4_01_SWITCHING", apkSha256=digest, sourceSha=source,
                      captureId="123-456", authorityManifest=self.manifest)
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.zip"
            def audit(capture="123-456", sha=source, version=digest, second=2):
                with ZipFile(path, "w") as archive:
                    archive.writestr("Benchmark/PlanR/run-a401-summary.json", json.dumps(report))
                    for name, value, segment in (("one", "123-456", 1), ("two", capture, second)):
                        archive.writestr(name + ".log.txt",
                            f"\n=== PITWALL_CAPTURE id={value} segment={segment} utc=test ===\nPITWALL_SOURCE sha={sha}\n")
                return check_runtime(self.manifest, [path], apk_sha256=version)["packageBinding"]
            self.assertEqual(audit(), "APK_HASH_MATCHES_EXPORTS")
            self.assertEqual(audit(version=None), "UNVERIFIED")
            self.assertEqual(audit(capture="123-457"), "FAIL")
            self.assertEqual(audit(sha="c"*40), "FAIL")
            self.assertEqual(audit(version="d"*64), "FAIL")
            self.assertEqual(audit(second=1), "FAIL")
            del report["captureId"]
            self.assertEqual(audit(), "UNVERIFIED")

    def test_multiple_a4_runs_bind_only_to_the_same_binary_and_complete_capture_set(self):
        digest = "a" * 64
        source = "b" * 40
        report = dict(kind="A4_01_SWITCHING", apkSha256=digest, sourceSha=source,
                      captureId="123-456", authorityManifest=self.manifest)
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "combined.zip"
            def audit(second, captures):
                with ZipFile(path, "w") as archive:
                    archive.writestr("one-a401-summary.json", json.dumps(report))
                    archive.writestr("two-a4-resources.json", json.dumps(second))
                    for index, (capture, segment) in enumerate(captures):
                        archive.writestr(f"{index}.log.txt",
                            f"\n=== PITWALL_CAPTURE id={capture} segment={segment} utc=test ===\nPITWALL_SOURCE sha={source}\n")
                return check_runtime(self.manifest, [path], apk_sha256=digest)["packageBinding"]

            second = dict(report, kind="A4_RESOURCES")
            self.assertEqual("APK_HASH_MATCHES_EXPORTS", audit(second, [("123-456", 1), ("123-456", 2)]))
            second["captureId"] = "123-457"
            separate = [("123-456", 1), ("123-457", 1)]
            self.assertEqual("APK_HASH_MATCHES_EXPORTS", audit(second, separate))
            self.assertEqual("FAIL", audit(second, separate[:1]))
            self.assertEqual("FAIL", audit(second, separate + [separate[1]]))
            self.assertEqual("FAIL", audit(dict(second, apkSha256="c" * 64), separate))

    def test_exported_receipts_are_bound_to_the_checked_apk(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / "candidate.apk"
            apk.write_bytes(b"candidate fixture")
            archive = root / "campaign.zip"
            identity = {"sourceSha": "a" * 40, "apkSha256": hashlib.sha256(apk.read_bytes()).hexdigest()}
            log = ("A31_OWNER session=fixture operation=selection.begin owner=1 generation=3 ticket=3 "
                   "sequence=1 invoked=true accepted=true consumed=true reference=false route=ORDINARY reason=NONE\n")
            with ZipFile(archive, "w") as output:
                output.writestr("build-identity.json", json.dumps(identity))
                output.writestr("a31-ownership-manifest.json", json.dumps(self.manifest))
                output.writestr("logs/segment-0.log", log)
            result = check_runtime(self.manifest, [archive], apk_sha256=identity["apkSha256"])
            self.assertEqual(result["packageBinding"], "APK_HASH_MATCHES_EXPORTS")
            self.assertEqual(result["operations"]["selection.begin"]["consumed"], 1)
            result = check_runtime(self.manifest, [archive])
            self.assertEqual(result["packageBinding"], "UNVERIFIED")
            self.assertEqual(result["evidenceInputs"][0]["status"], "DECLARED_APK_ONLY")
            raw = root / "physical.log"
            raw.write_text("")
            result = check_runtime(self.manifest, [archive, raw], apk_sha256=identity["apkSha256"])
            self.assertEqual(result["packageBinding"], "UNVERIFIED")
            self.assertEqual(result["evidenceInputs"][1]["reason"], "RAW_LOG_WITHOUT_BUILD_IDENTITY")
            apk.write_bytes(b"different candidate fixture")
            result = check_runtime(self.manifest, [archive], apk_sha256=hashlib.sha256(apk.read_bytes()).hexdigest())
            self.assertEqual(result["status"], "FAIL")
            self.assertEqual(result["evidenceInputs"][0]["reason"], "EXPORTED_APK_MISMATCH")
            self.assertEqual(result["operations"]["selection.begin"]["status"], "UNEXERCISED")

    def test_session_controls_require_a_correlated_terminal_effect_for_effect_credit(self):
        prefix = "A31_OWNER session=fixture operation=session.control owner=1 generation=3 "
        native = "invoked=true accepted=true reference=false route=ORDINARY reason=NONE"
        lines = [
            prefix + "ticket=1 sequence=1 consumed=true " + native + " effect=COMPLETED",
            prefix + "ticket=2 sequence=2 consumed=false " + native + " effect=FAILED",
            prefix + "ticket=3 sequence=3 consumed=true " + native + " effect=SKIPPED",
            prefix + "ticket=4 sequence=4 consumed=false invoked=false accepted=false reference=true "
            "route=PLATFORM reason=PLATFORM_ROUTE effect=COMPLETED",
            prefix + "ticket=5 sequence=5 consumed=true " + native,
        ]
        result = reconcile(self.manifest, lines)
        self.assertEqual("OBSERVED_RECEIPTS_ONLY", result["status"])
        scope = result["operations"]["session.control"]
        self.assertEqual(1, scope["nativeEffectCompleted"])
        self.assertEqual(2, scope["effectCompleted"])
        self.assertEqual(1, scope["effectFailed"])
        self.assertEqual(1, scope["effectSkipped"])
        self.assertEqual(1, scope["effectUnreported"])
        invalid = reconcile(self.manifest, lines + [
            lines[0].replace("sequence=1", "sequence=6"),
            lines[1].replace("ticket=2 sequence=2 consumed=false", "ticket=7 sequence=7 consumed=true"),
            lines[0].replace("ticket=1 sequence=1 consumed=true", "ticket=8 sequence=8 consumed=false"),
        ])
        self.assertEqual("FAIL", invalid["status"])
        self.assertEqual(["DUPLICATE_CONTROL_OUTCOME", "UNRECONCILED_CONTROL_EFFECT",
                          "UNRECONCILED_CONTROL_EFFECT"],
                         [row["findings"][0] for row in invalid["findings"]])

    def test_matching_apk_with_different_exported_inventory_fails(self):
        with TemporaryDirectory() as directory:
            archive = Path(directory) / "campaign.zip"
            with ZipFile(archive, "w") as output:
                output.writestr("build-identity.json", json.dumps({"sourceSha": "a" * 40, "apkSha256": "b" * 64}))
                output.writestr("a31-ownership-manifest.json", "{}")
            result = check_runtime(self.manifest, [archive])
            self.assertEqual(result["packageBinding"], "FAIL")
            self.assertEqual(result["evidenceInputs"][0]["reason"], "EXPORTED_OWNERSHIP_MANIFEST_MISMATCH")

    def test_bound_overlap_preserves_duplicate_emission_and_conflicting_receipts(self):
        identity = {"sourceSha": "a" * 40, "apkSha256": "b" * 64}
        receipt = ("12-16 13:07:02.036 13865 13865 I PitwallA31Owner: A31_OWNER session=s "
                   "operation=selection.begin owner=1 generation=1 ticket=1 sequence=1 invoked=true "
                   "accepted=true consumed=true reference=false reason=ACCEPTED")
        with TemporaryDirectory() as directory:
            root = Path(directory)

            def exported(name, lines, bind_manifest=True):
                path = root / name
                with ZipFile(path, "w") as output:
                    output.writestr("build-identity.json", json.dumps(identity))
                    if bind_manifest:
                        output.writestr("a31-ownership-manifest.json", json.dumps(self.manifest))
                    output.writestr("logs/segment-0.log", "\n".join(lines) + "\n")
                return path

            first = exported("first.zip", [receipt])
            repeated = exported("copy.zip", [receipt])
            result = check_runtime(self.manifest, [first, repeated], apk_sha256=identity["apkSha256"])
            self.assertEqual("APK_HASH_MATCHES_EXPORTS", result["packageBinding"])
            self.assertEqual(1, result["operations"]["selection.begin"]["consumed"])
            for extra in (exported("duplicated.zip", [receipt, receipt]),
                          exported("conflicting.zip", [receipt.replace("02.036", "02.037")])):
                with self.subTest(extra=extra.name):
                    result = check_runtime(self.manifest, [first, extra], apk_sha256=identity["apkSha256"])
                    self.assertEqual("FAIL", result["status"])
                    self.assertTrue(any("DUPLICATE_RECEIPT" in x["findings"] for x in result["findings"]))
            unbound = exported("legacy.zip", [receipt], bind_manifest=False)
            result = check_runtime(self.manifest, [unbound], apk_sha256=identity["apkSha256"])
            self.assertEqual("UNVERIFIED", result["packageBinding"])
            self.assertEqual("NO_EXPORTED_OWNERSHIP_MANIFEST", result["evidenceInputs"][0]["reason"])

    def test_input_timeline_keeps_gesture_handler_and_submission_separate(self):
        row = {"tapMonotonicNs": 1_003_000_000, "outputCallbacksAfter": {"monoNs": 2_003_000_000},
               "input": {"source": "ANDROID_POINTER_DISPATCH", "result": "ACCEPTED",
                         "touchDownUptimeMs": 900, "touchUpUptimeMs": 1000,
                         "touchDispatchScope": "ANDROID_POINTER_OR_INJECTED",
                         "touchDownDispatchNs": 900_000_000,
                         "touchUpDispatchUptimeMs": 1003, "touchUpDispatchNs": 1_000_000_000, "handlerNs": 1_001_000_000,
                         "feedbackFrameCommitNs": 1_020_000_000,
                         "feedbackScope": "VIEWER_HWUI_FRAME_SUBMITTED_AFTER_PICKER_CLOSED"}}
        stages = input_stages(row)
        self.assertEqual(stages["gestureMs"], 100)
        self.assertEqual(stages["dispatchToHandlerMs"], 1)
        self.assertEqual(stages["touchDownDispatchToHandlerMs"], 101)
        self.assertEqual(stages["touchDownDispatchToSubmissionMs"], 120)
        self.assertEqual(stages["dispatchToSubmissionMs"], 20)
        self.assertEqual(stages["completedTapToSubmissionMs"], 23)
        self.assertEqual(stages["physicalPresentation"], "UNVERIFIED")
        row["input"]["feedbackFrameCommitNs"] = 999_000_000
        self.assertEqual(input_stages(row), {"state": "INVALID_SUBMISSION_CLOCK"})

    def test_rejected_picker_input_does_not_become_a_camera_arrival(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "diagnostics.log"
            path.write_text('A31_PICKER_INPUT {"result":"REJECTED_NO_CHANGE","handlerNs":12}\n'
                            'A31_PICKER_INPUT {"result":"ACCEPTED"}\n')
            rejected = []
            self.assertEqual(list(read(path, rejected_input=rejected)), [])
            self.assertEqual([row["result"] for row in rejected], ["REJECTED_NO_CHANGE", "INVALID_REJECTION"])


if __name__ == "__main__":
    unittest.main()
