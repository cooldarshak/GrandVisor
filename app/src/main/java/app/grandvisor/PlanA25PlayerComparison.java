package app.grandvisor;

import org.json.JSONObject;
import org.json.JSONArray;
import org.json.JSONException;

/** Qualification for the isolated clear video sample screen. */
final class PlanA25PlayerComparison {
    static final long SEEK_TOLERANCE_US = 120_000;

    private PlanA25PlayerComparison() {}

    static boolean[] order(boolean rustFirst, int pairs) {
        boolean[] arms = new boolean[pairs * 2];
        for (int pair = 0; pair < pairs; pair++) {
            arms[pair * 2] = (pair % 2 == 0) == rustFirst;
            arms[pair * 2 + 1] = !arms[pair * 2];
        }
        return arms;
    }

    // Only the same locally authorized, re-captured bytes can resume. Each
    // new process always measures its own first pair. Never reuse half a pair.
    static boolean resumeScope(JSONObject old, JSONObject now) {
        if (old==null || !(old.optString("result").equals("INCOMPLETE") ||
                old.optString("result").equals("IN_PROGRESS"))) return false;
        if (old.optInt("probeSchema")!=31 || now.optInt("probeSchema")!=31) return false;
        if (!validRun(old.optString("token")) || !validRun(now.optString("token")) ||
            old.optString("token").equals(now.optString("token")) || !(old.opt("rustFirst") instanceof Boolean)) return false;
        for (String key:new String[]{"sourceSha","apkSha256","sampleSha256","requestedCodec","device",
                "feedCount","group","sampleFrames","sampleDurationUs","sourceIdentity"}) {
            if (old.isNull(key) || now.isNull(key)) return false;
            Object a=old.opt(key), b=now.opt(key);
            if (a instanceof Number && b instanceof Number) {
                if (!a.toString().equals(b.toString())) return false;
            } else if (!a.equals(b)) return false;
        }
        return validIdentity(old);
    }

    private static boolean validIdentity(JSONObject old) {
        return old.optString("sourceIdentity").matches("[0-9a-f]{64}") &&
            old.optString("sampleSha256").matches("[0-9a-f]{64}") &&
            old.optString("apkSha256").matches("[0-9a-f]{64}") &&
            old.optString("sourceSha").matches("[0-9a-f]{40}");
    }

    // Setup must not erase an earlier run's complete warm pairs. Keep one
    // bounded, flat candidate. It is never scored until resumeScope checks
    // the newly captured media and reusableWarmPair checks both engines.
    static JSONObject pendingWarm(JSONObject old, JSONObject setup) throws JSONException {
        if (old==null || !("INCOMPLETE".equals(old.optString("result")) ||
                "IN_PROGRESS".equals(old.optString("result"))) ||
                old.optInt("probeSchema")!=31 || setup.optInt("probeSchema")!=31 ||
                !validRun(old.optString("token")) || !validRun(setup.optString("token")) ||
                old.optString("token").equals(setup.optString("token"))) return null;
        String[] identity={"sourceSha","sourceIdentity","device","requestedCodec","feedCount","group"};
        for (String key:identity) {
            if (old.isNull(key) || !old.opt(key).equals(setup.opt(key))) return null;
        }
        JSONObject saved=old.optJSONObject("pendingWarm");
        JSONObject source=old.has("sampleSha256")?old:saved;
        if (source==null || source.optInt("probeSchema")!=31 || !validIdentity(source) ||
            !validRun(source.optString("token")) || source.optString("token").equals(setup.optString("token")) ||
            !(source.opt("rustFirst") instanceof Boolean) || source.optInt("sampleFrames")<=0 ||
            source.optLong("sampleDurationUs")<=0 ||
            !("INCOMPLETE".equals(source.optString("result")) || "IN_PROGRESS".equals(source.optString("result"))))
            return null;
        for (String key:identity) if (!old.opt(key).equals(source.opt(key))) return null;
        JSONObject candidate=new JSONObject().put("probeSchema",31).put("result","INCOMPLETE");
        for (String key:identity) candidate.put(key,source.get(key));
        for (String key:new String[]{"token","apkSha256","sampleSha256","sampleFrames","sampleDurationUs","rustFirst"})
            candidate.put(key,source.get(key));
        JSONArray latest=source.optJSONArray("arms");
        JSONArray previous=source==old && resumeScope(saved,old) &&
            saved.optBoolean("rustFirst")==old.optBoolean("rustFirst") ? saved.optJSONArray("arms"):null;
        JSONArray pairs=new JSONArray();
        for (int i=2;i<10;i+=2) {
            // Never combine a new half-pair with an old arm. Preserve the
            // original token when the complete pair came from an older run.
            boolean fresh=latest!=null && latest.length()>i+1;
            JSONArray rows=fresh?latest:previous;
            if (rows==null || rows.optJSONObject(i)==null || rows.optJSONObject(i+1)==null) continue;
            for (int j=i;j<i+2;j++) {
                JSONObject arm=new JSONObject(rows.getJSONObject(j).toString());
                if (!arm.has("originRun")) arm.put("originRun",(fresh?source:saved).getString("token"));
                pairs.put(j,arm);
            }
        }
        if (pairs.length()==0 || pairs.toString().length()>256*1024) return null;
        return candidate.put("arms",pairs);
    }

    private static boolean validRun(String token) {
        return token.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}");
    }

    static boolean reusableWarmPair(JSONObject first, JSONObject second, boolean rustFirst, int thermal) {
        return reusableWarmPair(first, second, rustFirst, thermal, true);
    }

    private static boolean adjusts(JSONObject row) {
        return !Boolean.FALSE.equals(row.opt("thermalPlaybackAdaptation"));
    }

    static boolean reusableWarmPair(JSONObject first, JSONObject second, boolean rustFirst, int thermal, boolean enabled) {
        if(first==null || second==null || adjusts(first)!=enabled || adjusts(second)!=enabled ||
            enabled && (thermal<0 || thermal>=3) ||
            !"WARM".equals(first.optString("cohort")) || !"WARM".equals(second.optString("cohort")) ||
            !first.optString("arm").equals(rustFirst?"RUST_NDK":"MEDIA3") ||
            !second.optString("arm").equals(rustFirst?"MEDIA3":"RUST_NDK") ||
            enabled && (first.optInt("thermalStart",-1)!=thermal || second.optInt("thermalStart",-1)!=thermal))
            return false;
        if (first.optInt("decoderInitializations",-1)!=1 || second.optInt("decoderInitializations",-1)!=1)
            return false;
        if (first.has("originRun") || second.has("originRun")) {
            if (!validRun(first.optString("originRun")) ||
                !first.optString("originRun").equals(second.optString("originRun"))) return false;
        }
        return rejection(rustFirst?second:first,rustFirst?first:second)==null;
    }

    // Five primary pairs (one startup pair reported separately) and six
    // two-pair phases. Empty or truncated arrays never constitute success.
    static JSONObject coverage(JSONObject report) throws org.json.JSONException {
        int saved=0, matched=0, failed=0, unavailable=0, extra=0, invalidArms=0;
        for (String key:new String[]{"pairs","seekPairs","rapidSeekPairs","httpPairs",
                "httpRecoveryPairs","httpStartupPairs","httpMovingPairs"}) {
            org.json.JSONArray pairs=report.optJSONArray(key);
            int planned=key.equals("pairs")?5:2;
            String armKey=key.equals("pairs")?"arms":key.substring(0,key.length()-5)+"Arms";
            org.json.JSONArray arms=report.optJSONArray(armKey);
            if (arms==null || arms.length()!=planned*2) invalidArms++;
            else for (int i=0;i<planned;i++) {
                JSONObject first=arms.optJSONObject(2*i), second=arms.optJSONObject(2*i+1);
                JSONObject pair=pairs==null?null:pairs.optJSONObject(i);
                if(first==null || second==null || pair==null ||
                    !first.optString("arm").equals(pair.optString("firstEngine")) ||
                    !(("MEDIA3".equals(first.optString("arm")) && "RUST_NDK".equals(second.optString("arm"))) ||
                      ("RUST_NDK".equals(first.optString("arm")) && "MEDIA3".equals(second.optString("arm"))))) {
                    invalidArms++;
                    break;
                }
            }
            if (pairs==null) continue;
            extra+=Math.max(0,pairs.length()-planned);
            for(int index=0;index<Math.min(planned,pairs.length());index++) {
                JSONObject pair=pairs.optJSONObject(index);
                if(pair==null) continue;
                saved++;
                if(key.equals("pairs") && index==0) continue;
                if("MATCHED_SCREEN_ONLY".equals(pair.optString("status"))) matched++;
                else if(pair.optString("reason").contains("UNAVAILABLE")) unavailable++;
                else failed++;
            }
        }
        return new JSONObject().put("plannedPairs",17).put("savedPairs",saved)
            .put("plannedScoredPairs",16).put("initialPairSeparate",true)
            .put("matchedScoredPairs",matched).put("failedOrUnverified",failed)
            .put("unavailable",unavailable).put("missingPairs",17-saved).put("unexpectedPairs",extra)
            .put("invalidArmPhases",invalidArms);
    }

    static boolean completeVideoCoverage(JSONObject coverage) {
        return coverage.optInt("savedPairs",-1)==17 && coverage.optInt("matchedScoredPairs",-1)==16 &&
            coverage.optInt("unexpectedPairs",-1)==0 && coverage.optInt("invalidArmPhases",-1)==0;
    }

    static void observeWidth(long[] widths, int width) {
        int count = (int)widths[3];
        if (width <= 0 || count > 3 || (count > 0 && widths[count - 1] == width)) return;
        if (count < 3) widths[count] = width;
        widths[3]++;
    }

    static boolean continuousResize(long[] widths, int high, int low, int initializations) {
        return initializations == 1 && high > low && low > 0 && widths[3] == 3 &&
            widths[0] == high && widths[1] == low && widths[2] == high;
    }

    static void recordQueue(JSONObject row,long[] pts) {
        if(pts.length!=3 || pts[0]<0 || pts[1]<pts[0] || pts[2]<pts[1] || pts[2]-pts[0]>10_000_000L) return;
        try {
            row.put("httpCodecClockUs",pts[1]-pts[0]).put("httpCodecQueuedUs",pts[2]-pts[1])
               .put("httpBufferScope","QUEUED_INPUT_HIGH_WATER_MINUS_DEQUEUED_OUTPUT");
        } catch(org.json.JSONException e){throw new IllegalStateException(e);}
    }

    private static long upstreamUs(JSONObject row) {
        long end=row.optLong("httpClientLastSampleEnd",-1),prefix=row.optLong("httpClientPrefixEnd",-1);
        long samples=row.optLong("httpClientSamples",-1),high=row.optLong("httpClientHighUs",-1);
        long clock=row.optLong("httpCodecClockUs",-1),queued=row.optLong("httpCodecQueuedUs",-1);
        long delay=row.optLong("httpQueueSampleNs",-1);
        if(delay<0 || delay>5_000_000L || row.optInt("decoderInitializations",-1)!=1 ||
            !ReplayBufferWindow.SCOPE.equals(row.optString("httpClientScope")) ||
            !"QUEUED_INPUT_HIGH_WATER_MINUS_DEQUEUED_OUTPUT".equals(row.optString("httpBufferScope")) ||
            samples<1 || samples>1200 || end<1 || prefix<end || prefix>32_000_000L ||
            high<0 || high>10_000_000L || clock<=0 || clock>10_000_000L ||
            queued<0 || queued>10_000_000L-clock) return -1;
        // Allow up to one millisecond of timestamp rounding across demuxers.
        long span=high-clock-queued;
        return span < -1_000 ? -1 : Math.max(0L,span);
    }

    static String rejection(JSONObject media, JSONObject rust) {
        if (!"OBSERVED".equals(media.optString("result")) || !"OBSERVED".equals(rust.optString("result"))) {
            return "ARM_EVIDENCE_INCOMPLETE";
        }
        if (!media.optString("httpPausePlacement").equals(rust.optString("httpPausePlacement")))
            return "HTTP_FAULT_PHASE_MISMATCH";
        String mode = media.optString("httpFaultMode","BYTE");
        if (!mode.equals(rust.optString("httpFaultMode","BYTE"))) return "HTTP_FAULT_MODE_MISMATCH";
        if ("DURING_OUTPUT".equals(mode)) {
            if (!"DURING_TEXTURE_OUTPUT".equals(media.optString("httpPausePlacement")) ||
                media.optLong("httpPacedBandwidthBps")<=0 ||
                media.optLong("httpPacedBandwidthBps")!=rust.optLong("httpPacedBandwidthBps"))
                return "HTTP_MOTION_OR_RATE_UNVERIFIED";
            // Check the decoder clock and queue independently of HTTP bytes.
            // These screening tolerances allow five and three 50 Hz frames.
            long ma=media.optLong("httpCodecClockUs",-1),ra=rust.optLong("httpCodecClockUs",-1);
            long mb=media.optLong("httpCodecQueuedUs",-1),rb=rust.optLong("httpCodecQueuedUs",-1);
            if(ma<=0 || ra<=0 || mb<0 || rb<0) return "HTTP_CODEC_WINDOW_MISSING";
            if(Math.abs(ma-ra)>100_000L) return "HTTP_CODEC_CLOCK_UNMATCHED";
            if(Math.abs(mb-rb)>60_000L) return "HTTP_CODEC_BUFFER_UNMATCHED";
            long ua=upstreamUs(media),ub=upstreamUs(rust);
            if(ua<0 || ub<0) return "HTTP_CLIENT_WINDOW_MISSING";
            if(Math.abs(ua-ub)>60_000L) return "HTTP_CLIENT_BUFFER_UNMATCHED";
            long rate=media.optLong("httpPacedBandwidthBps");
            if (media.optLong("httpInterruptionAtBytes",-1)<0 || rust.optLong("httpInterruptionAtBytes",-1)<0 ||
                Math.abs(media.optLong("httpInterruptionAtBytes")-rust.optLong("httpInterruptionAtBytes")) > rate/32)
                return "HTTP_READ_AHEAD_UNMATCHED";
        } else if (media.optLong("httpFaultFileOffset",-1) != rust.optLong("httpFaultFileOffset",-1))
            return "HTTP_FAULT_BYTE_MISMATCH";
        if (media.optInt("httpOriginErrors",0) != 0 || rust.optInt("httpOriginErrors",0) != 0)
            return "HTTP_ORIGIN_FAILURE";
        String codec = media.optString("codecActual");
        if (codec.isEmpty() || !codec.equals(rust.optString("codecActual"))) return "CODEC_MISMATCH";
        if (adjusts(media) != adjusts(rust)) return "THERMAL_POLICY_MISMATCH";
        if (adjusts(media)) {
            String reason = thermalRejection(media, rust);
            if (reason != null) return reason;
        }
        if (media.optLong("elapsedMs") <= 0 || rust.optLong("elapsedMs") <= 0
            || media.optLong("processCpuMs", -1) < 0 || rust.optLong("processCpuMs", -1) < 0) {
            return "INVALID_TIMER";
        }
        return null;
    }

    private static String thermalRejection(JSONObject media, JSONObject rust) {
        int initial = media.optInt("thermalStart", -1);
        if (initial < 0 || rust.optInt("thermalStart", -1) < 0) return "THERMAL_UNAVAILABLE";
        if (initial >= 3 || rust.optInt("thermalStart", -1) >= 3) return "THERMAL_STRESS_ONLY";
        if (initial != media.optInt("thermalEnd", -1) || initial != rust.optInt("thermalStart", -1)
            || initial != rust.optInt("thermalEnd", -1)
            || media.optBoolean("thermalChangedDuringArm") || rust.optBoolean("thermalChangedDuringArm")) {
            return "THERMAL_MISMATCH_OR_DRIFT";
        }
        return null;
    }

    static String audioRejection(JSONObject media, JSONObject rust) {
        String common = rejection(media, rust);
        if (common != null) return common;
        for (String dimension : new String[] {"sampleRate", "channels"}) {
            if (media.optInt(dimension) <= 0 || media.optInt(dimension) != rust.optInt(dimension))
                return "PCM_OUTPUT_FORMAT_MISMATCH";
        }
        if (media.optLong("firstSinkProgressMs", -1) < 0 || rust.optLong("firstSinkProgressMs", -1) < 0)
            return "SINK_PROGRESS_UNVERIFIED";
        return null;
    }

    static boolean avFixtureCovered(int video, int audio, long videoEndUs, long audioStartUs, long audioEndUs) {
        return video >= 10 && audio >= 10 && videoEndUs >= 500_000L &&
            audioStartUs >= 0 && audioStartUs <= 60_000L && audioEndUs >= videoEndUs;
    }

    /** AudioSink uses the absolute renderer clock. Video metadata uses stream PTS. */
    static long audioStreamUs(long rendererUs, long offsetUs) {
        if (rendererUs < 0 || offsetUs < 0 || rendererUs < offsetUs) return -1;
        return rendererUs - offsetUs;
    }

    static boolean avClockObserved(int expectedFrames, long decodedFrames, long clockedFrames,
                                   long videoToAudioUs, long firstSinkMs) {
        return expectedFrames > 0 && decodedFrames * 10 >= expectedFrames * 9L &&
            clockedFrames * 10 >= expectedFrames * 8L && videoToAudioUs >= 0 &&
            videoToAudioUs <= 120_000L && firstSinkMs >= 0;
    }

    // A plain programme fixture can still test A/V and seeks if the camera
    // mux fails. It cannot stand in for a switch while audio is advancing.
    static boolean cameraWithProgramme(JSONObject camera, JSONObject av) {
        long boundary=camera.optLong("boundaryUs",-1);
        String digest=camera.optString("sha256");
        if(boundary<200_000 || boundary>9_000_000 || av.optLong("cameraCutoverUs",-1)!=boundary ||
            !digest.matches("[0-9a-f]{64}") || !digest.equals(av.optString("cameraVideoSha256")) ||
            !"MATCHED_CAMERA_CUTOVER_SCREEN".equals(camera.optString("result")) ||
            !"MATCHED_PROGRAMME_AV_SCREEN".equals(av.optString("result"))) return false;
        for(JSONObject section:new JSONObject[]{av,av.optJSONObject("http")}) {
            org.json.JSONArray arms=section==null?null:section.optJSONArray("arms");
            if(arms==null || arms.length()!=4) return false;
            JSONObject first=arms.optJSONObject(0);
            if(first==null) return false;
            boolean rustFirst="RUST_NDK".equals(first.optString("arm"));
            boolean[] expected=order(rustFirst,2);
            for(int i=0;i<4;i++){
                JSONObject row=arms.optJSONObject(i);
                if(row==null || !(expected[i]?"RUST_NDK":"MEDIA3").equals(row.optString("arm")) ||
                    !"OBSERVED".equals(row.optString("result")) || row.optLong("sinkUnderruns",-1)!=0 ||
                    !Boolean.TRUE.equals(row.opt("cameraCutoverObserved"))) return false;
                long release=row.optLong("firstNewCameraReleaseRequestMs",-1);
                long gap=row.optLong("releaseRequestGapUs",-1);
                if(release>row.optLong("elapsedMs",-1) || gap/1000>release ||
                    !cutoverObserved(boundary,new long[]{row.optLong("lastOldCameraPtsUs",-1),
                        row.optLong("firstNewCameraPtsUs",-1),gap,release})) return false;
            }
        }
        return true;
    }

    static boolean cutoverObserved(long boundaryUs, long[] receipt) {
        return receipt.length == 4 && receipt[0] >= 0 && receipt[0] < boundaryUs &&
            boundaryUs - receipt[0] <= SEEK_TOLERANCE_US &&
            targetFrame(boundaryUs, receipt[1]) && receipt[2] >= 0 && receipt[3] >= 0;
    }

    // Start inside the first group, supersede the middle group with the last,
    // then reverse. Keep the schedule identical to player_probe/rapid.rs.
    record RapidSeek(long first, long second, long end) {
        RapidSeek {
            if (!(0 < first && first < second && second < end && end <= 18_000_000))
                throw new IllegalArgumentException("Invalid group order");
            for (long n : new long[] { first, second-first, end-second })
                if (n < 500_000 || n > 6_000_000) throw new IllegalArgumentException("Invalid group duration");
        }
        long[] triggers() { return new long[] { first/4, second+(end-second)/2 }; }
        long obsolete() { return first+(second-first)/2; }
        long[] targets() { return new long[] { second+(end-second)/4, first/2 }; }
    }

    static long[] seekTriggers(long durationUs) {
        return new long[] {durationUs / 5, durationUs * 3 / 5 + durationUs / 8};
    }

    static long[] seekTargets(long durationUs) {
        return new long[] {durationUs * 3 / 5, durationUs / 4};
    }

    static boolean targetFrame(long targetUs, long actualUs) {
        return actualUs >= targetUs && actualUs - targetUs <= SEEK_TOLERANCE_US;
    }
}
