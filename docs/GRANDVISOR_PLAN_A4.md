# GrandVisor A4 — Instant MultiView on Media3

### A4-01 · Fresh onboard activation (open)

See [Live camera readiness](A401_LIVE_CAMERA_READINESS.md) for measured tile geometry, camera selection, clock ownership, route limits and the separate tests for prepared and surprise selections.

[Plan A6](GRANDVISOR_PLAN_A6.md) extends this work to TV performance, spare decoder tiles, live prediction, moving previews and receiver-side verification. The A4 release criteria still apply.

A fresh camera was absent from the decoder when the user selected it. Keep that classification even if it becomes available in the meantime. Time selection → Apply, Apply → verified moving scene and selection → verified moving scene. The phone report records the two motion intervals independently under `releaseTiming.freshSingleOnboards`. Include failed attempts in the denominator. Re-adds, first bytes, cached inputs and unverified changes cannot earn a fresh-camera hit.

- On a local adaptive clear HEVC replay, admit one explicitly selected driver or one active automatic Director candidate. Keep the existing metadata promotion, memory reservation and programme read priority. Require the exact authenticated session, current network and output, one running decoder, normal speed and sufficient buffer. Skip speculation for restricted devices, live, protected and receiver-owned routes.
- Run the existing verified video splice at selection. Retain the programme audio track. Hide the new slot through the first matching EGL submission, even if the loader claimed it before the viewer cancelled. Revalidate the offer and viewer intent on Apply. Join unfinished work, or reveal an already installed camera through the layout. Retire unused slots after a bounded hold. No extra player.
- The Android test alternates two aligned synthetic HEVC/AAC readers. It runs 20 prepared and four immediate Apply attempts on one Media3 player. It checks decoded pixels and advancing submissions. The local fixture excludes F1 requests, production packing, screen scanout and speaker output. Keep actual F1 Live plus onboard tests, audio gaps, video continuity, cold misses and individual output routes as separate acceptance evidence.

### Build 141 phone follow-up

All 20 scripted edits submitted moving pictures on one video decoder. The installed-camera re-add took 38 ms and removals took 22–39 ms. The eight fresh additions took 1.28–3.80 s, with a 2.37 s median versus 1.88 s in build 131. Two edits used no network video reads and still took 1.91 and 2.54 s. A staged cut was 441 ms ahead at Apply, then the renderer consumed it during foreground setup. The phone run also demonstrated short ten-feed playback, recorded a 102 ms hide acknowledgement and showed two short buffer indicators outside the primary ladder. Its cold main frame arrived at about 4.04 s. Saved-camera work started early and the four-feed layout appeared at about 10.25 s.

- Start saved-camera offers and their timing work after the programme has submitted on the chosen output, its audio owner is ready and Media3 has refill reserve. Keep the AVC fallback available. Verify cold startup, saved layout restoration, and first audio separately.
- Stage the selected authorized camera parent while the picker is open. Wait within the existing budget for its exact resident inputs, use the existing memory admission, and validate the timeline and decoder capability before Apply. Keep a verified parent usable across later unread cuts within that parent. A short-lived guard can protect the proved cut using the existing video queue floor. Revalidate ownership, network, quality, programme readiness, and the actual renderer watermark on adoption and at arm.
- Use the earliest safe proved cut at arm. Keep the complete indexed composition path for fully local inputs so they avoid a second progressive build. A partial read still needs independent proof and budget admission. Record a prepared result only when the activated cut is the same one that was proved at Apply.
- Re-run the same physical picker and recent-feed pairs, including a silent replacement and a multi-add with separate programme audio. Compare first bytes, adoption, arm, moving frame, UI feedback, and audio continuity. Run the longer resource and TV checks separately. Build 141 established neither instant fresh additions nor sustained ten-feed capacity.

### Build 139 phone regression follow-up

The manual additions submitted moving pictures in 5.33, 1.93 and 5.32 seconds, compared with 2.17 and 2.66 seconds for the two observed manual additions in build 136. The scripted additions took 4.87, 5.13 and 32.78 seconds. The 32.78-second edit spent 31.00 seconds before arming and overlapped 18.14 seconds of programme rebuffering. The fourth edit failed in preflight. These are app-side observations from small, unmatched samples. The capture contains no TCL run. The cold phone start took about 4.83 seconds from the first observed offer acquisition to the decoder's first frame, including an initial 2.64-second preflight after the offer.

- **Programme priority.** The moving probe copies the incumbent clock to size its work. That clock previously promoted candidate reads to programme recovery priority just as the incumbent ran low. Keep candidate reads at preparation priority until the candidate serves real Media3 video demand. Stop an unclaimed clear local edit if the incumbent rebuffers for a full Media3 rebuffer floor. The incumbent retains its decoder and recovery; this guard does not resolve an upstream outage.
- **Exact source reuse.** Keep scoped cache and transfer reuse enabled for production prefix attempts. A cache hit or a joined response goes through the same source inspection before the prefix worker uses it. Measure consumed picker bytes, avoided duplicate origin requests and complete-parent fallback independently from actual early display. Build 139 did not demonstrate early pictures from the prefix path.
- **Cold startup.** Start race-data acquisition after the first cold local clear replay frame so timing, map and tower work cannot compete with the first authorised video pipeline. Bound the wait if the first frame is delayed. Verify watch-to-first-moving-frame, audio continuity, and map/tower readiness independently. The live and Cast startup policies remain as before.

### Build 136 physical follow-up

The signed phone capture reached two programme-first starts and no early decoded pictures from the progressive path. The TCL capture recorded an 8.39-second scripted add, two failed adds and a stopped attempt. Single-feed playback showed roughly 50 codec releases per second while the UI missed deadlines. With two feeds the compositor submitted roughly 30–39 pictures per second in full sampling windows. These are app observations. Retest against the same replay and retain separate visual and audio evidence.

- **TCL HUD and video.** Bound local map updates to about 30 Hz, sample the local tower at 2 Hz, and keep gear and speed drawing independent of the static fields. Prefer an independent clear video surface locally on the TCL, with compatible texture output for Cast and a fallback if the independent surface fails. Use one EGL latch owner on the TCL's independent clear output.
- **TCL startup and selection.** Start the programme first when the saved clear replay has a shared offer. The Amlogic decoder still rejects in-place format growth. A qualified manual resize can prepare the exact source while the programme advances, then release the old decoder before installing the new one. A failed preparation can retire the unpublished draft while the old scene continues playing. The serial transition still needs physical gap measurement.
- **Early clear output.** Completed source lanes with known-length trailing clear boxes can qualify after independent full-lane parsing while other lanes are still arriving. Incomplete suffixes remain pending. Invalid metadata and mismatched timelines still decline. Retire the optional arena before whole-parent composition when it has supplied zero units. Log the requested reservation, memory budget and output ceiling on refusal. Compare genuine prefix consumption, time before arm, time to moving picture and useful cached bytes on a matched physical run.
- **Cast.** GrandVisor Cast and Google Cast remain supported. Their captured clear baked starts met playback smoke expectations and waited for the existing HLS holdback. Protected receiver qualification remains separate. The dedicated Miracast / Smart View route is retired. System mirroring is managed by Android.

### Build 131 phone follow-up

The standard scripted submission screen improved from 19/20 to 20/20. The four-to-eight expansion moved from 5.69 to 3.80 seconds. All 20 measured edits used one video decoder and recorded zero audio underruns. The separate ten-feed attempt retained the eight-feed programme after its nine alternate audio offers exceeded the optional-track queue limit. Overall physical acceptance remains open.

- **A4-01 and A4-03.** Optional audio admission now follows the archive camera limit and retains two concurrent discovery lanes. The picker can reuse an exact retained parent even outside the 500 ms target, and uses the earliest proved unread start within that parent. The benchmark still measures the time to submission. Three fully cached edits in build 131 spent 1.10–1.78 seconds after arm. Those waits require physical remeasurement at the same replay position.
- **A4-02 and A4-05.** The 1.66-second startup episode began at initial composed installation. In the trace, the starting parent left only 26 ms until the next parent and the first demand for that next parent waited 971 ms. Cold local preparation can now begin that exact successor while the starting parent is being composed, through the existing memory and worker limits. Startup is recorded separately from later rebuffers. A committed rewind target gets programme network priority. The seek threshold, selected-audio buffer floor and installed-decoder safeguards still apply.
- **A4-08.** The fixtures exercise all ten session audio offers, already verified picker boundaries, old-watermark rejection, a short startup tail and the startup/rebuffer distinction. Live-provider ten-feed output, near-instant cold switching, rapid intermediate frames and hardware startup are still physical checks.

### Build 130 phone capture and follow-up

Two manual picker additions took 1.81 and 1.14 seconds to moving video, and a map add took 2.53 seconds. A still-installed feed returned in 48 ms. One cached manual addition did no network I/O and still waited 0.90 seconds after the queue arm. The standard paired run recorded zero of eight fully prepared apply inputs. The four-to-eight expansion took 5.69 seconds. These are app observations on the captured phone route.

- **A4-01 and A4-03.** A still-moving clear feed now has an exact-session restore before starting an offer job. Auto can prepare the picker’s actual renderer window when every input is resident. Adoption checks that the foreground chooses the same rendition, owner and unread cut. A one-frame forecast miss can try one earlier observed cut when programme reserve allows it. The same dual-stream IDR and live queue proof still decides whether it arms.
- **A4-01 and A4-02.** Mixed HEVC preflight previously rejected the eight-to-ten case before inspecting source tiles. It now checks up to ten on the clear path, retains its tile and decoder limits, and can retry one lower advertised rung for newly added Auto feeds. It keeps existing feeds and manual quality pins. Unfit selections retain the existing programme and report the quality or feed-count action.
- **A4-01 and A4-05.** Rapid input reports retain each action ID and can attach the hardware-rendered acknowledgement to its own completed report. This is frame submission evidence. The observed 1.33-second rebuffer preceded the first Director opening. Buffer entry and exit now report the same episode identifier, with playback age, renderer read position, buffer reserve and active programme reads at entry. Its root cause is still unestablished.
- **Physical comparison.** Match manual and scripted retained, prepared and cold adds on the same F1 Live and onboard replay. Measure first moving video, queue wait, audio and release owners. Repeat the eight-to-ten case with pinned broadcast quality, then with Auto. Keep phone, TV, Cast, protected playback and sustained resource evidence separate.

### Build 129 phone capture

Two manual picker additions reached moving video in 2.77 and 2.99 seconds. Both acknowledged input within 37 ms. Preparation to queue arm took 0.83 and 0.99 seconds, followed by 1.94 and 2.00 seconds to moving submission. The benchmark reached eight moving feeds with one active decoder. The 64 MiB cache showed 83 hit lookups, with video served from cache or a joined read in 13 of 42 preparation reads. The combined map and tower screen used 154.6% of a CPU core and peaked at 557 MiB PSS with one feed. One Smart Director edit recorded a 138.5 ms EGL gap. These measurements establish the phone evidence points and leave overall acceptance open.

The finite HEVC handoff now compares the verified picker cut with the earliest retained unread cut using the same playback-clock sample. It keeps the earlier valid choice. Recheck the position in the selected parent, readiness on Apply, queue arm, first moving submission and main programme continuity with matched manual and automatic edits. TV, held AVC single-decoder, other supported outputs, and CPU and memory endurance retain their respective scope and verification status.

The follow-up searches the actual unread renderer queue for a matching pinned parent. Camera and rewind cache reuse require the same network scope as the eventual read. A waiting camera detaches from an exact shared read as soon as its runway expires and leaves the running producer alone. Ordinary manual camera comparison history excludes automatic Director inputs. The outcome denominator, freshness checks, decoder and programme buffer safeguards remain the release gates.

Automatic removal reports the actual route and layout blocker, waits for blocked state to change, and settles a rejected edit without replacing the programme. Codec releases created before a replacement's initialization cannot retire that replacement. An underrun from a replaced period remains visible in diagnostics without changing the new programme's recovery state. Verify platform callback ownership on real teardown, seek and surface recovery rather than attributing every late platform warning to the app.

The optional eight-to-ten clear replay picker probe records motion, decoder count, programme identity, audio underrun delta and PSS separately from the normal A4 score. It requires an advancing eligible baseline, sufficient time, authorized driver onboards and a compatible reserved layout. It measures scripted capacity only. Ten automatic feeds and sustained resource qualification still require device evidence. TV moving map focus targets consume worker samples in their own subtree. The tower reuses unchanged rows without copying an entire row list during unchanged clocks. JNI lane fixtures now check actual foreground and prefetch atomic-claim receipts. These checks complement the existing ordinary cancellation, restore, commentary, quality and origin recovery fixtures. Resource limits and phone and TV parity remain separate device gates.


### Build 98 physical trace and follow-up

The two rotated phone segments cover one authorized clear HEVC Abu Dhabi replay. The app reported 32 of 33 automatic moving-layout selections. One pit stop installation was superseded before a second matching frame. Sixteen closes took 24.9–63.5 ms to moving EGL submission, while four single-camera additions exceeded 3.5 s. All 34 selections kept one active video decoder in the captured before/after receipts and recorded no increase in programme underruns or sink gaps. These app receipts do not close a physical display or audio gate.

- **A4-01 and A4-03.** Limit a borrowed moving-camera request to the measured runway for the current safe cut. A foreground candidate falls through to its existing authorized fetch when waiting for another source would consume that runway. A camera handoff without a moving-clock sample uses the existing bounded preparation window and can still share a read. A rewind can join an exact authorized in-flight fragment for up to 100 ms, then take the regular demand path. Keep the imminent programme and reserved rewind pair within the existing byte and reader limits. Run matched warm, cold and rapid-seek cases on the same replay to establish whether the 4.39 s tail and the four cold rewind reads improve.
- **A4-02 and A4-05.** The capture has 416 nonblocking queue refusals, terminal slot diagnostics and no reported late callback on the released codec owners. Four sink position regressions appeared across the rapid-rewind window, with no further increments during camera edits. Reset the sink's media-position baseline only on an observed flush or discontinuity. Preserve wall-clock and same-epoch regression checks. Physical audio and output continuity, exact native slot ownership, and the remaining eligible Rust coverage require separate evidence.
- **A4-06 and A4-07.** Move composed archive cache housekeeping off Main with a seek-epoch fence. Keep clock ownership in Media3. Retain the normal phone and TV tower controls while limiting Cast-only feedback registration to Cast. Initialize Coil's disk journal on its background dispatcher. Measure the effect with map and tower separated and with matched startup and thermal conditions.
- **A4-04 and A4-08.** The existing AVC single-decoder hold applies. Build 98 did not exercise legacy AVC, protected playback, both Cast routes, hardware TV input, network replacement or long endurance. Use physical acceptance for those routes and retain separate signed-package and fixture checks.

### Output acceptance coverage

The current candidate defers standalone protected Chromecast until an independent receiver grant is available from F1 TV. Clear Google Cast, local clear and authorized protected playback, GrandVisor Cast, and eligible wireless display routes remain in scope. Physical acceptance is recorded separately for each route.

#### Programme-first startup and moving camera changes

| Output | Startup and camera change path | Acceptance evidence |
|---|---|---|
| Local clear HEVC replay | Start the saved programme before the optional cameras. An installed adaptive archive can use the earliest unread parent whose independently verified video units and remaining transfer fit within its buffer reserve. | Record the first programme picture and audio, the first moving onboard, decoder peak, underruns and exact cut. Compare the same replay and quality with the whole-parent path. |
| System mirroring | Android manages device mirroring and its protected-output policy. GrandVisor's dedicated Miracast entry point is retired. | Outside the app's Cast release gates. |
| Clear Google Cast and GrandVisor Cast | A confirmed baked output can add or restore cameras on the sender's existing clear atlas while its programme stream remains active. A receiver that owns playback retains its current load during supported replacement preparation. | Measure both the decoder-owner receipt and first moving picture on the TV. Test baked and receiver-owned modes separately. |
| Local protected or protected GrandVisor Cast | The installed programme remains active during compatible preparation. A reserved native worker can prepare encrypted picture plans as bytes arrive. Only the independently validated complete protected output can publish through the existing Widevine path. | Compare `GB_PROTECTED_PLANNING` early picture counts with the exact subsequent native publication and visible output. Verify the decoder and programme audio through the cut. A cold single-decoder programme-to-atlas change and pre-tail secure display remain unqualified. |
| Standalone protected Google Cast | Requires independent F1 TV authorization on the receiver. | Requires a configured receiver grant and its own verified Widevine session. |

The clear decoder fixture withholds the tail until a picture arrives, then checks the first decoded pictures against whole-parent playback using the same asset. It measures the Media3 input path. The acceptance thresholds still require signed hardware runs with authorized F1 sources for each supported output.

A4 applies to local clear and authorized protected playback, GrandVisor Cast and Google Cast. Evaluate each route against its actual video owner and receiver capabilities. A pass on the local clear atlas cannot close a protected or receiver-owned path. Separate secure single-decoder composition from independently owned Media3 players, and distinguish Google’s standard receiver from the registered layout receiver. Use the existing protected and Cast authorization paths throughout.

For each supported route, collect separate switching, incumbent picture and audio, cache, decoder/renderer retirement, resource and reconnect receipts. On both Cast routes, record the receiver’s accepted load, visible picture and decoder count as well as the sender’s request. The cross-plan route matrix records the candidate behavior and what still requires implementation or physical evidence. [A5 output coverage](GRANDVISOR_PLAN_A5.md#output-coverage-for-a4-and-a5)

- **A4-01.** A native TV live HEVC addition can keep the current atlas and programme audio publishing during preparation when the requested camera is part of the same authorized offer and there is spare native capacity. The candidate uses the existing renderer owner and checks the live position before committing. A matching GrandVisor Cast receiver can hide a window in the running atlas without replacing media.
- **A4-02.** A protected source-only preflight checks the timeline on the existing Media3 looper before attaching the replacement source. GrandVisor Cast continues the incumbent while checking account and manifest prerequisites, and supports cancelling a matching preflight while the prior provider session is intact. These paths still need renderer, audio and ownership evidence during successful protected changes.
- **A4-08.** Protected Google Cast requires independent provider authorization on the receiver. Physical phone and TV acceptance still requires separately recorded results for direct playback, wireless display and each Cast route. The new paths do not close those gates.

Updated paired receivers advertise support for up to eight native atlas sources. The sender honors the reported limit and checks its composition memory budget. The receiver checks the actual encoded HEVC format before opening the player and confirms the selected authorization mode before using an extended atlas. The relay derives its resource-entry limit from the tracks it publishes and keeps the existing byte and reader ceilings. Verify seven- and eight-camera loads, current commentary, removal and same-load restoration, secure decoding and rejection on less capable receivers.

On GrandVisor Cast, a retained-window removal now waits for an exact TV compositor receipt before starting media retirement, with a bounded fallback for a missing receipt. A qualified replay can restore the same authorized camera and TV window during a bounded retention period without loading media again. Compare the TV submission receipt with the phone request and measure actual picture, audio and resource use separately.

A paired live camera edit keeps the installed programme clock while its replacement relay prepares. The sender waits for fresh telemetry from the active TV load and coverage at the moving position. The updated receiver validates the same live programme and confirms the candidate window before authorization and again before installing it. Compatible clear and protected edits can reuse the existing Media3 player and display. Sample-queue restarts and any audio gap at the media-period change remain release checks.

An already-authorized camera may continue on the TV's active Widevine grant when F1 returned that exact channel under the same licence. The receiver rechecks the account, network, programme audio and matching audio/video DRM data before keeping the existing manager. A compatible camera outside the displayed layout can avoid a redundant PLAY round trip this way. Live and replay preflight can warm the exact candidate startup resources within the incumbent buffer reserve. Measure the resulting audio and picture gap at the Media3 period change.

During a paired replay replacement, the TV can validate the relay while it prepares its own account. It rechecks the current replay window before requesting a provider grant, while the incumbent entitlement can still be retained. It rechecks the clock after authorization and before installing media. A verified clear archive can also stage a transfer from a separate Android Presentation to the standard Google Cast receiver. The standard receiver uses status from the matching load and aligned clocks. The registered receiver still requires its frame receipt and the timing receipt when enabled. Physical picture and audio continuity remain route-specific release checks.

For a compatible clear or existing-grant protected edit, the paired receiver can transfer its already prepared DASH source to its Media3 player on the same playback looper. This keeps the loaded timeline available at the change, with the exact scoped startup cache available for subsequent resource opens. Transfer requires the same actual grant and retires the source-only caller after the real player creates its period. Check for a duplicate manifest fetch and measure the renderer gap separately.

A compatible paired edit can keep the incumbent moving until the next independently decodable video segment when the cut is imminent and the candidate has matching audio coverage. The receiver uses the actual prepared Media3 window, abandons the planned cut if a user seeks or the programme loses its buffer reserve, and logs when the cut is reached. Compare committed latency, audio and video continuity against the same edit at an ordinary seek position.

A paired camera replacement can recover after switching media on the existing player if it still holds the same clear route or protected grant. The receiver checks the exact previous relay, programme position, audio track and video format, then prepares it on that player. It acknowledges restoration only when the old load is ready and its compositor has submitted a fresh frame. The receiver restores the old timing epoch and clears obsolete timing packets. A failed or unavailable restoration stops with an identified load error. Exercise playback errors and first-picture timeouts during replacement on a paired TV.

A paired single-channel replay or live feed can stage a return to a separate Android Presentation on the phone's existing Media3 source. Live output additionally needs a fresh receiver wall clock from the current load and coverage of that instant in the phone's seekable window. Protected output requires the currently negotiated secure display and an actual frame from its own SurfaceView after the phone obtains keys through its existing DRM session. The exact TV load acknowledges the mute before the staged phone player becomes audible. The prepared source does not seek a second time during handoff.

For a paired composed HEVC replay, a wireless Presentation can stage a local rolling atlas from the same authorized F1 offers. Admission requires a free composition slot and spare memory so the TV relay can keep running. The phone prepares muted programme audio and a single composed video decoder, with the replay position mapped between the receiver and the phone's actual programme window. Protected replay also requires the current secure display mode, phone-side Widevine keys and a codec-correlated submission on that display. The old TV load acknowledges mute only after both local playheads align. An invalidated display, selection, authorization or playhead retires the candidate and restores the active TV audio. Exercise this replay handback with clear and protected feeds, a moving or paused playhead, a failed local authorization and cancellation after the mute receipt.

A live HEVC atlas can also return from a paired TV to a wireless Presentation. Admission requires a fresh clock from the exact TV load and the same fixed programme start used by its relay. The phone maps DASH timestamps, HLS programme dates and the seekable local Media3 audio window to that one clock. The TV remains active until the phone aligns audio and video and submits a frame on the current display. The installed atlas continues on the same clock when the live window slides and during a buffered seek. Qualify both protocols, window rollover, timeshift, DRM and cancellation on hardware.

For baked clear output, the wireless Presentation can take over the existing Media3 programme and single video decoder. The sender converts the receiver's current HLS position to the original source position using the first published keyframe. A moving receiver must have enough published media to continue during the bounded transfer. The private encoder waits while the decoder changes displays. Require a decoder-correlated frame on the new display after the aligned seek and an audio-mute acknowledgement on the old load. When a transfer is rejected, restore the producer's original playhead and input while the old receiver is still available. This path uses the paired or registered Google receiver’s clock, or the standard receiver’s current live range and reported absolute media start when present. Exercise moving, paused, short-runway and output-loss cases on hardware.

A composed HEVC replay or live stream can prepare on a second paired TV while the incumbent TV retains its load. This applies to clear and protected atlases whose visible feeds and programme still match the installed selection. The second TV gets a separate peer-scoped relay and, for protected playback, obtains its own licence through its signed-in account. Alignment converts the programme position into the destination's loaded DASH window and rejects a target outside that window. Live handoff additionally requires the same known programme clock and a seekable candidate window. Measure provider session overlap, compositor submission, actual audio and resource use on both TVs.

A clear baked programme can transfer between paired GrandVisor TVs with the original phone decoder, encoder and audio producer. A second peer-scoped TLS relay serves references to the same HLS segments. The TVs identify the first media sequence of their actual loaded windows. The sender aligns them against the matching producer's bounded sequence timestamps, including unequal segment durations and window rollover. The candidate must confirm its own frame, alignment and volume before the original relay is withdrawn. Include cancellation, retired-segment reads and a resource comparison against one receiver.

Clear archive playback can transfer in both directions between a Google receiver and a paired GrandVisor TV, or between two paired GrandVisor TVs. A paired or registered Google destination with requested overlays must report their draw against the issued timing sequence and seek epoch. The candidate also reports an aligned clock and first picture. After a handoff seek, the paired destination reports a newly submitted frame for the post-seek generation. The standard Google receiver has no independent overlay channel. The current output stays available until the candidate's audio change is acknowledged for that exact load. Physical coverage still needs moving and paused transfers, a timeout during alignment, and late or rejected audio acknowledgement.

Paired TVs can stage the same transfer for one directly authorized live or replay channel. The destination obtains its own grant. A live candidate maps the current incumbent event time onto its own seekable window before taking over. Missing wall-clock evidence or a race instant outside the new window leaves the incumbent playing. Verify replay and live cases separately, including secure output, a timeshifted position, different live-window origins and grant refusal.

A local protected replay can hide a retiring secondary window on its current atlas while the replacement is prepared. The preview requires the current video owner, selection epoch, and the same visible audible programme. A failed or superseded edit clears the preview. When the incumbent capture is still refreshing, a preflight failure hands publication back to that producer. An eligible surviving video owner keeps its decoder role during removal, and outgoing tiles remain available for rollback until the replacement source installs. After a successful handoff the temporary Media3 source caller retires, while the newly installed source stays with the player.

The same protected replay removal can stay on an Android wireless Presentation when its display still supports secure output and protected buffers. It requires a programme submission from that Presentation's renderer and a matching negotiated display mode. Changing the display or mode invalidates the pending edit. This path uses the existing protected surface and leaves system-mirrored playback under Android's existing rules.

### Rust authority in the December 24 exports

The source verifier found every registered source anchor. Across the five raw #98 TV and phone logs, the reconciler found two consumed restore permissions, nine matched ordinary selection accepts and zero duplicate or unmatched receipts. Ordinary selection cancellation was unexercised. All six observed quality reservations and claims followed the platform path, and the ordinary quality and commentary routes remained unexercised. Origin admission had 33 consumed receipts, but the raw logs supplied neither a matched programme or preparation recovery probe with body progress nor a binding to an exact APK. These observations cannot close A4-05. The four experimental AVC routes remain held. [Physical checks by production route](A4_PHYSICAL_ACCEPTANCE.md)

### Rolling Cast producer work

The native Cast producer requires a free composition slot before it registers a replacement. A full producer registry can no longer cause this path to evict the oldest running composition. The producer queries memory headroom when it first chooses how many sidecar tracks to prepare in parallel. Steady playback already admits one sidecar worker. It now skips the repeated memory query and processes that single lane in order without spawning a waiter per track. Parallel and dynamically prioritized archive requests retain their existing worker rules. Measure the producer's CPU and frame pacing on the same device and stream before crediting a sustained gain.

### Current signed candidate · build 91

GrandVisor 1.0.2654 at `82acd9813dfc87408fea68bd659cc63ecd247007`
passed all four native builds, both Android fixture suites, and the paired
signed phone and TV install and launch checks in 17 minutes 49 seconds. Its
Android version code is 102654. The downloaded ZIP matched the workflow checksum,
and the APK passed alignment and certificate verification. Its SHA-256 is
`de2967794a900c7e7258ef4044ad5a156960d5dfb1faa9c86f50a5f3ff797592`.
[Workflow and signed install receipts](https://github.com/cooldarshak/GrandVisor/actions/runs/51375363093).

This is the next candidate for physical switching, decoder and network recovery,
Rust authority, HUD, sustained resource, and phone and TV parity evidence. The
pit-stop trial exercises the authorized HEVC camera path in this diagnostic
candidate. [A5 feature and startup evidence](GRANDVISOR_PLAN_A5.md) · [Physical acceptance checklist](A4_PHYSICAL_ACCEPTANCE.md).

### Previous signed candidate · build 86

GrandVisor 1.0.2644 at `463bea7df93c60dd3115f48aeb0ad2d9311b1360`
passed all four native builds, both Android fixture suites, and the paired
signed phone and TV install checks. The downloaded APK's version code is
102644. Its signature matches the existing install certificate, its ZIP
alignment passed, and its SHA-256 is
`1641e19cac8ae2ebd38b0d52f84705d064c698fa7d6c74c1674ee536f8a5682e`.
The [workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/51329754444)
contains the paired install receipts.
The [phone](https://github.com/cooldarshak/GrandVisor/actions/runs/51329754444/job/158573661517)
and [TV](https://github.com/cooldarshak/GrandVisor/actions/runs/51329754444/job/158573662028)
emulator jobs each recorded 29 passing non-AVC instrumentation cases across
11 classes. This verifies the automated fixture gate for build 86. The latest
physical evidence remains the build 84 capture below.

Build 85 packaged and installed, then failed the combined gate because both
emulator tests searched for the old HUD screen button label. Build 86 tests
both diagnostic buttons and passed the combined gate. The production app
code is identical between these two builds. The physical acceptance checklist
still applies, including measured performance, recovery, and runtime authority
on the device. AVC single-decoder qualification is held.

### Previous signed candidate · build 84

GrandVisor 1.0.2640 at `258c09832233cd97110535177e048e17475bfd38`
passed all four native builds, both Android fixture suites, and the paired
signed phone and TV install checks. APK SHA-256 is
`d186d2f8d64377fa3d74c323823b3f3572913a16399edb5edcea3843ca32cf77`.
The [workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/51313648874)
contains the install receipts. The candidate includes the recovery fixes below
and the build 83 HUD changes.

### Latest device capture · build 84

The [phone review](A4_BUILD_84_REVIEW.md) covers all 18 one-minute resource
windows. The replay sustained about 50 fps on one video decoder with zero
reported drops or audio underruns. Every window exceeded both resource
ceilings. Adaptive brightness and starting thermal state differed, so the
matched run remains unverified. The export contains no separate network
recovery or TV capture.

### Resource follow-up · A4-06 and A4-07

The stable build 84 one-feed route used a one-slot atlas through TextureView.
Four and eight feeds used the same atlas dimensions. Move constant clear
TextureView shader state to EGL-context setup so a frame updates only the
state it needs. Add a one-feed four-state overlay screen with app-thread CPU
endpoints. Steady reports identify direct Media3 versus installed atlas output
and retain the atlas dimensions. These changes leave the resource limits and
the required phone and TV measurements in force.

The short HUD screen supports one, four and eight feeds with repeatable overlay order. The resource verifier can now compare matched one-feed direct and one-slot atlas screens on the same surface backend. The A5 direct preload comparison also separates source-timeline reuse from codec callbacks and reports per-arm process memory samples. Foreground memory-pressure callbacks trim released Media3 pool blocks off the UI thread and reconcile completed retirements. The direct, staged and archive picker workers also submit their existing system memory samples to the cleanup policy before declining optional preparation. Active decoder allocations and loading targets keep their original ownership. Use the existing steady and endurance limits to accept resource changes.

Prepared picker handoff now checks the incumbent selection during speculative staging and the exact committed selection when the archive graph adopts the candidate. The verified tile identities, offer order, owner and cut must still match. One muted secondary replacement can use the same preparation path as an addition. The physical switching and continuity gates still require device receipts for actual consumption.

Recording a replay and drawing clear video share a GL context. The recording shader changes that context's active program and vertex arrays. The clear renderer now restores its own bindings before the next display or Cast draw and skips texture-matrix uploads while the matrix stays identical. The existing render-stage log records uploads so a matched device run can measure the effect. The phone evidence in build 84 assigned about 12% of a core to video GL with both overlays active. It did not measure GPU or SurfaceFlinger time.

### Previous signed candidate · build 83

GrandVisor 1.0.2638 at `d0dd3fb1fa40ca37f68ee9d42c4dcb0d416b0e77`
passed all four native builds, both Android fixture suites, and the paired
signed phone and TV install checks. APK SHA-256 is
`271edf1abf74973a47ea2870eae0522a74250c78a418bcfb9f25b2562268f85d`.
The [workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/51306846656)
binds the install checks to that APK. The candidate defers unused map sampling
work and fences queued HUD frames across surface revisions. The physical
resource, lifecycle, network, session authority, and parity checks remain open.

### Network recovery follow-up · A4-03 and A4-05

A preparation probe can still hold a transport lane after the programme has
recovered. Retain that reservation until the probe returns bytes or terminates.
Treat its completion as a retirement and preserve the later outage's retry delay.
When the default network changes, retire every elected probe against its original
generation in both evidence paths. An archive edit cancelled during an in-flight
read discards the probe result and closes the request. Capture reports distinguish
ended probes from probes still open at export. A real authorized network change
and resumed picture and sound remain the physical check.

### Previous signed candidate · build 82

GrandVisor 1.0.2636 at `264c47a20df7681ebbef9965c3d24c407c28dc6b`
passed the phone and TV fixtures and signed install checks. APK SHA-256 is
`4a8d747cbe1c3980be54ee0faa5583e347805299a75161ffacc4901afca8bea9`.
The first phone smoke attempt timed out opening the signed-out token form.
The second attempt passed the paired release gate with the same APK SHA-256.
The [workflow run](https://github.com/cooldarshak/GrandVisor/actions/runs/51296717380)
contains the verification results. The [build 82 device review](A4_BUILD_82_REVIEW.md)
records the latest phone evidence across all eight milestones.

### Latest device capture · build 82

The HEVC ladder met 19/20 revised app submission limits. One initial add
had unverified readiness. The backward seek passed at 527 ms, cache use
increased, and the terminal archive cleanup retired off-main. The manual map
add took 4.56 s from handler entry to motion submission. The dedicated picker
had no proved prepared cut. The short phone HUD screen improved in absolute
CPU and PSS but remained above the steady four-feed thresholds. The capture
left ten active Rust routes unobserved and contained no physical TV or sustained
resource run. AVC single-decoder remains on hold.

### Previous device capture · build 81

The HEVC ladder met all 20 submission limits. Installed feedback, the dedicated
prepared-cut check and the backward seek still missed their gates. Phone CPU and
PSS were high with overlays off and with both enabled. Native metadata known
misses were observed. The follow-up addresses terminal cleanup, locally canceled
reads, ordinary Rust authority fixtures, sustained resource ownership and thread
sampling, direct tile inflation and distinct remote Apply timing. Use the
[device review](A4_BUILD_81_REVIEW.md) for the evidence by milestone.

### Previous device capture · build 80

The switching ladder met 19/20 submission limits. The late picker warmup
promoted an exact resident group and the foreground consumed a fragment. The
next candidate extends staging to the active lanes after a successful adaptive
splice and shortens the worker queue opportunity for slow retained lanes on
multi-additions. Both changes need physical validation. The four matched HUD
windows exposed a high overlays-off CPU and PSS baseline. Keep the lifecycle,
authority, steady-resource and release gates open under the
[physical acceptance checklist](A4_PHYSICAL_ACCEPTANCE.md).

### Previous device capture · build 79

The [build 79 device review](A4_BUILD_79_REVIEW.md) records 20/20 scripted
submission results on both supplied replays and the remaining picker handoff,
lifecycle, cache, Rust, HUD and resource checks. The follow-up preserves an
exact resident upcoming parent across a late Apply while keeping full foreground
validation. Keep AVC single-decoder on hold.

### Previous checkpoint · build 77

The [build 77 review](A4_BUILD_77_REVIEW.md) covers every milestone. The two
HEVC replay runs met 18/20 and 20/20 revised submission limits. The candidate
removes synchronous route lookup from bandwidth decisions, shares timing-tower
text measurements across rows, adds a short four-state HUD CPU/PSS screen, and
validates capture, replay and APK boundaries when auditing multirun exports.
AVC single-decoder remains on hold. Use the separate
[physical acceptance checklist](A4_PHYSICAL_ACCEPTANCE.md) for closure.

### Build 65 evidence and AVC single-decoder changes

The Imola three- and four-feed attempts both failed before decoder startup. The
Rust SPS reader accepted only 0x67. The log captured 0x27 on the programme and
onboard. Both are legal nonzero AVC reference priorities. The shared colour and
geometry reader now accepts 0x27, 0x47 and 0x67, preserves the original bytes
and still rejects forbidden headers, zero priority and incompatible colour.
Report an invalid sequence header separately from a colour conflict.

Replaying the unmodified records now plans both 300-frame onboard segments at
50 fps with three 100-frame groups each. The programme SPS parses at 1920×1080,
but its interrupted record contains only 92 samples. Keep it incomplete. A
different two-feed archive failed rendition selection. Both fallback tracks
reported 30 fps. Their master offers were absent. Record otherwise compatible
rates on future declines and keep 30 fps outside the 25/50 fps planner.

Clear AVC and HEVC now share the 24-feed selection ceiling in single-decoder
mode. Four remains the independent-decoder fallback limit. Validate actual
playlist coverage, input bytes, decoded memory, hardware throughput and
authorization before admitting a scene. Compressed groups retain their 16 MiB
maximum. Large grids can reserve one additional lane when budget permits.
A declined selection must never start a separate decoder per camera above four.

Host regression coverage includes all header bytes, both Annex B prefix lengths,
reordered 100-frame transport groups at 1080p and 540p, Rust packing and JNI
timing through 24 lanes, and pixel comparisons after one software decode of a
24-camera low-resolution sequence. These are synthetic inputs. Device closure
requires a single active video owner, advancing programme and onboards, audio
continuity and successful camera edits and seek on the actual replay.

### Build 64 · legacy AVC preflight and reproducible diagnostics

The recording matches signed APK 1.0.2600 at `5d2414c`. Both attempts on replay
1000003917 stopped before the AVC scene opened its first decoder. The two-camera
attempt rejected channel 1016 segment 222 at COLOUR. The three-camera attempt
rejected channel 1025 segment 224 at COLOUR. Channel 1016 segment 224 also reported
EXTRACTOR 15 ms later. The original exception type and header were absent, so the
capture cannot resolve interruption versus malformed input or the exact VUI values.
The packet-length rejection from build 62 did not recur. A fallback codec reported
limited BT.709 SDR output. Its derived output cannot establish the source SPS.

The Rust timing planner now reads raw AVC colour signalling on the transport path.
Use limited BT.709 SDR defaults for missing fields on compatible progressive
8-bit 4:2:0 feeds of at least 960×540. Reject conflicting declarations, HDR, full
range, unsupported syntax and underspecified smaller frames. No changes to
protected playback or the CMAF colour policy. Keep the original NAL units.

With diagnostic recording on, `AVC_TS_V1` records the clear Annex B SPS/PPS
returned by the demuxer, programme and segment clocks, audio anchors, decoder-order
relative PTS, sizes and sync bits. The table caps at 600 frames. Incomplete data
is marked. At a packet rejection the record includes the four-byte TS header and
up to two adaptation header bytes when safe. A read-ahead offset is not a packet
index. The capture excludes media samples, URLs, credentials and protected streams.
Join phased records to `AVC_OWNER` by attempt, then inspect `AVC_PHASE_CUT`,
`AVC_PHASE_READY`, `AVC_PHASE_COST`, `AVC_PHASE_CODEC` and fallback or retirement.
A planned segment alone cannot prove that the scene started or displayed motion.

Run the offline check from the repository root with an exported log or ZIP.

```sh
rustc --edition=2021 scripts/a4_avc_replay.rs -o /tmp/a4-avc-replay
unzip -p Benchmark.zip '*.txt' | /tmp/a4-avc-replay
```

The VUI fields are width, height, full-range flag, primaries, transfer and matrix.
Code 2 in the last three fields means unspecified. The tool replays the production
header and timing checks. Payload-dependent validation, device admission, visible
output and audio require separate evidence.

For the separate 1000010453 switching benchmark, all 20 standard edits met
submission limits. The installed reveal took 140.5 ms. The rapid cases, two
standard feedback checks and both installed feedback checks missed. Picker
preparation before Apply was unverified. Keep these device checks open.

### Candidate after build 62 · implementation and verification boundaries

The signed candidate uses the production player for both pointer and scripted changes.
Compare from the same input milestone, with the same number of incoming cameras,
readiness and replay position. Keep feedback, submitted motion and visible motion
separate. The existing thresholds, 64 MiB ceiling and guarded fallback still apply.

| Milestone | Code and repeatable check | Evidence to collect on the candidate |
|---|---|---|
| A4-01 · Camera edits | The picker starts a transfer only after reserving the incoming fragment. Concurrent taps and composition work compete for the same claim. Cancellation, stale tickets and failed publication release it. Exercise simultaneous reservations in `FiniteArchiveMetadataReuseTest` and the paired picker replay. | Match two additions under touch and automation. Record preparation, consumed media, correct motion, audio and surviving playback. |
| A4-02 · Output ownership | `VideoCodecOwnersTest` covers out-of-order releases and callback time moving backwards. Only a qualified output advances the watermark. A seek invalidates direct selection evidence even with recording off. | Correlate codec generations with frame and audio traces. Same-name releases remain ambiguous without platform evidence. |
| A4-03 · Reuse | Account for concurrent bytes and slots before speculative reads. Use the byte range or a bounded estimate from rendition and duration, then validate actual size at publication. Protect current playback and reject duplicate or cross-network work. | Compare repeated network reads, rewind consumption, entry pressure and useful bytes in real edits. |
| A4-04 · Legacy AVC | `AvcFragmentTimingTest` and `AvcPhasedTransportAndroidTest` exercise split headers, null packets, clock padding and malformed payloads. Only bounded padding may be ignored. Demand complete pictures and valid timing before composition. | Recheck the failing Imola inputs. Require one decoder with advancing feeds and working seek, removal and restoration. No original packet bodies were available in the log. |
| A4-05 · Execution ownership | Count native timing plans for aligned and phased TS as well as CMAF. Reject duplicate, wrongly routed or unused native claims in `PlanA31PublicationTest` and the switch report. Android retains Media3, scalar controls and surface ownership. | Collect the unobserved operations separately. No credit for an unexercised replay or fallback. |
| A4-06 · Map, tower and TV | When only metadata is needed the shared clock waits until the next metadata deadline less a frame. Preserve motion and epoch updates. Check with `OverlaySampleScheduleTest` and the TV remote fixture. | Profile overlay cost, focus, freezes and visibility on a physical TV and phone. |
| A4-07 · Resources | `A4ResourceRunTest` and `test_a4_resources.py` separate outstanding and peak reservations from allocations and process memory. Missing counters stay unknown. | Compare matched one, four and eight feed runs, 100 cycles, 30-minute and race-length windows with energy and heat measurements. |
| A4-08 · Evidence and delivery | Check consumer counts, native routes and reservation accounting independently of speed. Run the phone and TV fixtures, verify the packaged candidate and reconcile both signed smoke results for one APK. | Keep real-provider, physical parity, independent review and release decisions separate from automated checks. |

### Build 62 · Two onboard selections and legacy replay

The capture used source `2d9d2d78b563bffaedf323814be288227336b60a`. The scripted replay
was 1000010453, the two pointer edits were on 1000010464, and Imola was 1000003917.
The timing below ends at submission of moving frames. Panel presentation was unmeasured.

| Pointer edit | Release to handler | Handler to armed layout | Armed to submission | Total after handler |
|---|---:|---:|---:|---:|
| 1 → 3 | 1.06 ms | 1,683 ms | 737 ms | 2,420 ms |
| 3 → 5 | 0.69 ms | 1,747 ms | 987 ms | 2,734 ms |

Both picked two incoming cameras. The first picker receipt supplied two playlists, one
initialization and one fragment in each case. The other source still needed prerequisites
at Apply. Neither observation has a matched scripted cohort. Compare incoming cameras,
replay, installed count, visible count, speed and readiness before attributing a difference
to input. Check the next safe cut, network, quality and starting heat separately.

| Work | Build 62 evidence | Intervention and remaining decision |
|---|---|---|
| A4-01 | All 20 scripted edits met revised submission limits on one video decoder with zero audio underrun deltas. Ten removals took 21.8–54.1 ms. Three feedback misses. Four picker promotions, zero prepared or consumed video receipts in the scripted rows. | Overlap a second explicitly selected camera's metadata with the first media read when safe. Keep a separate handoff for each metadata lane. Preserve the primary transfer when another lane is promoted. Verify useful bytes and both feedback and motion on the same edit. The cut must remain synchronized with the programme. |
| A4-02 | Nine late releases, 15 callback gaps and 23 display gaps. The 2,100 zero-wait dequeue observations do not count stalls. | Track decoder starts, releases and qualified output revisions by feed. Ignore retired callbacks and preserve a newer clock through an older release. Same-name instances use oldest matching callback order because Media3 supplies names. Check against codec and Surface traces before assigning platform warnings. |
| A4-03 | Six byte-limit declines. Group 313 lanes 7 and 5 read twice. Five rewind hits supplied 20,115,305 bytes and one read used the network. | Reserve incoming bytes before a speculative camera read, protect imminent inputs, validate actual size on publication and let cache-only readers join live transfers. Retain the 64 MiB maximum. Check pressure, changed networks, the remaining rewind read and useful bytes per stored byte. |
| A4-04 | Four transport adaptation-length rejections preceded AVC composition. Zero submitted AVC rows. | Accept bounded stuffing and empty packets with continuity checks, and report the failing packet header fields without stream data. Synthetic AVC proof cannot identify the exact missing header bytes from the original capture. Imola needs submitted AVC movement on one decoder, seek, removal, restoration and clean release before closure. |
| A4-05 | 2,713 sampled ownership records, zero reported findings. 14 of 23 operations observed. | Keep Android responsible for Media3 and input. Require production consumption evidence for the missing routes including AVC. Generated JNI tests and source checks only establish their own scope. |
| A4-06 | 3,038 of 9,893 sampled frames were slow. Two exceeded 700 ms, with a maximum of 1,426 ms. | Read ordinary focus during drawing, avoid per-card TV colour animators and unnecessary capture lists, and remove per-car hit-test allocations. TV opens on the first camera. Right at a row end can focus enabled Apply. Verify focus return, accessibility, freeze frequency and per-overlay frame costs under matched loads. |
| A4-07 | A mixed run cannot establish steady CPU, heap retention or heat. | Bound the concurrent picker work by playback reserve, memory admission, network, session and the existing deadline. Measure CPU, memory and battery for one, four and eight feeds, 100 edit cycles, 30-minute phone and TV runs and race-length playback. |
| A4-08 | Full switch audit missed feedback and picker gates. All 128 physical inventory cases were unknown. | Use the quick paired check for the two-camera regression. Retain the full campaign and separate hardware qualification. No automatic upgrade of evidence. |

### Decisions for the next A4 verification

**The 40.5 ms result was a reveal.** The decoder already had that feed in the
running picture. The cached single addition took 1,911 ms and a cached replacement
took 1,853 ms. Cached input still has to be brought into the playing picture at a
synchronized boundary. These are individual observations. Use the installed path
when the current scene, authorization, clock and quality allow it. Keeping every
driver running just in case would charge ongoing bandwidth, decoder time and memory.

| Check | Action and evidence still needed |
|---|---|
| 1. Legacy transport | Check segment 216 on channels 1025 and 1015, and segment 221 on 1025 and 1016. All four failed before decoder admission. Confirm the packet header evidence and one active AVC decoder with moving output. Never count fallback as success. |
| 2. Repeated reads | Compare media identity, generation, receipt and transfer owner for both group 313 requests. Confirm exact matches join and changed requests stay isolated. |
| 3. Capacity | Exercise a pending camera while a distant transfer finishes. Require storage refusal for the optional copy and continued foreground demand. Retain the 64 MiB ceiling. |
| 4. Picker reuse | Cover second taps during and after the first read. Verify actual fragment consumption after Apply, including a changed cut and an expired offer. |
| 5. Transition time | Compare the same cameras and timeline boundary. Report activation, preparation and submission separately. Reject lost motion or interrupted audio even on fast edits. |
| 6. Feedback | Check accepted and refused actions independently at 100 ms. Keep application frame submission and visible feedback separate. |
| 7. Decoder lifetime | Inspect late events against generation and surface lifetimes including teardown, rotation and seeks. Unattributed warnings remain unresolved. |
| 8. UI and TV | Exercise focus entry, shortcut, return, dynamic list removal and re-entry. Profile startup and interaction with map and tower separately and together. |
| 9. Memory | Check listener cancellation on Apply, pressure and exit. Compare retained bytes after repeated edits, including low-RAM TV and trim notifications. |
| 10. Rust ownership | The unobserved operations were archive.avc.phase_rows, archive.avc.planes, archive.avc.stitch, archive.avc.timing, origin.admit, selection.cancel, selection.restore, session.claim and session.reserve. Require actual eligible consumption, or record ineligibility by route. |
| 11. Focused comparison | Match manual use before running a full campaign. Keep failed, stopped, unmatched and superseded edits visible. Do not promote a short probe to a release verdict. |
| 12. Endurance | Keep real phone and TV power, heat, memory, continuity and presentation outstanding until measured. Holding the Rust NDK player does not block Media3 tests. |

**Focused verification.** Start with F1 Live alone on an eligible replay. In Layout diagnostics, open **A4 resource tests** and
choose **Quick check · add two onboards at a time**. The test uses real picker toggles for
two onboards, repeats when four onboards are available and returns to one. Only the test
schedules the choices over one second. It never inserts a sleep into manual Apply. Reports
use `A4_01_PAIRED_PICKS` and `FOCUSED_ONLY`. Run
`python3 scripts/a401_switch_timing.py <export.zip>` to separate these probes from the
release ladder and print the measured manual phases. Imola has a different entry route
and cannot be qualified by an F1 Live ladder.

**Manual switching follow-up.** In this capture the two successful presses lasted
67 and 75 ms. One other manual trace ended with PLAYBACK_STOPPED. It has no verified
moving result. The audit records stopped, unavailable and failed attempts separately.
When the export supplies a matching scripted group, compare each manual stage to
its scripted median. Match the next queued media boundary, observed source heights,
advancing, retained and warm readiness flags. The next queued boundary is a comparison
key, not proof of the actual cut. Network conditions and the time left to reach a cut
can still differ. Missing heights in earlier exports leave comparisons unverified.

With diagnostics active at 1×, a completed manual 1 → 3 or 1 → 3 → 5 edit supplies
camera IDs and target positions to the quick check within the same session. Start the
check from F1 Live alone. The check resolves the IDs against the current replay, skips
unavailable sequences and uses the catalogue for any unmatched step. It reports
position error and observed height matches, leaving unmeasured quality unknown.
Only the diagnostic script seeks to reproduce the manual position.

For a direct replay, the first camera can finish before the user chooses a second.
Keep the listener active within the original 2.5 s budget, leaving at least 500 ms
for another read. Apply closes the listener immediately. Release the primary memory
reservation before waiting and recheck headroom and the programme window on wake.
A low-RAM device can fetch metadata after an explicit choice when memory allows.
It skips focus-only preparation and speculative video on this path. Cache admission
counts pending camera bytes and slots before opening distant work and again before
storing optional copies. Programme demand keeps priority. Use the byte range or
bitrate estimate when available, otherwise reserve the bounded read limit.
No post-change device times are available yet.

**TV and startup checks.** The picker focus test opens the actual two-column dialog,
checks Close during loading, sends Right twice, then uses Left from Apply to return
to the camera. It also removes that camera and reloads the grid to check focus recovery
without an implicit selection change.
The diagnostics controls test opens and closes the resource section at 800 × 600 dp.
A system that rejects thermal listener registration now samples the available thermal
service on a worker while tiles are active. Stop the fallback job during teardown.
A missing reading cannot prove that a hardware run stayed cool.

### Build 59 audit and corrections under verification

The phone export has 32,968 lines across two rotated logs. Its A4-01 report identifies source
`38e4faf96bc87a8b3dfa9e7abf5cd070da30c112`, run 1126187749, replay 1000010453.
The separate Imola playback in the same logs used 1000003917. Never carry the HEVC
benchmark verdict over to the AVC replay. No physical case was credited in the report.

| Milestone | Evidence that can be accepted for this capture | Outstanding proof |
|---|---|---|
| 01 | All 20 edited layouts reached submission on one decoder. All ten removals took 18.6–41.2 ms. No audio underrun callback was recorded in those windows. | One cold or partial expansion missed the revised limit. Two ordinary feedback receipts and both installed feedback receipts exceeded 100 ms. Two rapid edits were superseded. An installed return to one exceeded 2.5 s. No fully prepared picker selection was proved before Apply. |
| 02 | All 17 stale buffers matched AVC surface generations within 20 ms of reassignment. | Review 15 late release callbacks, 21 callback gaps and 25 display gaps against the playback generation. The 5,800 nonblocking dequeue observations do not establish 5,800 frozen frames. Confirm the old host stops receiving new work. |
| 03 | 298 source hits. Six of seven rewind reads reused 23,408,133 bytes. All 338 provider requests closed, including 20 interrupted and five cancelled. | One rewind network read. Check expiry, overlap and useful consumption on the new code. The 64 MiB ceiling remains in force. Provider requests and cache lookups have different denominators. |
| 04 | Four programme clock checks accepted a 38 ms start offset. All four attempts admitted the full input budget. | All four failed during MPEG-TS packet or picture validation before ownership transfer. No submitted AVC row. A camera count of four with four active decoder callbacks was compatibility playback. |
| 05 | 2,776 recorded ownership observations, zero discarded, zero reported findings. Fourteen of 23 operation IDs sampled, 13 with native consumption and one platform operation. | No sample for selection cancel or restore, session reserve or claim, origin admission or any of the four AVC operations. Check 977 warm and 542 memory scheduling skips due to missing clocks. |
| 06 | 472 of 1,618 sampled UI frames missed their deadline. The earlier capture had 285 of 1,615. | Repeat matched overlay and accessibility workloads. Check phone and D-pad focus order, render costs and frame pacing. These are different captures, so this comparison cannot establish causation. |
| 07 | The mixed session revealed stalls, including during AVC startup. | Steady one, four and eight camera measurements, retained memory over 100 cycles, battery, matched phone and TV endurance and race-length tests remain separate requirements. |
| 08 | The automated run finished, with 19/20 inside revised motion submission limits. | The aggregate checklist is MISSED. All 128 physical inventory cases are UNKNOWN. Device submission, actual display, sound and input latency are different measurements. |

#### Build 59 graphics lifecycle cross-check

Run `python3 scripts/analyze_pitwall_queue_ownership.py Benchmark.zip` on the original export, or pass its plain logs in capture order. The ZIP stores the newer log first. Analyzing either half alone breaks owner lifetimes at the rotation. Both input methods give the same results when processed in order.

| Queue | Nonblocking refusals | Detach warnings | Cancel errors |
|---|---:|---:|---:|
| SurfaceTexture | 5,484 | 602 | 0 |
| SurfaceView | 271 | 174 | 0 |
| MediaCodec.release | 45 | 912 | 40 |
| Total | 5,800 | 1,688 | 40 |

The earlier queue parser missed the 271 SurfaceView events because their names contain nested brackets. Across 19 queues there were zero recorded refusals with a nonzero wait configuration. Actual stall time is unmeasured. All three app graphics owner creates matched releases with no duplicate creates, orphan changes or live owners at capture end. All 27 sampled codec windows recorded zero backward PTS. These findings apply only to the recorded owners and windows. They cannot establish individual slot ownership or explain the 40 cancel errors. Keep the platform release and display-gap checks open.

**Changes to verify against the sixteen findings**

1. Validate video PES headers across packet boundaries, including continuity wrap and exact retransmission. Reject changed duplicates, incomplete bounded packets and ambiguous final payloads.
2. Identify the failing transport check, camera, segment and duration. Keep paths, signed URLs, payloads and credentials out of the report. The old aggregate failure cannot identify the failing condition.
3. Preserve eligible playing secondary feeds on a compatibility removal while retrying admission. Recheck each role before taking ownership. Keep the zero-old-decoder fence before a single AVC decoder can start.
4. Derive diagnostics from the AVC attempt or the final fallback. Compare the encoded original and repacketized access units. For production, require moving output for Imola International plus onboards through add, removal, seek and teardown, with a single confirmed decoder.
5. Start a bounded clear incoming video transfer when its own prerequisites finish and metadata workers become idle. Protect programme reads. Join through the existing exact flight or revalidate a scoped cache entry. Discard incompatible inputs.
6. Test the earlier partially cached boundary when all missing cameras fit one wave and adequate measured reserve remains. Keep the live deadline and independent frame proofs. Step index 14 took 5,709 ms against 4,500 ms. It spent 4,027 ms before arming and 1,683 ms afterward, rounded separately. The four slowest incoming lanes could not have been assumed ready at the earlier boundary.
7. Preserve installed reuse for matching source identities. Hide and reveal took 39.9 and 82.7 ms, but feedback took 123.3 and 143.9 ms. A new camera still requires validated bytes and a safe cut.
8. Report early transfers, stores and consumption separately. Four picker promotions and two later fragment uses do not prove readiness at Apply. Do not extend the benchmark dwell to count late arrivals.
9. Allow the retirement dispatch to skip undo grace when the measured read runway threatens the next cut. Verify actual retirement independently of immediate visible removal.
10. Group controls and overlays for accessibility traversal without hiding actions. Check every remote destination and TalkBack label.
11. Retain compatible video owners through rechecks. Reconcile surface changes with stale callbacks instead of treating a timestamp match as proof of safety.
12. Refresh optional scheduling from observed Media3 transitions and the verified camera clock. Keep cache retirement off event callbacks. Measure CPU and memory with the same workload and playback rate.
13. Reuse the output bounds for an unchanged scene while respecting capture, arrangement and PiP changes. Compare map-only, tower-only and combined redraw cost with overlays disabled.
14. Compare declared operation IDs with recorded runtime receipts in the timing analyzer. Separate uncalled, skipped, accepted and consumed work. Do not change scalar Kotlin ownership or add equivalent JNI calls.
15. Exercise the original and split-header AVC inputs, earlier-boundary and undo decisions, receipt validation and rotating-log deduplication. Run the candidate phone and TV fixture jobs separately from signing.
16. Keep the physical evidence inventory open until matched recordings and sustained runs are bound to the candidate. The generated fixtures cannot substitute for the provider stream or physical measurements.

#### Follow-up verification of the build 59 findings

* **Legacy video.** Check the terminal video packet after the optional clock, splice, private data and extension fields. A field length alone cannot prove a complete picture. A flags-only padding field must be empty. Keep rejecting truncated fields, non-stuffing bytes and ambiguous ends. The old log cannot distinguish this case from the other packet and sample checks.
* **Reference clips.** In the phone and TV transport test, compare all 600 decode-order timestamps against FFprobe and check the Rust group plan for two six-second, 50 fps AVC Main Profile clips. International and onboard dimensions are 1920 × 1080 and 960 × 540. The synthetic clips have four slices per picture, B-frame reordering, different PES length modes and a 38 ms offset. The smaller tests separately exercise cross-camera packing and decoding. Only a provider replay can establish compatibility with the actual programme.
* **Miss during handoff.** A clear input can finish between the first lookup and joining its transfer. Check the exact network-scoped entry again before a candidate starts a redundant read. Exclude gaps and protected inputs from early fetch.
* **Useful work.** An early read and its stored copy share a detached receipt. Count the first successful foreground source inspection once across both paths. Direct joins do not increment cache bytes. Report `earlyInputInspectedBytes_CACHE` and `earlyInputInspectedBytes_FLIGHT` separately from fetched and stored bytes. These are source inspections, not proof of readiness at Apply, decoder output or visible frames. A rotated log can start after the associated read.
* **Outstanding hardware evidence.** The two failed rapid edits, four late feedback submissions, one slow expansion, one late retirement and unknown prepared-at-Apply case remain on the checklist. Keep the A4-01 F1 Live and onboard benchmark separate from A4-04 International and onboard playback. Do not promote historical captures to a newer binary.

### Build 56 device audit and follow-up

The export for source `f01f3fd` contains 29,030 lines in two rotated phone logs and a separate A4-01 summary. Keep the observations below scoped to that capture. It predates the source and capture binding now required for standalone exports. There is no matching TV, physical display, power or sustained workload result.

| Milestone | What the capture establishes | Remaining acceptance work |
|---|---|---|
| 01 | Twenty scripted edits reached moving atlas submission with one observed video decoder each. Ten removals took 19–46 ms and one installed reveal took 35 ms. Three measured returns to a single video source took 1.18–1.82 s. No audio underrun delta in the twenty windows. | 11/20 met internal limits. Nine additions or replacements took 1.20–3.79 s with unknown readiness. Two rapid edits were superseded. Feedback missed 100 ms on the last removal and both installed-probe actions. Preserve all attempts, verify physical audio, display continuity and comparable classes. |
| 02 | No observed surface timestamp regressions or client lease violations. All seven stale buffers match AVC generations within 20 ms of surface changes. | Distinguish generation changes from terminal releases. The 19 callbacks after their scheduled presentation time do not establish callbacks after teardown. Recheck ordinary, protected, rotation, background and terminal paths. |
| 03 | 287 source hits in benchmark network counters. All 323 requests closed, including 12 interrupted and three cancelled. Six of seven rewind reads used cache. Observed maximum cache residency was just under 64 MiB. | One of four picker promotions supplied video. Check exact prerequisite consumption, pressure, expiry, network changes and recovery. Post-activation hits cannot establish readiness at Apply. |
| 04 | Imola 2021 declined single-decoder handoff three times for programme clock checks with five, four and four feeds. No single-owner picture was submitted. The log lacks the precise rejected clock field. | Verify original programme audio, correct camera time, one active video decoder and no hidden players on actual legacy starts, edits, seeks and teardown. Retain the compatible fallback on unsafe input. |
| 05 | 2,623 sampled ownership records with zero reported findings. The source inventory is present. | Fourteen native routes have no runtime evidence, including all four AVC operations. Verify the exact signed binary, packaged exports, route coverage and no duplicate work. |
| 06 | The scripted windows reported 285 of 1,615 UI frames over deadline. One manual edit spanned 155 ms between published layouts with five intermediate staged swaps. | Check actual retained picture continuity, map geometry, focus, visual parity and overlay costs on matched devices. |
| 07 | Process PSS peaked at 839 MiB during a mixed workload. A player UI frame reached 741 ms. | Compare steady one, four and eight feed workloads, 100 cycles, sustained heat, energy, memory retirement and race-length playback. A transient peak is insufficient for the steady gates. |
| 08 | All scripted edits attempted, rapid series settled, initial selection restored. | Physical acceptance remains unverified. Require signed identity, handset and TV parity, lifecycle, accessibility, protected and live routes and independent review. |

#### Comparison with the preceding phone export

The two exports have one scripted sequence each. They cannot establish a population p95 or isolate a code change from network conditions and the race position. Compare like actions under the historical score. Only the newer capture supplies the revised screen.

| Observation | Earlier `c311e98` | Build 56 `f01f3fd` |
|---|---:|---:|
| Historical submission score | 14/20 | 14/20 |
| Revised submission score | Unavailable | 11/20 verified, 9 unknown |
| Median across the nine edits requiring a new cut | 1,923 ms | 1,887 ms |
| Three to four feeds | 3,185 ms | 1,259 ms |
| One to four feeds | 631 ms | 2,574 ms |
| Four to eight feeds | 3,788 ms | 3,788 ms |
| Late UI frames inside scripted edits | 385/1,581 | 285/1,615 |
| Legacy single-decoder refusals | 3 missing initialization maps | 3 programme clock checks |

In the cached one-to-two example the player armed the change in 145 ms and took another 1,737 ms to submit moving output. The cached replacement took 168 ms plus 1,717 ms. No upstream video read was timed in either interval before readiness. The four-to-eight change spent 2,006 ms before arming and 1,782 ms afterwards. This includes 941 ms of prerequisite reads and 686 ms of video reads before readiness. Time after arming includes the wait for the chosen media boundary. It cannot all be assigned to decoder execution or the network.

The analyzer reconstructs each revised limit from the activation receipt. The two historical 1.5 s and 2 s comparisons and the other old deadlines are diagnostics. An unknown preparation state can prove a miss above the largest applicable limit, but cannot earn a pass. No timing threshold changed in this follow-up.

The selected boundary was over 500 ms away at arm time for eight of the nine cuts. This is the priority for further switch profiling. A larger cache alone cannot remove that wait. Immediate tile dismissal and eventual source retirement have separate clocks. All three uninterrupted single-source observations were within the current 2,500 ms limit (upper bounds 1,225, 1,669 and 1,827 ms). Another selection superseded two intermediate removals. Neither earns settlement credit.

#### Distinguishing an unavailable cut from a lost handoff

For `A4_ADD_13`, the 1→4 action, the player selected a cut at 1,752,960 ms in the replay with 120 ms of unread video before it. After 2.115 ms of wall time the renderer had reduced that margin to 60 ms, so the queue correctly rejected the handoff. The new selection was 1,754,880 ms. The difference of 1,920 ms is measured in media time. It is not a measured improvement.

The follow-up protects an unchanged unread cut over multiple fast input callbacks. The extra protection below the 300 ms reserve ends after at most 20 ms, with a hard floor of 280 ms. It requires advancing playback and fresh output, respects the original unread margin, and does not apply to the pacing comparison. `guardedBurstRenders` counts extra deferrals. Check these with the same selection's handoff, miss and re-arm timestamps, UI frames, audio and retained motion.

Across 45 distinct historical run IDs, 51 edits supplied comparable intent and arm queue snapshots. In 23 of those the armed cut was later than the first unread candidate. In 19 the renderer had reached or crossed that candidate by arm time. Only one edit supplied the full selected-cut, renderer-miss and re-arm chain above. Earlier unread candidates do not establish safe decoding of an incoming camera.

#### Why Imola used multiple decoders

In the second rotated log, lines 4,752, 5,410 and 7,455 report `DECLINED PROGRAMME_CLOCK`. Each has zero owned decoders, zero submitted frames and generation zero for the shared AVC owner. The playing programme failed the check against the proposed playlist before the Rust sequence processor received video. The old check combined a missing programme date, an unfinished playlist, a different origin and a different duration. No field identifies which comparison failed. Separate track observations found nine nonmatching windows and two incomplete inventories. None of these rows proves hardware incapacity.

For the next authorized replay use the `AVC_PROGRAMME_CLOCK` result, origin and duration deltas alongside the actual owner events. Require sustained, advancing rows for the requested feeds against programme audio with one active video decoder, no hidden secondary playback, correct channel identity and balanced release. A decline, rollback, unsupported source, or a fixture pass cannot prove that outcome. Keep compatibility playback available.

The phased AVC reader now bounds temporary demux workspace by current JVM and OS headroom before opening the first parent. It reserves two complete encoded transfer allowances and declines if either cannot fit. The reader enforces actual byte limits for both overlapping responses, and picture and codec admission still use the full safety checks. Compare `AVC_PHASE_INPUT` with `AVC_PHASE_COST` and the owner decision. This later memory check was never reached in the three Build 56 declines.

#### Verification of the source follow-up

[Emulator run 57](https://github.com/cooldarshak/GrandVisor/actions/runs/50956931546) tested `bae7490`. The API 31 phone and low-memory Android TV profiles passed 43 tests each, including the two-camera staggered transport fixture, temporal AVC decode, HEVC playback, overlays and input. The workflow used generated media and no signing keys. It did not exercise customer accounts, device hardware throughput or the release APK.

The desktop JNI check exercises the Rust timing planner for two through eight feeds, with 100 rows per case, staggered source timestamps and a rejection just below the required memory budget. The host media checks covered 1,200 AVC pictures and compared both versions of the HEVC cut index against 144 decoded reference pictures per lane. These verify specific transformations. The paired sustained tests and the signed device matrix remain open.

#### Source follow-up by work item

1. Resolve the programme clock against the playing Media3 HLS snapshot. Report which check failed before decoder transfer.
2. Use explicit UTC origins across different variant timelines. Revalidate the playing clock immediately before handoff. Never guess offsets from a season or label.
3. Search successive staggered transport boundaries for usable lead and verify a successor. Split long parents into bounded independent groups and reuse loaded parents when the clock advances.
4. Keep incumbent playback during preflight. Reject unverified clocks, unsupported capacity and unaffordable inputs before taking decoder ownership.
5. Record the first missing master, variant playlist, initialization or video per incoming camera at activation. Keep incomplete or unprovable evidence unverified.
6. Track retained-source identity and advancing PTS across staged swaps. Measure callback, resume and publication separately. Preserve the published-layout continuity gate.
7. Permit cache-only preparation with multiple incumbents under the same authorization, quality, ordering, budget and playback fences.
8. Allow one bounded advancing render step near a known unread cut with fresh output. Continue normal feeding when the guard fails.
9. Retain every unchanged installed prefix slot in a prepared splice. Keep projection separate from a transition that requires new video.
10. Measure viewer response separately from moving video. The 104, 114 and 109 ms feedback misses remain open until remeasured.
11. Request independent clear-player stops before blocking teardown. Keep protected and composition teardown under their existing owners.
12. Correlate AVC and HEVC surface changes by process, codec generation and time. Avoid synchronous platform analytics on ordinary feed creation. Keep app evidence enabled.
13. Count in-band transport headers once and retain demux, staging, picture, cap and low-memory checks. Export projected costs separately from observed memory.
14. Reuse timing tower speed and gear results until the next sample or expiry. Recompute after a seek or input replacement. Preserve independent map and tower sampling.
15. Bind standalone benchmark ownership evidence to consistent source, APK, manifest and capture IDs. Reject mixed captures. Older files cannot certify an APK.
16. Exercise two original transport clocks, four six-second parents and 1,200 pictures. Candidate checks require the clock, readiness, retention, speed and scheduling regressions to run.
17. Use the separate cycle, steady, endurance and full-race workloads. The short switching benchmark supplies none of these verdicts.
18. Run phone and TV fixture checks separately from the authorized physical route matrix. No change to the release limits or automatic promotion based on fixture results.

### Camera restore, texture budget and TV review

- Distinguish an authorized undo from a partial shrink that may have retired a lane, even when the picker returns the original list instance. Restore the current feed leases before publishing. If a claim fails, retire the attempt before returning any acquired leases.
- Keep projected AVC pictures on their encoded texture indices until the encoded row changes. A hidden 540p slot cannot temporarily allocate a second 1080p texture for a visible camera. Validate mixed-resolution cycling and GPU memory on devices.
- Name the focused driver and expose the action that the local or receiver route actually performs. Wait for a usable viewport before drawing the edge map during resize.
- Cast records picture framing per encoder format. A valid four-byte AVCC length can look like a three-byte Annex B start code and NAL header. Hold one initial ambiguous picture within a 64 KiB limit and resolve it against the next unambiguous picture. Preserve output order and keep unresolved bytes out of the receiver queue.
- Android may apply a container edit list and expose a shifted fragment origin. Normalize it only after an independent extractor matches every coded relative timestamp, sample size, sync flag and the end of the fragment. Reuse the existing fast paths for coded and zero-based origins.
- Both Android emulator profiles verify the stamped image for each AVC swap. Use the Android guest decoder when available and the platform-selected decoder otherwise. The test verifies fixture images and lifecycle. Actual replay compatibility, visible switch deadlines and hardware resource acceptance require matching device runs.

### AVC preparation, retirement and signed artifact checks

| Milestone | Source change | Evidence to collect |
| --- | --- | --- |
| 01, 03 | A deliberate picker selection can store one exact AVC rendition at a matching programme window. A press can promote in-flight picker metadata. Auto qualifies for video warming only with one eligible rendition, where viewport cannot change the selection. Startup and optional AVC reads use preparation priority. Once active, video needed by the programme has programme priority. Cancel a failed fetch group's other workers and wait for response ownership to return before wiping bytes. | Report bytes stored before Apply, an exact foreground cache hit, decoder readiness and moving picture independently. Confirm the old programme keeps advancing during reads and cancellation. |
| 02 | Keep terminal codec receipts per attempt and read back the generation opened by that attempt. Release generic free native buffers when the final reader returns its atlas, unless the atlas itself still has a reusable permit. | Reconcile callback and buffer accounting against individual generations. Compare native backing before and after retirement. |
| 04 | Resolve common advertised 25 or 50 fps when ladders disagree. Admit bounded right and bottom coded padding for AVC sequence frames. Allow a last onboard to keep the attached clock during the short single-picture projection. If the last onboard is a descriptor, prepare its authorized ordinary timeline with track selection disabled before accepting the change. Release the composed decoder before enabling the survivor's video. | Verify mixed renditions, mid-play quality, crop and audio on phone and TV. A cold descriptor may still need to wait for its timeline. |
| 06 | Make paused local map sampling responsive to player and timing events. Reuse unchanged timing-tower rows between lap and tyre boundaries. | Compare frame work with the same timing session, moving and paused. |
| 05 | Record validated playlist and initialization membership lookups separately from Kotlin payload use. A lookup that cannot resolve its payload fails verification. | Compare actual runtime routes and match lookup and consumption to the same generation and request. |
| 07, 08 | Track the actual Media3 clock owner and its progress per sample. Reconcile declared thermal settings with observed samples. Install the downloaded signed APK on separate Android 12 phone and TV emulator profiles and compare its digest with the signing job. | Device playback, qualification and sustained resource measurements remain separate from the signed-out launch check. |

The AVC instrumentation gate requires individually reported cases. The fixtures move a 1080p rendition between cameras in mixed-resolution groups and compare the output with independent decoded hashes. Map-less AVC fixtures include two consecutive 50 fps transport segments per camera, B-frame reordering and verified timestamps through the last picture. The cancellation case checks producer exit, image output ownership and codec release. Fixture playback earns no provider, hardware-throughput or switching-latency result.

Retire an abandoned AVC lookahead as soon as the consumer no longer owns its window. Interrupt requests that have already started, discard late results exactly once and leave the incumbent lane alone when an optional expansion expires. A transport that ignores interruption keeps ownership of its bytes until its existing deadline.

Fence the AVC decoder's IDR claim against the current selection epoch. A newer edit can discard an unclaimed expansion and reuse the installed surface, including when the viewer returns to the original camera list. A claimed expansion still requires a fresh matching row. Edits that miss that fence use the existing owner recovery path.

Recalculate Auto AVC quality when a window crosses into another offered rendition. Manual quality stays within the requested cap and admitted decoder budget. A viewport change that still resolves to the same rendition can keep its preparation. Quality transitions reuse freshly scoped playlists and recheck the exact programme segment boundaries.

Picker receipts use the Apply handler's monotonic clock. When every incoming AVC proof predates Apply and still describes a fresh, scoped compressed window, verify common sync timestamps, group lengths and staging size. A separate receipt can also identify every retained and incoming compressed body for a fetched parent that still permits a cache-only change. It expires on adoption, scope change or lost freshness. Neither receipt establishes decoder admission, output or a complete GOP proof for the incumbent.

Once an AVC decoder owns playback, picker warming follows its producer's next unsampled segment. The observation carries the exact media interval and matches the decoder, network, playback epoch and visible cameras. Once that producer samples the cut, retire the hint. A direct Media3 replay still picks from its own programme playlist.

The existing Rust AVC packet response carries the validated cadence, frames per lane and next race time in its batch header. Android consumes those values and checks the packet mapping in the same pass that binds buffers to MediaCodec. This removes repeated timing scans without another JNI call. AVC startup also joins equivalent initialization reads within the same authorization, range and network. Programme demand retains independent admission.

Rust now plans each clear AVC fragment from one metadata table, deriving exact cadence, GOP offsets, frame counts and compressed staging sizes together. Android still parses the Media3 playlist, owns extractor and codec lifetime, and checks the resulting admission against the device budget and actual decoder input.

Low-RAM devices can try an AVC base layout when the measured headroom fits the conservative native budget and a compatible hardware decoder is available. They reserve no additional camera slots. A replacement can overlap only when its measured budget fits. An explicit quality change outside the installed envelope starts a new AVC admission.

Measure AVC parent sampling, admission and claim separately from advancing picture evidence. If metadata arrives after the first observation, allow one cache-only recheck at adoption of the same prepared parent. For short fragments with matching GOP schedules, a still-running cache read can stay eligible for a subsequent unread IDR on the installed decoder. The same request and byte reservation carry forward only while the active programme clock, playback speed and a recent mandatory media read leave enough runway. Validate one selected GOP across all lanes using independent cursors and the existing input buffer. An unclaimed miss keeps the incumbent and schedules the normal next parent. Reports distinguish the exact armed and claimed cut from frame presentation. Suffix-only consumption earns no full-fragment cache credit.

Resource runs record per-attempt AVC app-thread CPU for compressed extraction, Rust packing, Kotlin receipt parsing, I420 copying, renderer submission and EGL swap. Hardware decoder and GPU utilization are separate measurements. The phone and TV instrumentation gate also checks A3.1, A4-01 and resource diagnostic controls when playback is unavailable.

The route report now reconciles the AVC codec generation with the Android player inventory. Preparing, overlap, handoff and retiring report as transitions. The active route requires one running AVC generation and no additional video decoder at a sample. A matching pair of endpoints establishes sampled generation continuity only. The signed candidate workflow checks that the phone touch and TV D-pad smoke receipts came from the same APK, revision and workflow attempt. Both open the local token form without submitting credentials.

Native selection reports include installed-source publication, restore permission and delayed quality and commentary authorization. Publication tickets distinguish installations in the same epoch. A permission must match its originating selection or reservation, and a second claim cannot credit a completed effect. The native result authorizes the platform operation. Media3 and Android still apply it.

The AVC renderer uses the same EGL display lifetime as the other local renderers. Recheck the surface and replay epoch after each swap before reporting a frame. Keep hidden texture slots during an installed-camera undo, and decline the grace or a pending reveal under memory pressure. Release excess texture stores when the actual encoded row shrinks. The compressed input reader reuses one buffer view per group, and Rust reuses the NAL list after removing redundant leading headers.

AVC download waves share one group deadline. A cancelled reader can finish after the consumer has exited. In that case the reader keeps responsibility for wiping and accounting for its response, and its reservation still limits optional work. Cache-only work can use the remaining headroom without starting a new optional origin read. The report records worker exit separately from provider close.

Track and edge maps build marshal-sector paths only for active local yellows. Resource samples require the same validated default-network epoch throughout one run. A reconnect on the same transport invalidates the observation instead of silently combining two conditions. Exports carry a process-local generation and no network address.

A default quality change passes through the current playback owner once, then applies to all inheriting feeds together. Explicit per-feed settings keep their own quality. An AVC audio-only alternate cannot display the original programme's captions. Selecting an alternate with captions enabled uses the existing exact-source fallback when text ownership cannot be preserved in the attached player. If captions are enabled after the switch, prepare the same commentary source with verified text while the current audio keeps playing. Keep that audio when the target has no supported text.

Keep protected-scene GL ingress attached to a live handler until terminal destruction finishes, and fence late callbacks by scene ownership. Edge-map labels and marker positions share the same ribbon projection. Android archive ownership summaries require a same-lane queued request before crediting a native grant and flag partial captures.

AVC reuses bounded client vertex arrays across layout changes and keeps temporary row projections only through the synchronous draw. Decoded mappings are pooled by size. Recycling requires the exact frame that borrowed the mapping so a late return cannot re-enqueue a buffer already reused by a newer frame.

Timing authentication failures wait for replacement credentials. Distinguish missing archive data, mapping and parser failures from transient reads. A separately validated map or tower can remain available when the other panel fails. The metadata scheduler's diagnostic model can retire independently of production's live buffer and worker policy.

**Release decision — hold.** Build 40 met 13 of 20 internal edit deadlines. Only two of nine additions or replacements met the target. The four-to-eight transition took 9.569 seconds. Internal submission can precede display. No historical run qualifies changed code.

### Conditional AVC archive handoff

Ordinary local archive playback can now attempt a Rust sequence handoff. The previous Imola capture predates this path. Its codec headers alone cannot establish eligibility.

1. Use the Media3 programme player as the clock. With Single selected, two to eight local cameras, one audible source and an admitted playback speed, look for matching sync intervals and finite, aligned clear HLS playlists. A secondary camera can supply an authorized source descriptor without starting a player. Admit compatible fragmented MP4 or verified MPEG-TS, progressive 8-bit 4:2:0 Baseline, Main or High AVC at a supported cadence, limited-range BT.709 SDR, a stable network and adequate adaptive hardware. Decline inputs when these properties cannot be established.
2. Budget from measured dimensions, cadence, group size, advertised bitrates, actual output size and available memory. Keep at most one additional segment window. Check every lane against its own admitted dimensions. Use the Rust sample sequence and one Android AVC codec to reconstruct independent cameras. Synchronize rows to the programme player and draw through EGL.
3. Keep ordinary playback while preparing the first compressed group. Recheck the programme position, transfer video ownership and wait for previous video decoders to retire before starting the shared decoder. Report parked secondary players separately from descriptors. Require advancing texture updates close to the audio clock and a single running decoder before counting the route as active.
4. Retire on loss of ownership, playback discontinuity or failure. A new surface cannot inherit a previous claim. Camera changes can return through ordinary playback. A compatible quality change uses the next uncommitted segment in the same decoder. Unsupported changes restore ordinary playback.

Review `AVC_OWNER` events in the timing report. Separate OVERLAP, HANDOFF, SINGLE_ACTIVE, DECLINED, ROLLBACK and RETIRED. Submitted rows and late drops measure renderer behavior. Neither proves screen presentation. Camera and resource workloads may use an eligible AVC archive with F1 Live and driver onboards. An ordered removal retaining the programme and at least one other feed projects the surviving cameras immediately and shrinks subsequent reads. Expansions require fresh admission. MOVING_REQUESTED_AVC needs two advancing swaps, visible geometry, progressing texture observations and a single owned running codec. The AVC memory ledger tracks direct frame storage and logical texture payload, excluding driver overhead. Check real streams separately for admission, audio continuity, moving windows, camera changes, seeks, quality changes, retained memory and shutdown. No release claim follows from synthetic media.

### Mid-replay AVC quality changes

A camera owns a stable surface across quality changes. Each lane reads its own authorized master. The initial active media playlist fixes the programme timeline. A switch requires an offered compatible AVC variant, the same video and audio groups and pathway, compatible cadence, supported dimensions and capacity, an aligned finite clear playlist and verified sample geometry. The first accepted device budget sets the operating range, from the largest supported ladder down to the original streams. A phone unable to reserve for an upgrade may still accept the starting selection.

Selection takes a snapshot when reading the next window. A previously committed interval may finish first. Reusing the same camera and quality reuses the playlist within this owner. Every replacement rechecks media timing and format. `AVC_WINDOW` records the selected heights. `AVC_SWAP` records changes to submitted image sizes after EGL accepts a swap. These are separate from compositor confirmation. The report does not count preparation as output.

* `scripts/a4_avc_sequence.py` verifies pixel hashes for two equal 720p lanes changing to 1080p, four mixed lanes and eight small synthetic lanes. Seven hundred pictures matched.
* `scripts/a4_avc_extract.py` also checks 300 samples across twelve fragmented HLS inputs. The Android instrumentation test uses two synthetic masters, a stepped clock and the production optional rendition-change path for three successive mixed, equal and mixed windows. It requires 75 draws with the expected sizes and two distinct camera images on one decoder generation.
* Try up to eight cameras under the measured Android budget. Record abort and fallback when an input, quality increase or device cannot satisfy admission. Physical service playback and sustained thermal performance remain separate gates.

### Overlapping decode with presentation

The Android decoder worker returns every output slot before it waits for row capacity. The EGL worker waits for the audio clock, presents or drops a complete row and only then returns its buffers. A full queue stops decoder work at the smaller of the observed group row count and the byte budget. Both stages use one bounded image pool. A decoder or renderer failure must end the worker before extractors or the surface can be released.

Quality details use the dimensions submitted by the current owner. Ignore a warming view, a retired owner or a late callback belonging to a previous attempt. The size report changes only after a swap. It cannot establish physical presentation or sustained frame rate.

### AVC plane copy measurement

The Android player owns MediaCodec, image lifetime, clock and GL calls. Rust validates and packs encoded camera groups and copies cropped decoder planes into bounded reusable direct I420 buffers. GL consumes those same buffers. Decoder-to-buffer copying and GPU uploads remain. HEVC draws from an external decoder texture instead.

Run `python3 scripts/a4_avc_plane.py` with JDK 17+, Rust and the cached JNI dependency. It checks pixel equality and alternates a Java staging reference and the production JNI plane copy over 50 warmup and 200 measured sets. The four synthetic frames are 1080p, 540p and two 720p with padded rows and interleaved chroma. One host run measured median 2,798 µs and p95 4,433 µs with staging, median 565 µs and p95 1,157 µs with the direct path. Results vary with host load. This isolates a copy operation and excludes decoder throughput, rendering, synchronization and switching. Count no device deadline from these results.

### Where the four-to-eight edit spent time

The recorded edit took 3,906 ms from handler entry to arming and another 5,664 ms to moving-frame submission, rounded separately. Within preparation, prerequisite reads occupied 2,233 ms and video reads occupied 1,098 ms. Their recorded intervals did not overlap. Count the union of intervals within each category so parallel requests do not inflate these numbers. The trace shows metadata concurrency dropping from two to one with 15,236 ms buffered and three competing reads. It does not report the device capacity at that instant.

Foreground metadata can now borrow spare measured capacity while keeping a lane available for playback. The existing video worker limits remain in force. Check the recorded capacity, reserve, competing requests and actual deadlines together on the next run. Do not subtract the theoretical savings from the original measurement.

### Picker wake scheduling

Use the same forecast position to select a queued cut and schedule the next check. A second forecast previously replaced the measured read with the cold-start allowance. The regression case uses a 1,920 ms boundary, 1,000 ms recent read and 350 ms queue lead. It schedules the recheck in 570 ms. With no history, the cold default schedules it in 970 ms. These are timer calculations. Only a subsequent playback trace can show whether the earlier wake saves a switch.

### Build 40 decision audit

The camera scheduler needs to choose a video boundary before the next network request has completed. It can measure completed requests and use them to decide how early to start. It cannot measure a request it skipped. Use these separate results from the same selection and video group.

| Group | Estimated network allowance | Observed fetch | Decision to ready |
| --- | ---: | ---: | ---: |
| 438 | 662 ms | 161 ms | 220.20 ms |
| 440 | 622 ms | 181 ms | 284.19 ms |
| 442 | 793 ms | 438 ms | 595.55 ms |
| 446 | 5,700 ms | No matching completion | Unknown |

Seven of nine decisions have a matching completion. Four fully cached decisions still required preparation. Groups 435 and 446 have no matching receipt. The 1,127 ms fetch belongs to group 447. The 692 ms prior read is an input to a regression test. Replaying it through four serial reads plus the scheduling margin yields 2,868 ms. That calculation earns no switching or readiness credit.

Run `python3 scripts/a401_switch_timing.py report.json` to inspect the pairs. Report actual motion, preparation, fetch and estimates separately. A faster estimate alone cannot pass a gate. Recheck audio, video gaps and retirement during the same edit.

### Runtime inputs and safeguards

- Use the current F1 Live and onboard catalogue. Reuse a matching sequence of manual additions and playback positions from the diagnostic session when available. Invalidate it with playback offers. Fixed stress intervals and operation coverage keep the fallback workload reproducible.
- Use measured recent reads, actual missing lanes and available workers. Cold defaults cover missing observations. Try an earlier queued boundary only when programme reserve and independent cut checks permit it.
- Derive the adaptive allocation from advertised capabilities and stream rates. Preserve Media3's allocation on missing evidence. Keep the API 31 TV compatibility guard, atlas memory ceilings, 64 MiB cache ceiling, protocol fields and benchmark thresholds.
- Run `python3 scripts/a4_literal_audit.py > /tmp/grandvisor-audit.json` for a file inventory and candidate line numbers. This static scan includes fixtures inside native files. It cannot determine the intent of every constant.
- The clear AVC sequence experiment validates progressive Main-profile picture dimensions against the SPS and checks generated groups with a single decoder and mixed resolutions. It does not establish single-decoder playback of a real archived session. Ordinary playback now attempts the conditional handoff described above.

### What still has fixed values

The repository inventory covered 2,002 files including 96 binary assets. Reviewing the 22 remaining ten-digit candidates in the runtime trees found time conversions, an animation duration, HEVC level limits and deterministic test generators. No candidate in that group was a replay identifier. The scan is heuristic and does not prove that no hardcoding remains.

| Category | Current decision |
| --- | --- |
| Account and device | Never substitute a test identity or authorization. Keep the specific Android 12 codec workaround until there is evidence for a reliable capability probe. |
| Catalogue | Use the current year for search examples. Historical venue aliases and the provider's archive and weekend cutoffs (1981 and 2018) remain data assumptions. Review them if the provider changes its catalogue. |
| Timing | Measured transfers take precedence. Cold-start defaults, bounded grace periods, expiry, stress-test cadence and pass thresholds are explicit policy. They are not observed latencies. |
| Memory and decoder limits | Device queries can narrow the envelope. They cannot override maximum allocation, frame-count, codec-level or supported syntax constraints. |
| Non-runtime data | Preserve fixture coordinates, test input sequences, exact CI assertions, application identity and licensing records. |

### Resource and signing checks after 570e390

The 100-cycle run records both selection IDs and checks that playback ownership is stable across each sampled return to one feed. Baseline and every fifth cycle include Media3 allocator use and free pool capacity, pending and failed retirements, application graphics object counts and media bytes by owner. These measures overlap process PSS. Never sum them or add pinned bytes to owned bytes.

Run `python3 scripts/a4_resources.py report.json` on the resource summary. Version 1 cycle evidence requires 100 ordered pairs and 21 memory checkpoints. The report flags new retirement failures, pending final releases, and growth with a positive settled delta and positive median slopes over both the full run and its final half. A flag warrants investigation. A clean trend does not establish a leak-free process. Old exports without the counters can report PSS trends only.

The signing workflow includes both the AVC header and graphics ownership classes in its Gradle filters. The host regression checks the required method inventory against those filters. Signing remains a separate manual workflow.

### Legacy replay selection after a876827

When an ordinary AVC master has two clear HLS alternatives for the same channel, the first HEVC master can be incompatible with the rest of the grid. Recheck the other authorized master when the requested height or common size is unavailable. Preserve the original master for each variant, including audio, captions and cache identity. A usable first choice avoids the second request. The same device, authorization and independent video checks still apply.

Nine historical exports mentioned content 1000003917. Across these files, International (1025) reported AVC Main level 4.2 at 1920 × 1080 and Hamilton (1006) reported AVC Main level 3.2 at 1280 × 720, both at 50 fps. These are observed formats, not complete ladders. None of the exports contains the newer AVC header screen. They cannot establish that an alternate HEVC offer exists, that two matching AVC streams exist, or that the one-reference experiment applies to either camera.

### Direct replay selection after ae99f4f

A direct replay can now warm a second explicitly selected camera before Apply. Previously this required an installed archive graph. The first camera must have stored a fragment. The second shares its serial worker, memory reservation, authorization scope and original 2.5 s budget. It requires 1× playback, at least 12 s of buffered video, no programme reads and at least 500 ms remaining. No selection means the worker exits immediately.

Check the exact programme window at admission and again after reading prerequisites. Reject a changed clock, resolution, playback owner, selection or authorization. Keep the foreground free to proceed without waiting for the second camera. A stored fragment does not prove reuse or an installed image. Measure foreground fragment consumption and first moving submission separately.

### Boundary review after bf503c4

In candidate 33, the first unread start recorded at input was already 670–2,444 ms away for all nine queued changes. The actual switch used this start six times. For traces 21, 31 and 32 the renderer had reached that start by arm time and the player selected a start 1,920 ms later. These timestamps describe the incumbent queue. They cannot establish that the other cameras could decode at an earlier start.

The timing report now keeps signed offsets. On these nine changes, the median planned wait from arm was 1,725 ms. Codec callbacks preceded the estimated switch by 39.5–54.1 ms. Matched moving submissions followed the callback by 23.1–43.8 ms. The screen presentation time remains unknown.

An unclaimed retry now checks the same pinned, queued internal picture as the first arm. At 1× it can use a start more than 225 ms ahead with over 60 ms of renderer clearance only while the exact replacement index is held. A missing read position restores the normal margin. The retry never changes the original deadline, reads another fragment or creates a decoder. No retry savings are attributed to candidate 33. No timing limit has changed.

### Follow-up to 30d3347 · source changes awaiting device measurements

* A4-01/03. A deliberate camera press on a clear single replay may warm metadata at six wall seconds of buffer. Video needs 8.5 seconds with no programme read, 12 seconds with one, and defers with two or more. At 1.5× these require 9, 12.75 and 18 media seconds respectively. Passive focus keeps the conservative policy. An exact programme clock and authorization are still required for video. Measure overlap, underruns and visible first frames separately.
* A4-02. Invalidate queued frame messages on listener replacement even when the codec survives. Recheck old-generation and replaced-listener counts during seeks and teardown.
* A4-04. For AVC, inspect a bounded SPS and PPS pair from the authorized Media3 format instead of reporting zero HEVC parameters. Report negative constraints such as reference count, frame ordering and display size. Protected formats skip inspection. Even a header match leaves sample behavior, authorization and decoder throughput unverified. No AVC playback route changes.
* A4-05. Report missing native routes separately from rejected evidence. Pair selection receipts within the same session, owner, generation and ticket. Count only completed control effects. A successful host run cannot certify runtime coverage.
* A4-06. Sparse retained HUD changes can skip the largest unchanged interval of at least 4 KiB with at most two uploads. Compare GPU time and pixels on hardware before promoting the renderer.
* A4-08. Both Android emulator matrix jobs must succeed before the candidate signing job runs. The live phone, TV, endurance and independent review requirements remain separate.

The timing audit now recalculates credit from unique trace IDs, matched moving frames and elapsed times with missing steps kept in the denominator. Candidate 33 still scores 13/20 (65%). Four of eight additions exceeded 500 ms before arming. Four more and the replacement crossed it after arming. This is submission timing only.

### Source review after candidate 38

No new phone result is implied by this table. The 20 edits from candidate 33 include ten removals and one installed re-add inside 100 ms. None of the eight additions or the replacement reached 500 ms. At activation, eight of those nine had no picker video and one had only part of the selection installed. The cold targets still apply to cold actions. Recalculate with `python3 scripts/a401_switch_timing.py Benchmark.zip`. A later hit cannot change the original readiness class.

| Area | Implementation | Evidence still required |
|---|---|---|
| 01 | A single direct replay with 12 s of buffer can prepare one selected segment from the current finite Media3 playlist. Verify programme date, window, speed, protection, init and exact incoming group. The existing 2.5 s speculative budget applies. Apply never waits for that budget. Recheck the exact pinned storage, group, internal IDR and incumbent queue when arming. | Test direct and installed paths separately. If the next safe frame is late, count the miss. No latency exemption for keyframe spacing. |
| 02 | Reject ambiguous matches across codec and surface timestamp domains. Keep distinct PTS usable when the release timestamp alone repeats. | Correlate callbacks with device buffer ownership, audio and actual presentation across lifecycle changes. |
| 03 | Reject expired metadata after copying, including admission of replacement bodies. Wipe rejected private copies. | Verify fresh provider reuse, joins and demand protection under real network load. |
| 04 | On a confirmed AVC-only master, consider at most two additional unlicensed HTTPS masters supplied for the same ordinary HLS channel. Carry the actual selected master into metadata reuse. Reject trick-play tracks. Preserve ordinary compatibility if no safe composition is available. | Imola still requires a compatible offer and simultaneous decoder counts. Independent AVC-only feeds keep compatibility mode. |
| 05 | Compare Android source declarations with compiled DEX and four ABI export tables. Retire the unused full-packet JNI copy. Count warm policy decisions, published native compositions, retained HUD submissions and Media3 frame callbacks separately. | Reconcile runtime receipts by operation and generation. Instrumentation and host probes can lack compiled application callers. |
| 06 | Reuse unchanged lap and tyre rows with accepted batch order as well as retained native order. | Verify visual parity and CPU for each renderer with matched inputs. |
| 07 | Compare paired steady, endurance and race reports. Keep battery energy per frame and minute consistent. Report time to severe only when observed. | Collect matched phone and TV runs and 100-cycle retirement data. A single sustained comparison has no confidence interval. |
| 08 | The candidate job checks decoded indexed fragments, JNI, host Rust policy and additional regressions. `python3 scripts/plan_a31_parity.py --a4` enumerates device, route and shipped theme combinations. | Receipts track route coverage. Physical approval and independent review remain separate. |

Use `python3 scripts/a4_dex_calls.py --dexdump "$ANDROID_HOME/build-tools/36.0.0/dexdump" candidate.apk` for a debug candidate. The Android transport regression exercises `NativePlanRHttp.open` and the host session probe exercises `nativeRecoveryAdmission`. The production paths use role-aware transport and ranked admission. Neither test adapter contributes to production consumption.

### Implementation review after candidate 36

* **01–03.** Startup and final selection now share the incumbent queue observations. Publish parent and internal times together. A seek or release invalidates the snapshot so an older refresh cannot republish it. Save unsampled backwards timestamps against the outgoing codec generation. Recheck cached byte expiry after the private copy and before counting a hit.
* **04.** Keep independent AVC streams on the compatibility path. The offline encode below cannot establish a simultaneous single-decoder solution on the device.
* **05–06.** The in-app ownership report rejects contradictory native terminal outcomes and unused non-stale selection decisions. It reports outstanding starts and reference reasons. HUD wakeups reuse callback storage, including when a renderer registers for another wakeup during delivery.
* **07.** Derive steady order from the event. Seek five seconds before a common measurement position and wait for the playback clock. Use a separate section for each repeat where duration permits. Reject drift beyond 500 ms. Report temperature rise, first severe sample, drop counters and median pairwise PSS slope per cycle. Missing thermal and energy data remain unknown.
* **08.** The candidate workflow runs isolated Android 12 phone and Android TV jobs. Each builds fresh JNI and debug APKs without release keys or account credentials. The scope covers timeline reuse, reducer and scheduler decisions, retained drawing and interactive panel checks. These are fixture tests. They cannot verify subscription access, streaming, protected output or device performance. Only the separate signing job publishes an artifact.

For an identical-APK repeat use `python3 scripts/a4_resources.py A.json B.json --experiment repeat`. For the same APK with overlays off then enabled use `--experiment overlays`. Keep the raw inputs and compare the settings and actual playback positions.

### Implementation review after candidate 35

| A4 | Change and verification | Remaining limit |
|---|---|---|
| 01 | Index completed parent starts separately from internal IDRs. Exclude the first entry, which has no retained prefix. At 1× only, allow a 225–350 ms switch window (lower bound exclusive) with a matching pinned lease, unchanged production epoch, verified closed parent and more than 60 ms of unread headroom. Recheck at arm. Keep Media3’s final read-index check. A single IDR never becomes a synthetic internal cut. | A replacement that has no independently decodable picture in time still misses its target. No change to the latency or continuity gates. |
| 02 | Capture graphics owners and failure count before stop. Check both at each confirmation and on return. A pending release or new retirement failure prevents a clean verdict. | App-owned handles cannot establish what the display driver released. |
| 03 | Charge lock wait and copy time to the original fragment lifetime. Reject expired admissions, wipe late copies and preserve cache counters in exported switch rows. | No increase to the 64 MiB ceiling. A metadata receipt alone earns no prepared video credit. |
| 04 | Compare sequential pictures against an offline side-by-side AVC encode. Check every frame and each tile plane. | The positive control uses two input decodes and an encode. It is ineligible for the one-decoder goal. Keep the compatible fallback. |
| 05 | Reconcile per-session, owner, playback generation, route and operation. Flag conflicting terminal decisions and unused accepted selections. Preserve explicit stale results separately. | A route without receipts remains unproven. The scalar sizing path remains Kotlin. |
| 06 | Inline the moving label coordinates, cache each fixed diagonal length and use one geometry calculation for the draw path and diagnostic rectangles. | No new rendering backend enabled. CPU and visual effects need a matched comparison. |
| 07 | Compare steady reports by forward and reverse position. Reject changed channels, order, rendition, settings, starting thermal state or replay offsets over one second. Report candidate minus control, including power only when supported on both sides. | The build fingerprint identifies a device configuration. It cannot prove the same physical unit. Check the unit and external conditions separately. |
| 08 | Require the new regression methods by name and check 16 KiB APK alignment alongside the existing certificate and ABI checks. | Signing and ZIP alignment alone cannot qualify hardware playback or ELF compatibility. |

For matched steady runs use `python3 scripts/a4_resources.py CONTROL.json CANDIDATE.json`. The six positions remain separate. Compare three paired differences at each position. The report does not promote a release.

### Engineering checkpoint after build 34

| Area | Candidate code | Evidence still needed |
|---|---|---|
| 01 Camera changes | Start authorized metadata on the first eligible press even before an archive graph exists. Direct playback needs a clear, playing single replay and 12 seconds of reserve. Never guess a video window or launch a preview decoder. Bind an eligible installed scene before the next edit when Compose has not caught up. | Independent device timing by route, speed and readiness. Installed reveal and adding a source with a future keyframe have different costs. The latter can exceed 500 ms even when cached. |
| 02 Lifetime and clocks | Count materialized players independently of source records. Require two consecutive zero observations at least 75 ms apart in one generation. Track backward matched PTS separately from callbacks matched out of order. Split queue observations by process and producer/consumer. | Attribute vendor slot warnings and callbacks to an actual codec lifetime. A zero sample or an unobserved release cannot clear an unexplained warning. |
| 03 Cache and network | Record metadata copy-out, fragment stores, copy-out, ownership transfers and foreground reads per edit and window. Keep the 64 MiB ceiling and existing authorization, expiry, memory, audio and network checks. | Separate foreground bytes from rendered bytes and avoided HTTP. Multiple reads can consume the same entry. Test real changed offers, provider availability and network interruption. |
| 04 AVC archives | Identify independent AVC compatibility and live player counts in ordinary observations. Run the synthetic two-source decode control below. Preserve Media3 compatibility for independent AVC. | No verified provider-composed AVC input or hardware-compatible combined bitstream. Multi-camera AVC still uses multiple decoders. No parity claim. |
| 05 Ownership | Keep scalar card sizing in Kotlin. Removed the equivalent host JNI probe. Check the asset, required exports and absence of that scalar bridge on all four ABIs in the signed workflow. Capture operation and control receipts for the ordinary picker. Skip cancellation after a consumed request while leaving stale tokens with a pending successor to reducer arbitration. | Audit exact APK receipts on each eligible route. Exported symbols alone establish availability. Fallback coverage and promotion of remaining native decisions require parity evidence. The NDK player stays on hold. |
| 06 Rendering | Share the visible onboard count between clock and badge decisions, exclude PiP radio demand, cache immutable race classification. Retain the existing renderer switches. | Measure CPU, frame pacing, GPU cost, pixels and input under matched conditions before promoting renderer experiments. |
| 07 Resources | Add screen, steady, 100-cycle, 30-minute and race-length runs at 1× or 1.5×. Export hardware, heap, power and playback samples. Thermal pauses save a partial report. Resume only with the same owner and restart a broken time window. | Matched physical power, memory trend, thermal, drop, motion and control comparisons. Device discharge includes other processes. A race run measures remaining replay time from near the start, excluding final five seconds. |
| 08 Evidence | Read back JSON before publication, verify signing identity and ABI inventory in the candidate workflow, and check cohort sizes and missing observations offline. | Authenticated phone and TV, protected/live playback, external routes, foldable, accessibility, interruption and independent review remain separate gates. No general release promotion. |

### Resource test protocol

Open **Layout → Diagnostics → A4 resource tests** with diagnostic logging on, F1 Live alone and local single-decoder playback. Select a recorded session with enough onboards and remaining time. Run the short screen before longer tests. The ordinary switching benchmark remains separate. These modes use real data and never select International, Map or Data as camera inputs.

* Screen samples one, four and eight feeds for 12 seconds each. Steady uses three repetitions of a seeded order and its reverse, 60 seconds each. Keep boost, speed, brightness, power, starting heat and refresh matched. Measure both overlays off separately from both on.
* Cycles uses the actual picker and waits for motion and single-source retirement. It records an initial baseline and 100 add/remove pairs, with PSS every fifth cycle. Check growth and surviving owners separately.
* Endurance uses four feeds for 30 minutes. Race length must start in the first minute. When temperature adjustments are enabled, a severe reading at a measurement checkpoint pauses the run for up to three minutes. A critical reading, changed owner, cancellation, insufficient time or invalid route leaves a partial result. Cooling is excluded from measured windows. Interrupted reports cannot qualify a run after process death.
* Reports are in `Download/Pitwall/Benchmark/PlanR`. The resource checker reports descriptive 95% t intervals across three repeats per position. Repeated windows in a single session can be correlated. These intervals do not demonstrate a causal benefit. Unknown energy stays unknown.

```sh
python3 scripts/a4_resources.py path/to/pitwall-plan-r-RUN-a4-resources.json
python3 scripts/a401_switch_timing.py path/to/Benchmark.zip
python3 scripts/analyze_pitwall_queue_ownership.py path/to/pitwall.log
python3 scripts/plan_a31_authority.py --apk path/to/candidate.apk --logs path/to/Benchmark.zip
python3 scripts/a4_avc_feasibility.py
```

The build 33 ZIP contains more than one log. The ownership reader found 55 accepted native selection begins and 55 accepts, each with 55 consumed receipts. It also found 55 accepted cancellation commands with zero consumed cancellations. The job completion hook used to dispatch cancellation even when the accepted request had no remaining payload. The new cleanup test covers accept, cancellation, repeated cleanup and stale completion while another selection is pending. The counts are observations from the archive. They do not establish a new build's runtime ownership or identify every call as redundant.

The AVC fixture uses FFmpeg and synthetic images. Decoding concatenated inputs produced the same two ordered sets of 25 frame hashes. This rejects naive concatenation as a way to show simultaneous cameras. It leaves other AVC designs unproven.

**Original planning baseline.** The earlier repository used source snapshot 2345581d, application c8fff26f, signed test workflow #1226 (1.0.2452) and phone build #1225 (1.0.2450). Those workflow numbers belong to the historical repository.

**First outcome.** When a viewer removes a camera, the remaining moving pictures fill the chosen layout immediately. Adding a camera acknowledges the input immediately and shows the correct moving feed at the earliest safe opportunity. The race, commentary and captions keep going. F1 TV is the experience reference. Its implementation and exact latency are unknown.

### Verification changes after 7d3e86c

The A4-01 analyzer reports whether each verified action crossed 500 ms before or after the player armed the transition. In the candidate 33 archive, four additions were already late when armed. Four additions and one replacement crossed 500 ms afterwards. This separates two places to investigate. It does not assign all post-arm time to the decoder, treat pre-arm work as provider latency, or change the applicable cold deadlines.

The resource audit requires a stable host generation throughout each window, checks player and audio ownership and excludes active radio, Cast, external display and unfinished selection. It checks the recorded verdict against measured CPU and peak PSS. A cycle may change generation between completed edits.

### Build 39 follow-up

The 20 scripted edits on replay 1000010453 yielded 13 submissions within budget.
Five of nine queued edits advanced past the initial unread candidate. A queued
candidate alone gives no guarantee the incoming camera was ready. All nine
initial candidates lay more than 500 ms ahead. A buffer hit cannot manufacture
an independent video frame. Keep the original deadlines.

* **Playback.** During eligible 1× clear edits with at least six seconds buffered,
  limit optional video read-ahead for at most 1.2 seconds per request, only near
  a known queued cut or parent. Keep the safety margin, recent output check,
  queued video reserve and audio recovery veto. No programme pause or seek.
  A second hide can shorten an existing lease when buffer reserve falls.
  An already absent camera still requires real media and a safe transition.
* **Measurement.** Compare eligible pacing arms by increasing attempt distance.
  In the original export arms 0 and 3 passed every comparison guard and chose
  the same cut. Enabled minus disabled was −5.23 ms to moving submission and
  +6.90 ms for the longest observed EGL gap. One matched observation cannot
  establish a scheduling win. Benchmark arms override automatic cut protection.
* **Resources.** The original owner flag described Rust selection authority.
  Record transition activity separately. The legacy 100-cycle run remains under
  review. Its settled PSS delta was +16,705 KiB. Archive cache and clear-source
  bytes trended upward, with no retirement flags. These counts overlap and
  cannot establish a leak. Keep the same cache budget. Require a plateau and
  post-release evidence before closing memory or thermal work.
* **Rendering.** Typed split-row drawing keys replace boxed field lists.
  Validate frame deadlines and allocations on phone and TV. The earlier
  365 missed deadlines among 1,818 sampled frames are the baseline.

## A4-01 · Release criteria for adding and removing feeds first

Ship the first focused change against real picker, per-tile, map and TV actions before broad renderer or migration changes. Use one Media3 playback owner, video decoder and output surface on eligible routes. No hidden player, parallel preview decoder, frozen image counted as playback, forced quality reduction or clearing the incumbent to make a number smaller.

**Release targets.** Measure from the final deliberate activation (tap release, remote OK or Apply in multi-select) to the first correct result on screen. Also report the full touch-down-to-result time and time spent choosing. Apply the latency limits at p95 per device, direction, route, speed and readiness class. The revised targets apply to A4-01, and stricter requirements owned by other milestones still apply.

| User outcome | Goal | Required evidence |
|---|---:|---|
| Press response and accepted/rejected action feedback | ≤100 ms each from its corresponding event | Visible state change on the correct control, accessible focus and reason for refusal |
| Remove any tile, including programme or host, or reveal a still-authorized retained tile | ≤100 ms to updated layout | First correct displayed layout, surviving feeds advance, no stale hit targets |
| Fully prepared add or replacement, including a prepared multi-add | ≤500 ms | Verified media and a safe cut available within the 500 ms window at activation. All requested cameras visibly advance at the correct race time. |
| Cached single add or replacement that still needs a cut | ≤2.5 s | All required media and metadata are local at activation. Time includes selecting, waiting for and presenting the cut. |
| Cold or partly prepared single add or replacement | ≤3.5 s | End-to-end moving pictures with the time spent on provider and network reads included. Stretch goal remains ≤1.5 s on routes with sufficiently frequent safe cuts. |
| Bulk add or replacement that needs a cut, ending at up to four feeds (including 1→4) | ≤3.5 s | At least two incoming cameras need the transition. All requested cameras advance on screen. Stretch goal is ≤2 s. |
| Bulk add or replacement that needs a cut, ending at five to eight feeds (including 1→8 and 4→8) | ≤4.5 s | At least two incoming cameras need the transition. All requested cameras advance on screen. Stretch goal is ≤2.5 s. |
| Return to actual single-source operation | ≤2.5 s | Measure from the removal to confirmed single-source playback and retirement of removed sources, including any dispatch grace. The visible removal has its own 100 ms target. Stretch goal is ≤650 ms when an earlier safe cut is available. |
| Eligible seek | <800 ms | Advancing video at the requested position with programme audio and sync verified. |
| Continuity | No visible freeze, black frame, wrong feed, spinner over playing content or audible break | Fail unexplained video intervals over 100 ms or audio gaps over 20 ms, verify captions and sync |

Classify each action from the state at activation. Record which authorized camera inputs were installed, pinned with a verified cut, local but awaiting a cut, or still missing prerequisites. Record bulk size from the incoming cameras that need the transition. A cache hit or cut verified after activation keeps the original readiness class. Report p50, p95, worst, fraction prepared, completed, failed, interrupted, rejected, superseded and unverified counts for each class and across all actions. Every attempt stays in the outcome denominator. Under 20 independent observations per class gives exploratory p95 only. Continuity and single-decoder ownership are required on every qualified action. Physical picture and sound evidence are required for release qualification. Use automated repeats on controlled fixtures and verify real picker, tile, map and TV remote actions. Compare with F1 TV only under matched device, replay, network, speed and action with external observation.

**Basis for the revised targets.** At 1×, equally likely tap positions and verified safe cuts 1.92 s apart give a modeled p95 wait of 1.824 s to the next cut. With 350 ms of decoder lead, the modeled wait is 2.174 s before additional preparation or display work. Build #49 logged cached single changes at 1.79–1.92 s, a cold single add at 3.05 s and an eight-feed add at 3.79 s. A manual addition to six feeds reached moving submission in 4.39 s. These internal timings inform the initial targets. Qualification still requires physical measurements in each class. Build #49 verified one video decoder during the 20 scripted changes and recorded zero audio underruns in those windows. Keep A4-01 open until the release criteria are met.

For every late switch, report the source's first common independent picture, when the inputs were ready, the earliest cut the player could have used with the required decoder lead, and the cut it took. Attribute any additional wait to preparation, network delivery, app read-ahead, or presentation when the trace supports it. Report unknown timing explicitly. A longer source cadence explains an unmet target and remains visible in the end-to-end results. Under controlled inputs, verify that the scheduler takes the earliest safe cut available when the input and lead requirements are met. Earlier reports and the in-app diagnostic's existing screening scores retain their original limits and remain comparable as historical evidence.

### A4-01 implementation and S22 Ultra regression · open

#### Engineering follow-up to build 49

Build 49 remains the device baseline. Its recorded HEVC layout work used one video decoder and had no audio-underrun callbacks during the 20 scripted edits. This follow-up changes the causes of late edits and the evidence used to score them. It needs a fresh device result for presentation, latency and continuity.

| Audit item | Engineering follow-up | Evidence still required |
|---|---|---|
| HEVC continuity and cut selection | Retain the single-decoder handoff. Observe the earliest unread cut on every codec input dequeue during the permitted pacing window. A short, partly cached preparation may try the nearer cut when the programme has reserve. | Same-replay pacing comparison and physical audio/video during additions, replacement and seek. |
| Picker readiness | Reuse a checked picker parent when a revised cut stays inside it. A compatible installed programme can prepare bulk additions. The fixed-atlas route keeps the same initialization and requires the next unopened parent. The adaptive route requires an unread, indexed cut and exact pinned renditions. Every source needs a fresh scoped entry for the same parent, within the combined memory budget. A failed memory admission clears the published preparation budget. | Device comparison of prepared and cold edits, including automatic quality, multiple incoming cameras, on-screen motion and proof of unchanged programme continuity. |
| Installed reuse and return to a single source | Reuse an installed projection during a fenced retirement so another silent camera can disappear immediately. Measure retirement independently of visibility and retain ownership on rollback. | Manual return to one surviving feed and prompt release of hidden sources. |
| Imola and map-less HLS | Add a bounded clear MPEG-TS demux path that feeds the Rust AVC timing and packing path. Resolve matching programme-time windows even when playlist origins differ. The staggered route accepts independently decodable GOPs when their verified display intervals cover each programme row. Check original PTS across segment boundaries, colour signalling, memory and decoder limits before taking ownership. | Real Imola playlist and sample alignment, and two- and four-feed motion and sound with one active player and video decoder. Build 49 logged mismatched sample windows on this replay. |
| Legacy PES warnings | All 112 prefixes had the shape of PES timestamp bytes. In 109 cases the same loader closed its request within 3 ms. The dedicated reader validates original video packet continuity and the final PES before flushing the last picture. | Attribute the remaining warnings on ordinary playback with packet or extractor evidence. Generic vendor warnings remain separate from verified bad packets and audible or visible disruption. |
| BufferQueue and timestamps | Measure fenced callbacks after codec release separately from vendor slot warnings. Reject same-epoch backward presentation timestamps and detect reordering that would mask a reversal. | App-owned release violations, timed stalls and rollback behaviour on physical devices. |
| Map, timing, CPU and memory | Reuse sampled flag and positional status for both map forms. The tower takes driver and race data directly and keeps its diagnostic draw timestamp outside Compose state. Reuse the AVC texture when a phased row holds the same decoded camera frame. Report upload bytes and reused textures separately from CPU time. | Controlled one-, four- and eight-feed measurements with matching map and tower combinations, and sustained resource and thermal checks against A4-06 and A4-07. |
| Downloads and prefetch | Count cancellation bytes by the role at request open. A sealed, retired optional owner without a promotion identifies expected optional retirement. Count which optional entries reach foreground inspection. | Repeat on the same replay to measure avoided transfers and usefulness through presentation, including archive recovery failures. |
| Kotlin and Rust authority | Keep scalar decisions on their owning side and record which scheduling cases intentionally skip JNI. Pair native origin grants with observed body progress before crediting recovery. Retain authority and packaging audits. | Validate the missing runtime route receipts with their actual eligible inputs, including AVC and transport recovery. |
| Automated acceptance | Score the revised timing criteria beside historical screening scores. Keep missing readiness, incomplete runs, actual failures and motion submissions visible. | Verify physical output and sound on phone and TV, then qualify p95 on sufficient comparable runs. |

A mismatched AVC transport window can defer takeover to the next programme boundary if video is already buffered through the full candidate window and the following window also matches. Ordinary playback owns the video until the new window starts. If the mismatch persists, the transport path declines. Build 49’s logged Imola differences are between independent player-local clocks. They provide no exact per-camera phase on the programme timeline.

Phone and TV emulator run 51 reached Rust packing for the map-less fixture. Both rejected MPEG-TS access units with SEI before the redundant SPS and PPS. The packer now removes only matching in-band parameter copies before the first slice and preserves the SEI. The host check repacks the original transport bytes and compares the complete result with the independently verified MP4 path.

Phone and TV emulator run 53 passed the aligned legacy transport fixture. Each profile checked 100 programme rows and 200 decoded picture hashes across two transport windows on one codec generation. The second window exercises a verified change in per-camera dimensions. [Emulator run 53](https://github.com/cooldarshak/GrandVisor/actions/runs/50873194747)

The independently phased transport route keeps each camera’s original presentation timestamps. It plans composite rows in Rust using frames whose verified display intervals contain the programme frame time. Android registers those rows, advances a single decoder through independently verified groups, and retains only samples required across the next boundary. The renderer follows the existing Media3 programme clock. One bounded worker prepares the next window after the current window’s last GOP is copied to decoder input staging. A short first window can try one later verified boundary while the existing programme keeps playing. Resource admission prices mixed lanes at the fastest supported cadence and allows space for two adjacent windows. A terminal transport segment without a corroborating next IDR returns to ordinary playback.

The phased source fixture uses three independently encoded 50 fps TS windows per camera. It checks an onboard offset of 7 ms, six unique source reads, exact input reuse across a boundary, startup replanning and retirement. The Android decoder case independently checks original picture hashes and the composed programme rows. Real Imola still requires scoped timeline evidence, one-player ownership, advancing pictures, uninterrupted audio and capacity checks at the requested quality.

#### Build 33 · phone run 984523382

Source ca61c6b. Only the 1.0.2538 summary is scored. The archive also contains an earlier 1.0.2536 log. The test measured moving layout submissions, not physical display latency.

| Outcome | Observed |
|---|---|
| Within limits | 13/20, up from 12/20 in the complete build 32 run |
| Removals and installed re-add | 10/10 in 20–50 ms and 1/1 in 41 ms |
| Partial and cached-video cases | 2/6 and 0/3 respectively |
| Eight-camera transitions | 1→8 took 1.851 s, 4→8 took 3.793 s |
| Index lookup deltas for traces 18–37 | 125 hits, 24 misses, zero candidate fallbacks |
| Single-source operation | All three timed returns exceeded 650 ms, two observations unresolved |
| Other checks | Two rapid edits superseded before settling, two late feedback measurements, no completed picker warm-up before Apply |
| Playback | Zero underruns across scored windows. 345 of 1,563 sampled UI frames over deadline. One 1.859 s rebuffer before the scored run. |

The paired pacing probe matched on retry and differed by 66 ms in favour of pacing at the same cut. One observation does not establish a general benefit. Of nine measured cuts, median time from arming to decoder callback was 1.678 s. The cached replacement reached armed state in 142 ms yet needed 1.850 s for motion. Further reducing request latency alone cannot close the gap. Prioritize admission of already authorized, compatible sources into the running picture ahead of Apply while keeping the incumbent advancing. Continue measuring actual retirement independently of visibility.

#### TV follow-up · 20 December

Two three-camera attempts on Android TV selected 1280×720 video carried in 1920×1088 HEVC pictures. The padded 3840×2176 output at 50 fps failed hardware preflight twice. First video on the fallback path took 26.7 s and 23.1 s. Four reported rebuffer intervals totalled 11.328 s. The app window logged 102 frames over 700 ms in 660 samples. The watchdog measured a 34.457 s acknowledgement delay including 19.059 s queued for CPU. Frame metrics describe the app window, not decoded video FPS.

* Local uniform TV replay checks coded dimensions after reading the initialization segments and before preparing the full picture. Try narrower packing and then compatible offered resolutions. Preserve per-camera overrides, Cast and the final measured hardware admission. TV_ATLAS_CHECK reports dimensions and capability. A decoder rejecting every offered packing remains a genuine limit.
* Left at the content edge opens the selected tab. Right returns to content. Down on the transport goes to Feeds, Down continues to Layout and Race data, and Left returns to playback. Menu opens the picker on remotes that forward it.
* Reuse map marker drawing commands and give input time when overlay callbacks run late. Retain normal timing when on schedule. Validate the same session with three moving feeds and the map and tower visible. Check runtime audio, dropped frames and remote response separately from focus traversal and synthetic decoder capability tests.

#### Build 32 findings and candidate changes

Keep the three attempts separate. The first stopped around a paused handoff, the second exhausted the five-feed deadline, and the third missed eight deadlines. The second recorded 15 prerequisite reads covering about 58 seconds with a one-worker starting limit despite roughly 16 seconds of buffered video. The final run removed feeds in 22–40 ms and restored an installed feed in 35 ms. The cached 1→8 took 1,919 ms and 4→8 took 5,706 ms.

| Failure or cost | Change to exercise | Evidence needed for closure |
|---|---|---|
| Paused handoff | Wait briefly for the same healthy player to resume before preflight and commit. Recheck ownership and roll back a paused selection. | No failed edits during uninterrupted playback, no forced resume, no stale selection |
| Serial manifest work | Recheck available workers every 100 ms while a lane can open. Sample buffered time on the player thread and use fresh resident masters first. | Compare CAMERA_METADATA_PLAN with CAMERA_METADATA_RESIZE, time to first byte and actual concurrency |
| Scoped initialization miss | Submit network scope to the native index for scoped entries. Count missing owner, mutation, lookup and payload failures separately. | Wrong network misses without discarding the index. No unaccounted fallback |
| Audio starvation | Prevent edit cleanup from ending underrun recovery early and suppress optional work on both session references. | No underruns, pauses or unexplained presentation gaps |
| Restore cost | Reuse the installed picture and defer standalone player creation for eligible clear tiles. Cache successful format queries per player. | Correct moving source, feedback and visible layout within 100 ms, one decoder |
| Preparation and retirement | Check later safe internal cuts within a local parent, keep five-source quality choices consistent and skip grace near a retirement cut. | Timely verified presentation and actual retirement, separately measured |
| Rewind | Prefer the exact ten-second onboard fragment over other played fragments under demand pressure. Retain the existing 64 MiB ceiling. | Consumption of retained fragments on a real rewind |
| Diagnostic gaps | Match selection starts and finishes within a process and report overlapping stalls, queue warnings and underruns. Allow one further alternating pacing arm within the same time budget. | Matched exposure and transfer mix. No attribution from time overlap alone |

An installed image can change visibility immediately. A cached compressed parent still has to enter the running decoder at a compatible random-access point. In the measured run the callback followed the scheduled cut. At a 1.92-second cadence, even zero transfer time cannot guarantee 500 ms for arbitrary clicks on an uninstalled picture. Do not count preparation, a frozen preview or a scheduled handoff as moving video. Retain the original deadlines. Where a cut is unavailable, earlier authorized installation or a different stream structure is required to guarantee the same latency.

Run `python3 scripts/a401_switch_timing.py Benchmark.zip` on exports. The build 32 archive had 58 paired selection windows and six unmatched starts across all logs. Four underruns, 11 main-thread stalls and 156 dequeue timeouts overlapped paired windows. These are contextual counts, not 156 playback failures. Device acceptance still needs measured continuity, screen response, actual source retirement and paired pacing on the new binary.

#### A4-01 · Replay preparation and camera handoff follow-up

Compare runs `972448397` and `976672966`. Switch 19 went from 1,918 to 17,254 ms. Both requested three masters, three video playlists and two initialization files again. #29 had 8/8 video inputs in memory at forecast. #30 had 5/8 and made ten video reads over two attempts. It had already spent 3,207 ms at forecast. Faster metadata alone cannot close this gap. Switch 12 improved from 2,630 to 47 ms with the sources still installed.

* **Prerequisite reuse.** Three earlier onboards were selected 32–38 seconds before switch 19. The 30-second local limit could expire between edits. Only verified finite replay metadata with missing lifetime gets a 45-second local deadline from response headers. Retain the shorter explicit HTTP cap, server expiry, no-store, authorization and network checks. Never renew on a hit. Expose capacity and expiry losses separately. Historical logs cannot distinguish all original causes.
* **Bounded storage.** The original code passed an immediate eight-camera 1,396-segment return. It did fail the 2 MiB raw body replacement test. Charge only the difference for the same key. Bound the aggregate playlist weight at 16,384 in Kotlin and Rust to fit eight 1,800-segment tracks plus masters. Preserve the 12,000 individual limit, 24 playlists, eight initialization files and 64 MiB maximum video budget. Programme proofs remain separately scoped.
* **Time to arm.** Across 25 matched complete-parent and static-manifest validation events in the supplied export, that interval was 21–97 ms. Adaptive camera edits use a numbered DASH template with exact contiguous repeat runs and a session-local Media3 parse. Preserve all tick boundaries, the presentation offset, segment numbering, initialization and actual decoder proof. Skip the optional warm-up clock round trip for an already prepared moving group. Keep the final handoff checks and strict 60 ms unread margin.
* **Verification.** The regression suite exercises the full-cache refresh, a 38.18-second return, expiry and no-store, the original 1,302-segment set, 1,396 and 1,800 segments, and Media3 index equivalence across a one-tick gap and a short last group. Keep motion, UI feedback, continuity and actual retirement separate. No new phone measurement is implied by these checks.

#### Candidate #30 · playback audit and changes

The supplied export matches `d7acb23`, version 1.0.2532 and the signed APK checksum. Run `976672966` on replay `1000010431` captured all 20 edits. The run ended partial during the restored eight-feed hold. The original report incorrectly named replay `1000010464`. The two exported summaries show the same replay, matched configuration and requested channel IDs on all 20 edits in #29 and #30. Network conditions, cache contents and playback phase still vary.

| Evidence | Finding | Decision |
|---|---|---|
| Manual trace 32 | A claimed cut was due at 2,832,000 ms. Media3 stayed at 2,831,197 ms with playWhenReady false while its buffer grew from 8.48 to 20.00 seconds. The output timeout forced a fallback during DNS failures. The cause of the pause is unknown. | Stop charging the output clock while ready and paused before the cut. Forward Play and Pause to the same armed owner only. Keep checking errors, cancellation and capture identity. Buffering and stalls after the cut still spend the budget. |
| Automatic trace 19 | 17,254 ms to eight cameras. Preparation took 14,839 ms, followed by 2,414 ms to moving layout. Group 259 lost cache IDs 40, 55 and 42 to its own programme admission. It had five resident lanes at forecast, missed its usable cut and retried on 261. An individual header wait reached 3,517 ms. | When fitting the broadcast, evict eligible obsolete or farther inputs before its same-time companions. Keep reservations, protected programme rewind, scope and capacity rules. The available data cannot prove all three bodies would have fit. |
| Automatic traces 1, 3 and 9 | On 1 and 3 only 60 ms separated the next cut from the renderer read position. Trace 9 had cached media and still took 1,902 ms, including 1,639 ms after arm. | Keep the unread guard. Report each switch's preparation, remaining motion time, longest observed header wait and abandoned groups separately. Header waits overlap preparation. |
| Installed probe and trace 12 | Reveal took 83.36 ms and an explicit re-add 46.98 ms. Hide and reveal UI acknowledgements took 122 and 165 ms. Single-source observations on 8, 18 and 20 took 1,111, 5,126 and 1,703 ms. | Keep the installed path. Actual retirement and feedback still miss their separate goals. |
| Restored eight-feed hold | The two-second observation failed and prevented collection of later diagnostics. Three rebuffer episodes totaled 7,907 ms across the entire export. Both recorded seek audio checks recovered. | Preserve the failed action and its original duration. Only continue dependent work after 500 ms of progress on the same owner within eight seconds. A changed owner, error or failed recovery still stops the probe. |
| UI and queue | 904 of 2,976 sampled edit frames missed deadline. 509 queue refusals, 11 late release callbacks, 328 ownership messages outside terminal windows, zero recorded app lease violations and zero surface timestamp regressions. | Keep A4-02 and A4-06 open. A native warning by itself cannot identify the app as producer. |



#### Candidate #29 investigation and follow-up

Source `b1dbcb9`, version 1.0.2530, run `972448397`, replay `1000010431`. The automatic test met all ten removal deadlines and three other motion deadlines. The full audit found **21 missed checks and one unknown** across the run, including checks outside the 20 edits. The three manual additions took about 3,307, 2,396 and 2,046 ms. Build #28 used a different replay. The count improved from 10 to 13 but the comparison cannot isolate a code effect.

**What the fast result means.** With all eight pictures still installed, hiding seven took 44.74 ms and revealing them took 80.65 ms. The reveal's UI feedback took 174.56 ms and hide feedback was unverified. After retirement the return to eight took about 1,918 ms. A separate re-add with all measured video reads cached took about 2,630 ms. A cache hit supplies compressed media. Only an installed, properly synchronized picture can be exposed by changing the visible layout alone.

| # | Change | Evidence to check on the next run |
|---|---|---|
| 1 | Reserve an explicitly reselected installed feed for up to 1,750 ms from the original removal. Require the whole selection to fit the installed layout and quality policy. Release on dismissal, stale authority, recovery, pressure, changed speed or low reserve. Repeated taps cannot renew the clock. | Trace 17 had a reselect at +167 ms, retirement at about +669 ms, claim at +884 ms and Apply at +1,177 ms. Compare `CAMERA_PICKER_RETAIN`, installed outcome, actual motion and retirement. A press or focus alone cannot reserve the feed. |
| 2 | Transfer a validated picker response to one waiting reader with matching authority, session, network, variant, initialization, range and media time. Reserve time for playback and fallback. Retain the ordinary one-use cache path for races with completion. | The two observed bodies were 1,164,839 and 3,942,796 bytes. Compare `CAMERA_PICKER_TRANSFER` JOINED, CACHE and FALLBACK with actual network opens. Joined bytes alone cannot establish network savings. |
| 3 | Let an eligible silent incumbent close during an adaptive expansion, including after decoder claim. Mask only the exact live publication, invalidate obsolete frame receipts and carry the mask into publication. Programme changes and stale owners still use ordinary admission. | Compare `CAMERA_STAGED_REDUCTION` and `CAMERA_EXPANSION_CONTINUES` with the visible set and first correct moving layout. The rapid close arrived 136 ms after claim. Keep incoming cameras in the motion requirement. |
| 4 | Inspect unread boundaries at intent, handoff and rearm. Probe the preceding parent once if resident and safe. Recheck the common random-access point, reserve, leases, renderer and prepared fallback. | Compare `switchTiming.boundaries` with preparation time and the selected cut. On trace 7 the next recorded start was 1,117 ms away at intent and the renderer had passed it by handoff. An unread candidate still requires codec proof. |
| 5 | Check distance from the viewer before opening speculative media. A short load hold requires fresh agreement across selected tracks and at least 20 seconds buffered for distant-source pressure. Preserve audio, pending loads, seek and recovery. Keep the 64 MiB ceiling. | Look for `CAMERA_DISTANT_PREFETCH_DEFER` at BEFORE_OPEN and `CAMERA_DISTANT_LOAD_HOLD`. Separate forecast bytes from actual distant bypass bytes. Track useful bytes within each cache epoch. |
| 6 | Size the return-to-one probe using observed programme read time when available. After irreversible claim, release obsolete composed pictures on a worker while protecting leases, the queued prefix, audio and rewind inputs. | `CAMERA_CLAIM_RELEASE` covers the old video cache only. Keep all five prior single-source misses visible. Distinguish retirement during another Apply from uninterrupted retirement and check the unchanged 650 ms goal. |
| 7 | Use the existing viewer window for an eligible local touch picker. Log the host decision and retain modal focus for remote, keyboard, touch exploration and incompatible routes. | Check `A401_PICKER_HOST` reason and actual window mounts. Verify Back, Apply, keyboard, touch exploration and D-pad paths. All 13 recorded mounts previously used the platform dialog. |
| 8 | Isolate frequent viewer state, reuse painter order and timing text, coalesce PiP geometry updates and reuse controls. Preserve the original matching draw when its commit callback arrives after a second edit. | Compare late frame share, layout, draw, allocation rate and CPU alongside action feedback. An attached, matching owner and qualifying original draw are mandatory. Missing evidence remains unknown. |
| 9 | Observe seek audio recovery separately for up to two seconds. Preserve raw event history and the original seek deadline. Correlate queue windows with the active surface, latch contention and GPU fence waits. | Check `postSeekAudio`, underruns, PCM gaps and extra restarts. The 402 zero-wait refusals and 104 shutdown ownership warnings need separate analysis. `SCENE_QUEUE_WINDOW` is temporal correlation only. Native producer identity remains unverified. |
| 10 | Add deterministic regression cases and require their execution in the signed workflow. Include overlap-safe log analysis, camera and retirement receipts, seek recovery and pacing comparisons. | Use the same replay, channel order, speed and device. Keep F1 Live plus driver onboards, the one-decoder route and the original limits. Report each action, including missing evidence and manual attempts. |

**Acceptance boundary.** Local tests verify owner, timing and cache decisions with recorded input values. They cannot prove the next build's physical display timing, network behavior, UI smoothness or device audio. Re-run the existing A4-01 benchmark on the signed candidate. Separate fast installed edits, prepared edits and cold starts when interpreting the result.

#### Candidate #28 investigation and follow-up

Source `e06e81b`, version 1.0.2528, run `969161832`. The export contains 20 scored edits. All ten removals met the internal deadline. All ten other edits missed it. The same replay in #27 is run `964104225`. The median ADD fell from about 3,062 to 2,877 ms. This one run cannot establish a sustained improvement. The biggest delay was often waiting for a usable decoder boundary after preparation.

**Why the 68 ms result disappeared.** The move to one visible feed took 29.9 ms. Retirement completed about 5,310 ms after Apply. The next Apply came at 5,358 ms, after the smaller graph was already running. All eight video reads hit cache, yet six prerequisite reads went upstream and the new composition took 3,806 ms. The fast #27 result kept the original moving pictures installed. A byte cache alone cannot reproduce that result.

| # | Change in the next candidate | How to check it |
|---|---|---|
| 1 | Separate the immediate 8→1→8 picker action from restoration after actual retirement. | Check handler spacing, unchanged owner, codec epoch, atlas generation, advancing PTS and all seven restored sources. The retired baseline must prove single-source operation. |
| 2 | Give a healthy single survivor up to 150 ms for immediate undo. Preserve the original deadline across retries. Skip the grace at low reserve, under memory pressure, during recovery or away from normal speed. | Check the first visible removal separately from retirement. Keep the 650 ms goal and include retained CPU, memory and traffic. |
| 3 | Check local data for an earlier verified random-access point, including the clipped parent after a seek. Keep the old programme running while checking both timelines. | Compare preparation, arm, callback and submission times. Refuse a late or unproved cut. |
| 4 | Retain preparation during compatible removals in the 4→6→5→4→3 sequence. Validate the exact capture, entitlement, network, route, owner and quality. Mask removed windows on the old and first new frame. | Check for continued preparation of the two requested onboards and no reappearance of retired tiles. Incompatible changes must still supersede the capture. |
| 5 | Reuse validated individual camera prerequisites across interrupted batches. Store bounded programme validation results so long audio and caption playlists cannot evict the whole video working set. | Require exact playlist, offer, network, rendition and expiry checks. Report master, playlist, initialization and video paths separately. |
| 6 | Protect the rewind target and its immediate successor together. Near a segment end, warm only the needed successor when safe. | In #28, group 454 was reused but 455 was evicted. Check consumption by foreground playback and the 800 ms seek goal. |
| 7 | Join an existing programme read during retirement. Release stale reservations and credit a cache hit only when the current reader takes the bytes. | Compare with the 13.334 s rapid return in #28. Check for duplicate transfers, repeated cancellations, and the actual end of hidden-source work. |
| 8 | Observe playback through rapid edits, retirement and a two-second post-restore hold. | Include late underruns, buffering duration, terminal states and owner changes. The #28 summary missed a 197 ms rebuffer and an underrun after scoring. |
| 9 | Share the viewer window for eligible touch replay pickers. Keep platform dialogs for TV, keyboard, accessibility and other ineligible routes. Reduce repeated control and gesture work. | Correlate picker host, draw, commit, GL and UI frame timings. A 178 ms gap overlapped dismissal in #28. Causality is unproved. |
| 10 | Prime and match pacing probes by comparable activation state and actual reads. | Report unmatched attempts without ranking them. Production pacing remains off. |
| 11 | Close codec admission before returning outstanding leases. Separate native queue refusals and terminal warnings from invalid application returns. Track staged submissions independently. | #28 had 403 nonblocking refusals and 93 shutdown warnings with zero recorded invalid client returns. Check generation, output ownership and timestamps independently. |
| 12 | Preserve the scored ladder and thresholds. Separate installed, cached, partially prepared and cold cases and account for overlapping reads once. | Run the analyzer on old and new exports. Do not pool supplemental probes with scored edits or interpret EGL submission as physical display. |

The single-decoder Media3 path, F1 Live plus onboard workload and 64 MiB cache ceiling remain in place. No clean device result is implied by a passing regression suite. A release decision still needs real playback evidence for the gates above.

#### Candidate #27 investigation and changes

Source `ad7d94d`, version 1.0.2526, runs `963828309` and `964104225`. Both finished. 23/40 individual edits met the internal motion deadline, including 19/20 removals. Addition median was 3,724 ms and worst was 7,604 ms. These are baseline measurements. No new device result is implied.

**Why the eight-feed reveal was fast.** One clear replay atlas contains several camera pictures in a single decoded frame. The UI can draw any authorized subset by changing which rectangles it samples. The decoder keeps advancing all the pictures in the same time domain until a smaller composition takes over.

| Trace | Visible change | What happened |
|---|---|---|
| 47 | 4 → 8 | Prepared the larger composition in 3,769 ms |
| 48–50 | 8 → 4 → 2 → 1 | Hid seven rectangles in stages. The eight pictures were still installed. At 12:44:31.662, background retirement started. |
| 51 | 1 → 8 | The next request arrived 76.67 ms after the prior Apply. Unclaimed retirement yielded at 12:44:31.688. All seven offers matched. Atlas generation 3 and codec epoch 3 continued, with video PTS advancing by 100 ms. No new media reads. Moving layout submitted after 67.9 ms. |
| 18–19 in the other run | 1 → 8 | The smaller composition was already installed. Cached video still took 3,819 ms to prepare and submit. The replays differ, so this is an illustration rather than a controlled comparison. |

Use the same installed-slot checks for picker adds, batch replacements, tile menus and map requests. Confirm session, route, source, offer, programme, quality, binding and ownership before editing. A mixed batch can exchange several silent windows, remove others and append more installed cameras. Keep the original hidden-source time budget. A single survivor starts background retirement promptly and a foreground edit may reclaim an uncommitted retirement. An open picker has a short grace with sufficient reserve. Never restart the timer for focus changes. Report process CPU, native and JVM heap deltas and UID traffic in `CAMERA_RETENTION_COST`, including sampling lag. The window includes other app work and network activity.

A dormant or never-loaded camera, expired offer, incompatible quality change, different race, protected/live route or published retirement needs its ordinary authorized path. Permanently decoding the whole grid would defeat the active-source budget and single-source retirement criterion. Do not count a hidden decoder, frozen image or cached bytes as a successful reveal.

| Area | Change and verification |
|---|---|
| Playback scheduling | Disable the #27 input throttle in playback. Reserve it for an isolated paired benchmark. Defer new distant loading only with an advancing 1× replay, adequate aggregate buffer, known queues and no pending load. Resume on expiry, seek or handoff. Audio underruns revoke pacing and suppress optional preparation during recovery. |
| Prerequisites | Trace 9 re-fetched two masters just after the 20 s missing-lifetime window. Use up to 30 s from response headers for validated finite metadata without explicit freshness. Honor shorter declared deadlines and prohibitions. Coalesce matching requests within authorization, network, resource type and range. Protect master roots during wide edits. Overlap unambiguous single-rendition work. |
| Transition | Start on deliberate picker intent, including sustained TV focus with sufficient reserve. Recheck the incumbent renderer watermark and observed queued random-access points. Resample available buffer before admitting more workers. Keep one Media3 owner and decoder. |
| UI | Isolate map event sampling from marker motion, compute touch targets on demand, share stable tower rows, move picker selection reads into affected controls and run system probes off main. Keep accessibility and remote actions. |
| Lifecycle and timestamps | Four late handler messages originated from AAC. Protect callback delivery through codec release, track output ownership per codec, keep raw timing alongside bounded release corrections, and reset the clock domain on seeks. Platform BufferQueue warnings still need independent measurement. |
| Rewind and cache | Both observed rewind groups (16 and 448) had been evicted. Preserve eviction priority across short cursor gaps and temporarily retain a funded wide tier subject to current memory pressure. Keep 64 MiB maximum. Compare stored bytes, distinct consumed bytes and repeated reuse. Separate inspected source hits from actual local seek reads. |
| Benchmark | Keep the F1 Live and onboard ladder unchanged. Record installed projection confirmation, metadata readiness, video path, UI, callback-phase audio deltas and superseded retirements. After rewind, repeat the same edit with and without pacing when runway allows. Exclude the pair from the original score. Withhold a delta for unequal conditions, incomplete motion or no pacing exposure. |

Recheck the same acceptance table above on device. In particular, watch the six audio underruns in the second run, 239 display gaps over 45 ms across the export, 8 surface timestamp regressions and 0/8 timed retirements under 650 ms. The first long stall overlapped accessibility work and window recreation. The log cannot isolate a single cause. A superseded removal is never a successful retirement. Device evidence is needed for visible motion and audible continuity.

#### Candidate #26 findings and implementation

Source `fab6210`, runs `955404124` and `955546051`. All timings below describe the **input** to this change. They measure application events and submitted video frames. Physical display, audio output and performance of the revised route still need device evidence.

| Question | Evidence from #26 |
|---|---|
| Did an extra camera feel instant? | 16 additions had a median of 3,177 ms and a worst time of 7,649 ms. The two replacements and two re-additions also exceeded 500 ms. |
| Did caching work? | Six edits served their measured video reads from cache. Their median was still 2,323 ms. Receiving the bytes leaves composition, queue alignment and presentation. |
| Where did the time go? | Median handler to arm was 1,052 ms. Arm to queue claim took 10.4 ms. Arm to codec callback took 1,570 ms. These are separate distributions. All 20 selected boundaries were over 500 ms away at arm time. |
| Did the other cameras go away? | 20 removals submitted moving layouts in 32 ms at the median and 54 ms at worst. Zero of eight timed single-source observations met 650 ms. Two were unresolved. |
| Were the two rewinds quick? | Both reused the graph and took 1,282 and 1,839 ms. Programme group 450 was downloaded and stored 11 times and group 14 six times. The earlier log lacks exact cache identity, so repeated bodies alone cannot prove identical authorization. |
| Was scoring correct? | The app reported 21/40 within limits. Its 1,832 ms third-to-fourth camera received a bulk 2,000 ms allowance. The correct single-add limit is 1,500 ms, giving 20/40 on those same rows. |
| What about manual use? | The seven-to-one pointer action took about 235 ms to motion and 535 ms to feedback. A sampled stall involved Compose layer invalidation. The sample alone cannot establish the entire cause. |

| Area | Changed behavior and regression coverage |
|---|---|
| 1. Missed switch | Use both the playback clock and the renderer read position. Retry later common, unread, indexed starts in the same retained segment before advancing. Preserve the Media3 discard veto, lease checks and total time budget. Cover group 449 and the real tiled HEVC fixture. |
| 2. Read-ahead | Temporarily pace new input dequeues on a clear hardware HEVC atlas at 1× with four seconds of buffer or more at admission. Drain output normally. Stop pacing on stale output, pause, seek or expiry. No codec flush or extra player. Inspect `inputPacedRenders` and continuity together. |
| 3. Picker | Start the first eligible offer on an accepted touch or remote press, cancel abandoned intent, reuse the receipt on selection and recheck the target after metadata. Only a contiguous group with matching duration is eligible. Keep Apply independent of background completion. |
| 4. Reuse | Give recent fragments bounded numeric diagnostic IDs. Correlate `CAMERA_CACHE_LOOKUP`, `CAMERA_CACHE_RESIDENT` and `CAMERA_CACHE_DISPOSITION` within an epoch. Record auxiliary origin, promotion and final storage separately. These IDs never authorize reuse. |
| 5. Rapid re-add | Reveal an installed and verified moving subset during a shrinking reserve. Shorten or end the remaining hidden slots’ budget. Reject changed offers, missing ownership and incompatible layouts. |
| 6. Single-source retirement | Use the same renderer-aware boundary and retry rules for the background reduction. Record `CAMERA_CUT_MISSED` even after the visible action trace closes. Never credit layout completion as decoder retirement. |
| 7. Rewind | Give the current programme and the preceding ten seconds priority over distant duplicate storage. Enforce lower budgets, expiry, network scope and session invalidation. Test groups 450 and 14 using their measured byte lengths and a 32 to 16 MiB reduction. |
| 8. Interaction cost | Batch tile removal, skip identity-scale layers, isolate card selection updates, reuse map drawing resources and defer final trace encoding to the bounded log writer. Collect layout, draw, sync, command and swap measurements on the slowest sampled app frame per edit. |
| 9. Shutdown | Prevent reattachment after terminal release. Drain old images without publishing them. Pair teardown with surface and player IDs. Correlate platform generation changes by process and release interval. All five captured stale buffers fall in one release. This does not prove a platform fix. |
| 10. Evidence | Split 3→4 from 1→4 and apply 100 ms to installed reveals. Require exact motion on final rapid edits before cleanup. Keep TextureView submission separate from physical presentation. Preserve the original audio snapshot and sample again within the existing motion check for a short no-progress interval. |

**Release decision.** Keep reporting cold, cached, picker-prepared and already-installed cohorts separately. At an observed spacing of 1.92 seconds, a 500 ms p95 guarantee for a new camera cannot follow from caching alone. Never count a frozen frame or a missing observation as a pass. Check the same two replays and a matching manual seven-to-one action for actual frame timing, audible continuity, buffer health, retirement, seek latency and power on the revised binary.

#### Candidate #25 findings and follow-up

Source `9e7997c`, runs `951284395` and `951374489`. These numbers describe the input to this change. New phone and TV measurements are required to establish any improvement. Run `python3 scripts/a401_switch_timing.py Benchmark.zip` against each candidate separately.

| Evidence | Observed on #25 |
|---|---|
| Add to advancing layout | 16 additions, median 3,778 ms, worst 7,613 ms |
| Remove to submitted layout | 20 removals, median 29 ms, worst 88 ms |
| Fourth camera | 7,057 and 7,011 ms rounded. Groups 222 and 275 missed their windows |
| Four to eight | 7,557 and 7,613 ms. Client reads occupied up to 6,193 ms |
| Return to single | The four required settle observations took 1,295–3,179 ms. None of seven timed observations met 650 ms. Three intermediate observations were unresolved |
| Rewind | Both reused the video graph. The actions still took 1,279 and 1,234 ms |
| Queue and presentation | 19 of 23 arms had over 500 ms to the chosen timestamp. Median claim time was 10.6 ms. Display and audio output remain device measurements |
| Lifecycle and UI | 218 detach and 22 cancel warnings clustered within 250 ms of shutdown. A late HLS DRM reference release reached a stopped looper. Two window frames exceeded 700 ms before replay |

| Work | Implementation and evidence to inspect |
|---|---|
| 1. Pick a reachable group | Count missing inputs and available workers, include mixed network reads and compare forecast completion to the last usable queued cut. Skip at most one initial parent. Check `forecasts` and actual transfer times. |
| 2. Keep reusable work | Scope initialization and manifest proofs to one immutable graph. Retain validated finite clear input bytes across a moved cut, verify the new group and preserve the exact clock, authority and network checks. Separate abandoned parent cost from discarded partial bytes. |
| 3. Picker preparation | Reserve room by reclaiming distant duplicates on the same network. Use recent reads for picker positioning and bounded background transfer time. Count resident receipt fragments at Apply, then report which were used. |
| 4. Rapid edits | Opening the picker can yield unclaimed retirement. Keep the original ownership, authorization and expiry checks. Trigger early retirement on memory pressure. Distinguish a missing installed feed from an offer that changed. |
| 5. Media3 queue | Record the renderer read position in stream time. A pinned 225 ms internal cut requires a known watermark and an unread margin. Reject a consumed target again at arm time. Media3 retains the final discard decision. |
| 6. Wide selections | A healthy programme can use up to four measured lanes. When old requests force serial admission, recheck capacity after each serial camera and fan out once those reads drain. Preserve output order. |
| 7. Rewind | Dispatch settled, eligible short rewinds immediately on the current single-source owner. Favor current and rewind groups over an advancing download head. The bounded in-memory window for inspected clear, finite media without an explicit server lifetime covers up to 50 s forward and 10 s back. Respect explicit expiry, no-store and existing memory caps. |
| 8. Shutdown | Avoid a DRM pre-acquisition reference on clear programme tracks. Forward protected tracks to the existing manager. Release the codec on the renderer thread at terminal archive disable while retaining the consumer until player release. Compare warnings and late callbacks per shutdown. |
| 9. UI | Move optional carousel preparation off the UI thread after layout, avoid repeat system-bar writes and sorting the calendar for the latest round. With diagnostics enabled collect a bounded stack sample per delayed heartbeat. |
| 10. Measurement | Record cut vetoes, pre-load readiness, received bytes on cancelled reads, PCM and sink deltas, single-video publication and retirement, decoder count and the later observation separately. Missing observations stay unverified. CI requires the new regressions to execute. |

Keep the F1 Live and onboard-only workload, rapid supersessions, failed actions and unresolved checks in the report. A decoded fixture validates pictures and timestamps. It cannot establish phone latency, eliminate vendor warnings, or prove acoustic continuity. An incoming camera can still wait for an independently decodable picture shared by both timelines.

#### Candidate #24 investigation and implementation

Source `760c3f5`, captures `916450407` and `916565371`. Run `python3 scripts/a401_switch_timing.py Benchmark.zip` on an exported ZIP. Results cover the recorded scripted input path. They cannot establish panel presentation or audible continuity.

| Outcome | Recorded | Median | Worst |
|---|---:|---:|---:|
| Remove to submitted layout | 20 | 34.5 ms | 97.0 ms |
| Add to motion | 16 | 3,190.2 ms | 5,721.4 ms |
| Replace to motion | 2 | 3,772.0 ms | 3,773.7 ms |
| Re-add to motion | 2 | 2,822.8 ms | 2,835.8 ms |

The two runs recorded 40 of 40 actions and met 21 deadlines. Neither passed the full audit. Of ten returns to one feed, eight timed observations missed 650 ms and two were unresolved. Keep the single-source result separate from the visible layout change. Preserve rapid-edit supersessions.

**Where time went.** Across 20 switches, median overlapping read time counted once before arming was 1,295 ms. Other time before arming was 464 ms. Median arm to queue claim was 11.8 ms, claim to open 7 ms and open to codec callback 1,673 ms. Medians are independent. The selected picture was due a median 1,757 ms after arming. Nineteen callbacks arrived before that estimate. Run 916450407 trace 17 was 769 ms later, coinciding with skipped UI frames and garbage collection. Neither the callback interval nor the residual isolates raw decoding cost.

| Item | Implementation and evidence to check on the next candidate |
|---|---|
| 1. Earlier picture | Allow a 225 ms lead only at 1× with a pinned parent and matching indexed independent picture in both streams. Keep the standard 350 ms margin otherwise and retain Media3's unread-tail check. The fixed-clock comparison found one earlier opportunity in 16 matching cases, at 243 ms instead of 2,163 ms in group 274. This models availability. Confirm actual use through the arm and queue receipts. |
| 2. Re-add | At queue claim, prefer already authorized compressed inputs for the removed cameras in the current and following groups for at most eight seconds. Preserve expiry, network ownership, pressure and hard limits. Compare protected keys with undo hits and motion latency. |
| 3. Preparation | Reuse an unambiguous initialization read, overlap the exact new rendition with master discovery, resample available workers between batches and yield speculative work to playback and edits. Median camera read time was 411 ms alone and 797 ms with other reads at open. This is an association. Inspect actual overlapping windows and missed reads. |
| 4. Capacity | #24 reported 171 source hits and stored 253 of 253 foreground writes. Background writes saw 291 byte-limit refusals. No group used 64 MiB. On wide layouts with recent capacity misses, allow 64 MiB if the incremental cost leaves 288 MiB of heap and system headroom is at least 2 GiB. Existing pressure checks still apply. Preserve rewind history, reclaim eligible older bytes and skip distant speculation without space. Compare tier residency, reclaims, hits and deferrals. |
| 5. Retirement | Keep visible removal immediate. Protect the single-source preparation window from optional downloads. After publication and the last owner release, allow one retired video graph to finish cleanup off the UI thread. Measure work and queue time. No additional player or decoder is created. |
| 6. Backward seek | Both backward jumps reinstalled the source and repeated programme playlist work, with 1,490 and 1,451 ms rebuffer episodes. Preserve audio and captions when the queue is clean or the exact seek predates the verified queue head. Reset the video timestamp floor together with its mapping. Rebuild on insufficient evidence. Check reuse, buffer time, actual sound and sync. |
| 7. Surface ownership | All 212 detach/cancel warnings occurred within 250 ms of a terminal detach in the same process. All 660 dequeue refusals had zero timeout. These are distinct observations. Release an eligible terminal codec with its consumer attached, without an intermediate surface swap. Distinguish lateness relative to scheduled time from a regressing media timestamp or a callback after teardown. Track terminal and unrelated warnings separately. |
| 8. Rendering | 4,589 of 14,980 recorded player frames were slow, including one 736 ms frame. Reuse GL timing storage, avoid redundant output configuration, reuse timing-tower stripe placements and keep the live sample clock independent of sprite construction. Compare frame tails, GC pauses, missed reports, map motion and tower updates. |
| 9. Measurement | Record the read union, other preparation, queue, load, scheduled wait and signed callback residual. Reject invalid clock order or lost samples. Exercise isolated delays and real Media3 queues in CI with generated HEVC inputs. Keep the readiness, motion and continuity checks independent of this timing model. |

Use identical replay, speed, quality and camera order for comparison. Report network and memory conditions, cache state before activation, route and sample counts. Keep F1 Live and driver onboards for the scripted camera actions. Validate manual, remote, motion and sound separately. Any timing miss remains a miss.

#### Candidate #23 investigation and follow-up

Both runs on dc5f3e2 stopped at `A4_READD_11`. The picker rejected each request in 2 ms, before the one-second selection interval, authorization request or a new camera trace. The previous removal actions returned in 15 and 11 ms. Their first matching moving layouts were submitted at 38.7 and 28.3 ms. The player then began removing the hidden camera from the decoder input. The previous picker check refused every edit during preparation, including this internal work. The export records a generic refusal. The event order and the code identify a sufficient reason for rejection.

| Observation | First run | Second run |
|---|---:|---:|
| Time from remove intent to next picker intent | 77 ms | 75 ms |
| Background preparation start → validation, local device time | 22:49:01.262 → 01.404 | 22:49:36.441 → 36.569 |
| Programme reserve at rejection | 44.04 s | 34.43 s |
| Recorded switches / planned | 12 / 20 | 12 / 20 |
| Median addition to advancing layout, steps 0, 1, 2, 3 and 8 | 3.16 s | 2.41 s |
| Actual single input observed at step 7, upper bound | 1.92 s | 1.23 s |
| Rebuffer inside the recovery seek | 1.235 s | 0.738 s |

The same five additions on #22 had a 5.03 s median. These are small samples. The first run also lacked evidence of motion for tile removal 6. Across both runs only 10 of 40 planned edits met internal limits. The remaining 16 unattempted edits and later rapid and seek checks are unverified. The two recovery seeks each recorded an audio disruption event. The 95 detach and 12 cancellation messages arrived at final teardown, after both refusals. There were four late release callbacks and one 738 ms app frame before the runs. Keep these signals separate from the picker refusal.

| Change | Evidence required |
|---|---|
| Tag only background camera removal with an identity tied to the installed projection. A new selection of that onboard can revoke its unclaimed preparation. Apply and tile close share this priority. Resume cleanup with its original deadline if the edit is abandoned. | Confirm `CAMERA_UNDO_YIELD` where applicable, then verify the exact authorized offer, rendered owner, atlas, track and requested moving feeds. A yielded job alone earns no pass. |
| Freeze the transfer claim before touching the decoder. Leave a claimed transfer to the existing publication and picture checks. Drain cancelled work before starting another capture. | Exercise unclaimed, claimed, stale, already cancelled and ordinary captures. A new replay, seek, quality change or unrelated preparation must still refuse the scripted edit. `PICKER_ADMISSION` identifies the refusal stage. |
| When Apply adopts an active variant or init, hand over the already parsed parent playlist objects from that exact selection. Keep the original expiry, account, network and clear finite checks. | Exercise a paused variant and init with and without storage permission. Count `PICKER_PARENT_CONSUMED` separately from joined requests and actual video hits. Never give raw snapshot bytes to the programme HTTP loader. |

Seven picker promotions produced four joined metadata reads and three consumed video fragments. Two of those fragments were ready before Apply. Neither reached moving video within 500 ms. Thirteen of fourteen arming attempts already had more than 500 ms until the chosen video boundary. The new code does not eliminate this wait. The signed workflow runs the camera regressions with two independent synthetic 50-frame feeds and rejects missing or skipped cases. Preserve the full sequence, input clocks, thresholds and recovery failure accounting.

#### Build #22 evidence and follow-up

Candidate 66baa33 recorded 20/20 scripted changes with only 11 inside their limits. All ten removals passed visually. All eight ordinary adds and the replacement missed. Three manual additions took 5.43, 4.55 and 8.60 seconds. The device recorded seven promotions, five foreground cancellations and zero consumed picker fragments. A cached addition still took 3.84 seconds. The slowest change took 14.70 seconds including 8.34 seconds before arming. CPU composition occupied 57 ms of the final group. Keep this failed run as the baseline.

| Work item | Change and regression coverage |
|---|---|
| Foreground handoff | Apply transfers the exact active master, variant or initialization read. Other foreground workers start immediately. Only the matching worker waits, within the bounded request lifetime. Check network, URI, range, account generation, freshness, single use and cancellation. Test the recorded 2,247 ms initialization delay. |
| Camera priority and rapid edits | Schedule newly selected labels first through the bounded metadata and media lanes. Restore the original atlas order. Allow a superseding matching request to join an active candidate transfer. Do not join across clock, range, feed, network or authorization changes. Replay group 206 worker occupancy and the cancelled lane. |
| Earlier cut | When only one source is missing, compare recent read time plus margin with the remaining queued keyframe runway and programme reserve before skipping another parent. Verify both video streams at the actual cut. Never assume an interrupted read succeeded. |
| Cache and seek | Evict optional entries before demanded bytes during tier shrink and demand insertion. Record tier changes, available memory, retained bytes and feed count. Observed 125 group reports at 32 MiB and 13 at 48 MiB. Keep 64 MiB conditional on sufficient headroom. A small single-camera cache may retain two preceding delivered groups within existing limits. Committed seek priming can bypass speculative pause but never graph retirement. |
| Single-source return | Shorten transient polling on single retirement. Include final graph retirement in the audio/resource observation window. Preserve the original input clock and separate layout and single-source limits. |
| Output lifecycle | Take the current decoder surface once, explicitly disconnect it before releasing Media3, keep GL responsible for destruction. Verify that stale callbacks cannot take the replacement. The 116 ownership warnings in #22 coincided with teardown. Their disappearance requires platform logs. |
| Profiling and acceptance | Record allocator count and bytes alongside heap and native measurements. Include first-draw and heap information on long window frames. Score actual prepared and consumed picker video separately from metadata joins. Re-run the log analyzer against the original ZIP. |

Fixture timing is a replay of selected measured intervals. It cannot predict a new server response or establish device latency. Keep the 100/500/650/800 ms targets and all cold limits. No device success, 64 MiB activation, absence of leaks, or platform BufferQueue fix is inferred from a host test.

#### Implementation after signed candidate #21

| Area | Production change | Evidence and limits |
|---|---|---|
| Remove the host | On compatible clear adaptive replays a surviving tile adopts the installed playback owner and its surface. The ordinary restore descriptor follows the survivor. Programme transfer requires an attached track. | Exhaustive survivor selection through eight feeds. Different authorization, DRM, incompatible restores and unsupported layouts keep the guarded handoff. Projection rejections carry a reason. |
| Retire and undo | A single survivor initiates retirement immediately. Off-speed removals skip deferred undo. A verified moving subset may return before retirement without renewing an expired lease. The audio wait budget excludes blocked playback. | Separate visible removal from actual source retirement. No second low-buffer wait before checking cached inputs. Capture still enforces the programme reserve. |
| Add and replace | A checked choice can advance to the following compressed group within the original picker budget. Queued cuts use verified common access points from ¼× through 2× and preserve the wall-clock safety margin. | HEVC boundary sweep includes fractional-millisecond edges. A cache hit cannot authorize a different camera, create a keyframe or skip decoder work. No speculative playback of unchecked cameras. |
| Seek | Recheck queue ownership on size evaluation. Allow reuse at the published cut once the last old prefix has left the queue. | Mixed prefixes, stale readers and incompatible mappings remain fenced. |
| Evidence | Capture touch, remote, map and tile menu actions. Check the advancing picture for each requested camera against the same atlas and codec epoch. Measure PCM timestamp gaps above 20 ms across partial writes. | Missing PCM or frame evidence remains unverified. A submitted frame and PCM accepted by Media3 cannot prove panel scanout or sound at the speaker. |

Keep the original limits and failed observations. Device qualification still needs actual touch and D-pad input, network transitions, pause, PiP and rotation during changes, and synchronized picture and audio observation. Report late cold changes even when only the next independent access point is safe. Do not label the device thresholds met on the strength of fixture runs.

#### Implementation after signed candidate #20

| Path | Production behavior | Evidence and limits |
|---|---|---|
| Multiple picker choices | A single worker follows selection changes, newest first. It can prepare up to eight eligible choices across the picker session under the existing 2.5 s job deadline. Apply wakes an idle worker. Every secondary request checks the offer, replay window, buffer, network and playback owner. | The seven-onboard test checks exact, one-use HEVC fragment delivery in reverse order. Stored fragments are counted separately from actual consumption. A stored fragment alone cannot prove that all chosen feeds are ready. |
| Cold addition | On healthy advancing playback, use the recent read plus a margin to decide whether to fetch the nearer group. Leave the 350 ms queue safety check and independent random-access verification in place. | Every arm records expected wait and earlier queued candidates. An earlier timestamp alone cannot establish that the incoming video could start there. |
| Already moving video | Reuse authorized installed slots with matching identity, quality, binding and clock. A multi-camera undo window stays bounded by the original deadline. Last-camera retirement starts on the next dispatch. | There is no parallel preview player and no unselected driver subscription. An unseen camera still needs authorized video at a common random access point. |
| Removal | Adaptive TV layouts can project surviving feeds. A removed commentary owner can transfer to an attached track on the decoder host. When removing the host leaves one survivor, an attached survivor track enables the existing full-screen moving preview while the direct source is staged. | Keep the existing handoff for incompatible audio, captions, protected playback or unsupported host/layout changes. Verify one decoder, one encoded slot, the correct surviving label and the first observation time separately from the visible layout. |
| Rewind | After Media3 discards the previous mapping, an exact adaptive reader may seek earlier with the same audio and subtitle children. A pending edit, an old queue head, a different reader or a retired graph blocks reuse. Reschedule hidden-source cleanup after a projected seek. | The benchmark adds a 10 s rewind after timed actions when the position allows. Report codec position and observation latency separately from physical presentation. |
| Qualification | The benchmark retains missed checks and missing evidence for layout, feedback, motion, rapid edits, EGL gaps, audio, retirement, seek and restoration. The offline analysis groups by direction, input, readiness and read path. | The old three-run export recorded 36/60 within internal limits. All 25 recorded arm attempts had a chosen boundary over 500 ms away. These are historical observations. Physical display, sync and performance on the new binary require separate evidence. |

#### Follow-up after signed candidate #19

* **Queue length.** The last 24 chunks cover 46.08 seconds at the observed 1.92-second cadence. A deeper buffer could hide the first unread switch point. On #18 traces 9, 10, 34, 48 and 68, the replacement had an indexed picture 1.92 seconds earlier than the selected cut, absent from the recorded incumbent list. This does not prove the renderer could still discard that part. Search the actual queue after its retained prefix and keep the earliest future timestamps in diagnostics. Require a matching independent start on the replacement, the 350 ms lead, the Media3 read-index check and the exact boundary claim. A 27-chunk regression covers group 438. The HEVC fixture uses a synthetic long index with the real first parent and verifies the cutoff at exactly 350 ms.
* **Picker.** Ten candidate transfers exceeded 4 MiB and the largest was 4,429,962 bytes. These are foreground transfers, including the programme. They do not establish how many picker reads failed. Allow 5 MiB for full HD while reserving 10 MiB for the two copies. Lower resolutions keep the original 4 MiB. When a second camera is explicitly selected, use spare time in the same 2.5-second budget after the first metadata publication and read completes. Require an unchanged authorized offer, exact parent, 12 seconds of programme reserve, no extra player and no additional wait for Apply. Do not infer the entire set is prepared from one fragment.
* **Source memory and scheduling.** Consider the bytes of the requested set when checking local readiness. Prioritize its exact authorized entries before individual workers trim to a smaller memory tier. Launch missing network lanes before cached copies, keeping expensive requests first within each group. A scheduling hint never consumes a receipt. Actual reads still enforce scope, expiration and memory. Selection, audio ownership, tile order and resolution stay unchanged.
* **Evidence still needed.** Compare actual arm and motion times, dropped or superseded actions, audio gaps and true single-source retirement on the signed binary. The five earlier timestamps are candidates only. Do not subtract them from measured durations. The old phone export contains no measurements of the new queue algorithm.

#### Candidate #18 evidence and the next changes

The three runs on 4d45fbf restored playback and recorded all 60 actions. Thirty removals and six installed-camera actions met internal limits. All 21 uninstalled additions and all three replacements missed them. Uninstalled additions took 3,347 ms at the median and 5,675 ms at p95. The four manual pointer edits took 4,682 ms at the median, measured from trace start to matching motion submitted to EGL. Seven manual tile edits took 53 ms at the median and up to 132 ms. These samples cannot establish physical display timing.

| Area | Change and acceptance check |
|---|---|
| Picker and Apply | Forecast 600 ms of normal-speed playback for speculative selection only. Keep the real position and the 350 ms queue lead for actual admission. Pause optional work on a well-buffered current graph while the picker reads. After metadata, keep the promoted read alive under its existing timeout and cancellation scope. Only an exact candidate worker can join for up to 160 ms. Recheck media identity, network, authorization, generation, cache pressure and freshness through normal lookup. Measure prepared-before-Apply and used-after-Apply separately. |
| Cache | #18 had 85 source hits and zero joined reads across 495 groups. Only 19 of 110 scored video reads used cache or sharing. Peak occupancy was 47.92 MiB. No group used 64 MiB. Give a selected camera priority over optional same-network lookahead when the complete write can fit. Protect demand and picker entries. Compare actual selected lane origins and stored windows using camera hashes, group and start time. Check programme continuity and wasted bytes before raising caps. |
| Decoder and queued frames | Permit the shorter initial probe for 4–8 cameras only when advancing at 1× with at least 20 s reserve and recent reads in 1–850 ms. Require the same independent boundaries and claim checks. For a backward seek across a published splice, rebuild the timeline but preserve the acknowledged input generation for the same adaptive source, owner, format, labels and programme. Use a fresh descriptor to invalidate old frame evidence. Verify detach cost, old-frame rejection, format changes and audio sync on device. |
| Standby feasibility | Within 8 s only 5/21 uninstalled additions could have reused a previously removed camera at the same height, even ignoring capacity and authorization expiry. First-time additions still wait for decodable pictures. At a hypothetical uniform 1,920 ms cadence and 350 ms lead only 2/9 two-feed changes could fit the target with instantly available bytes. This model cannot prove exact cuts. Retain already installed cameras within the current budget. Additional advancing standbys, lower-resolution previews and changing the lead remain unqualified. Do not silently change resolution, open unselected feeds or add a decoder. |
| Retirement and restoration | Recheck a transient one-camera fence sooner during the first second. Six measured returns missed 650 ms. Original position restores took 832, 1,006 and 5,254 ms. The longest included programme playlist reloads and 5,145 ms of rebuffering. Preserve explicit freshness requirements on raw HLS responses. Seamless programme reuse through a backward timeline reset remains open. |
| Rendering and lifecycle | Start Coil disk cache initialization on IO, coalesce duplicate coordinated motion ticks, measure control draw and commit separately. #18 logged 6,271 slow frames of 21,305, two dead MediaCodec handler messages, 11 late release callbacks, 745 dequeue waits, 667 detach and 29 cancel warnings. No timestamp regression was logged. Recheck by player and surface lifetime. These counts cannot identify a platform or app cause alone. |
| Evidence | Separate each rapid edit's matched motion, supersession, cancellation and missing proof from sequence completion. Sample process heap use, thermal state and UID receive bytes per action including seeks and restores. UID traffic includes other app work. Keep manual and scripted timings separate. Run the existing F1 Live and driver benchmark without changing deadlines, selection order or pass criteria. |

Run `python3 scripts/a401_switch_timing.py Benchmark.zip --cadence-ms 1920` for the evidence and hypothetical cut model. Release requires measured timing, visible continuity, actual retirement, resource stability and verified phone and TV input paths. Passing fixtures or generating a signed APK does not qualify those outcomes.

#### Repeat capture on #16 and follow-up changes

Both December 19 exports contain source 40a803c and the same APK digest beginning 32944880f4cb. Both new log headers identify 1.0.2504. The repeat capture cannot qualify 2470a56 (#17, 1.0.2506). Check the installed version and source on the test screen and in each new report. The offline analyzer identifies repeated binaries and refuses to pool different hashes even when the source commit matches.

| Observation | Earlier capture | Repeat capture |
|---|---:|---:|
| Scored actions within limits | 26/40 | 26/40 |
| Median addition, including installed feeds | 2,864 ms | 2,864 ms |
| Slowest addition | 7,315 ms | 11,398 ms |
| Video lane cache reads during switches | 29/60 | 24/68 |
| 64 MiB budget groups across the export | 0/274 | 1/212 |
| Stored optional source fragments | 187/589 | 95/465 |
| Slow player frames across the export | 39.4% | 29.8% |
| App-reported rebuffer time | 1,549 ms | 3,246 ms |

Content 1000010453, selection 20, requested four to eight cameras at 1,491,947 ms. Group 259 started against four ongoing reads and kept a single worker. The last lane waited 1,775 ms before it started. The first probe moved past its last boundary. The next attempt used 261, submitting video 11,413 ms ahead of the tap position. Selection 52 was a manual one-to-three edit on content 1000010464. It took 9,186 ms, with the arm recorded about 945 ms after the tap and no queued internal cuts. The prior estimate bypassed group 459.

* Recompute camera worker capacity as competing programme reads finish. Keep the measured device ceiling, programme reserve, original group deadline, source ordering and cancellation. Inspect initial and final worker counts.
* For an interrupted probe, consider an adjacent parent with a queued backup only if the backup allows both a full retry window and twice the elapsed probe time, with at least 12 seconds of programme reserve. The next probe must prove its own IDR. Keep the two-attempt limit.
* With three feeds, 1× playback, 12 seconds of reserve and no recent read over 1.5 seconds, allow the shorter initial estimate already used for two feeds. Recalculate the live boundary after preparation.
* Account for already resident cache bytes when maintaining an existing tier. Do not use that credit to enter a larger tier. Preserve system memory checks and bounded foreground eviction.
* Verify fresh device evidence for the rapid sequence, input feedback, real single-source retirement, queue warnings, audio and rebuffering. Whole-export counts include manual activity and unequal time spans. The 64 MiB ceiling was permitted for one six-lane group with zero hits at that instant. The export cannot tell how much of that ceiling was occupied.

#### Candidate #16 evidence and the next switching changes

The two exports represent two distinct runs on the same build. Both restored the original selection. The 16 additions had a median of 2,864 ms and a worst of 7,315 ms. The 20 removals had a median of 31 ms and a worst of 70 ms. Two re-additions took about 58 ms on average. A hidden feed that is already moving cannot establish fresh camera performance.

For 16 queued changes the median time to arm was 692 ms. Median time from arming to the codec callback was 1,895 ms. At 1× the submitted media timestamp minus the position at selection tracked the observed movement delay within 31 ms. The longest change submitted a picture 7,317 ms ahead of the starting position. A callback for that picture cannot show it earlier without changing race time. The logs recorded 71 trailing type rejections. They contain no original segment bytes, so matching the provider format on device remains an open check.

| Work | Implementation and evidence to check |
|---|---|
| 1. Fragment metadata | Validate a single bounded segment type declaration, a direct v0/v1 index and a track-matched producer clock independently. Preserve the original fragment. Reconstruct a local index only for verified pieces, preserve one clock on its original side and decline unsafe cuts. Check local piece counts and all rejection reasons. |
| 2. Boundary choice | Warm for the earliest eligible queued cut. Use the earliest verified common IDR on handoff and recheck the live clock. Keep the 350 ms lead. Measure media lead, elapsed arm time and callback separately. |
| 3. Unread queue | Advertise the exact continuation of a completed prefix even while a contiguous internal tail loads. Media3 retains its read-index veto. No forced flush, seek or replacement of consumed frames. |
| 4. Rapid edits | Recheck pure hides after publication against the current selection and installed graph. Allow a further removal after expiry only with immediate retirement and no renewed undo window. |
| 5. Single survivor | Cap the remaining undo period at 80 ms instead of 200 ms. Retain low-buffer, owner and in-flight checks. Only four of ten historical single-feed checks actually observed retirement, all later than 650 ms. The other six are unresolved. |
| 6. UI frame stages | Record composition, apply to first draw and draw to frame commit. An unavailable draw time stays unknown. Compare the same layouts and refresh rates. |
| 7. Redraw work | Share one producer tick per moving HUD frame between map and tower. Respect explicit wake, pause and epoch changes. Rotate a reusable focus gradient instead of building new color stops on each draw. |
| 8. Cache budget | Keep the constrained path and 32 MiB baseline. For five or more inputs allow 48 MiB with 1,536 MiB system margin and 288 MiB JVM margin, or 64 MiB with 2,048 and 384 MiB respectively. Preserve pressure and expansion guards. These are ceilings, never reservations. |
| 9. Admission | Skip duplicate or impossible picker ranges and gate distant speculation using the observed input size and remaining space. Do not block demand, immediate programme lookahead or seeks. Revalidate at store time. |
| 10. Decoder ownership | Correlate attach and detach by player, surface, serial and epoch. Record attach cost, hold time and stale ingress alongside callback and timestamp diagnostics. Vendor queue depth remains unknown. |
| 11. Rapid replay | After the original scored sequence, run 4→6→5→4→3 and return to one when at least six eligible feeds exist. Use the recorded driver IDs on matching content, otherwise use eligible F1 Live and onboards. Target 2,282, 1,413 and 2,564 ms between taps. Record the actual intervals, position, trace IDs, settlement and missing coverage separately. Await tile existence before closing it. |
| 12. Readiness | Separate already installed feeds, promoted picker fragments available before Apply and actually consumed, mixed reads, upstream video reads and unknowns. A cold video read describes observed read work only. A prepared fragment alone cannot prove full switch readiness. |
| 13. Media timing | Compare submitted PTS with position at selection and each arm with its own playhead. Compare wall time only at the corresponding speed. |
| 14. Useful memory | Track Java and native allocations after actions and cache occupancy, peak, deferred work and first foreground use of optional entries per fetch group. Counters reset with the cache. Compare peaks and deltas within one owner instead of adding repeated snapshots. |

Run `python3 scripts/a401_switch_timing.py Benchmark.zip` per build. Keep rapid edits separate from the original denominator. Compare identical feed counts, playback position, cache readiness and quality. Check programme audio, visible freezes, feedback, queue warnings and sustained memory use alongside switching time. Record thermal data without changing user temperature preferences. A passing fixture or signed APK cannot establish the physical p95, actual queue ownership on a device or seamless audio.

For the offline picture check, set `GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR` to a fresh writable directory when running the HEVC fixture test `F1HlsFeedCaptureTest.providerParentKeepsOriginalPayloadAndSwitchesToGridAtFirstQueuedIdr` with the fixture inputs enabled. Run `python3 scripts/a401_verify_cuts.py "$GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR"` with FFmpeg installed. The check compares 144 decoded pictures for each of two source lanes and two index versions. It fails on missing files, decode errors, missing pictures or different picture hashes. The Kotlin test checks timestamps separately.

#### Candidate #15 evidence and next implementation

The device attempted 15 of 20 edits. Seven met internal timing limits, seven were slow and the 4→8 add failed during preparation. Five actions were missing. The original layout recovered. Five rebuffers totalled 13,793 ms. The three UI freezes peaked at 796 ms. These are baseline observations, not measurements of the changes below.

| Evidence and decision | Implementation and remaining check |
|---|---|
| All 92 logged groups used 16 MiB. Only 6 of 91 optional writes succeeded. | Choose 32 MiB with at least 1 GiB OS surplus and 320 MiB heap headroom, independently of speculative depth. Allow 64 MiB only for five or more sources with at least 2 GiB surplus, 448 MiB heap headroom and known noncritical archive status. Bound the tiers at 16, 24 and 48 entries. Low-memory and authorization checks remain authoritative. Compare actual reuse, retention and GC, not write count alone. |
| Five socket timeouts and one admission expiry. Median overlapping camera read 2,278 ms versus 557 ms without other reads. | Count active programme and candidate requests across captures. Limit master, playlist, initialization and video worker bursts from observed contention and buffer reserve. Below four seconds use one new worker. Reserve programme priority. After a transport failure only, a final camera retry behind an active programme probe can wait up to two admission windows, waking on progress. Ignore older socket failures after successful recovery. Measure admission, first byte and buffer loss separately. |
| Manual picker work did not always reach the media cache. | Warm metadata alone when less than six seconds remain or multiple programme reads are active. Below four seconds protect the current programme. Keep scope, freshness and receipt verification. Compare warm consumption to foreground reads, including cancellations. |
| Seventeen source cuts rejected a trailing index. | Validate one direct v0/v1 index and reconstruct local indexes from independently verified IDRs and sample timing. Preserve provider bytes. Reject ambiguous metadata, clock mixtures and invalid references. Record local reconstruction separately from generic GOP indexing. The export contains no original provider index bytes. Confirm the actual format and observed cut benefit on device. |
| Submission and main-thread delays are separate. | Wake on an accepted swap receipt, retain bounded owner checks and reject stale latch epochs. Record timestamp backsteps without conflating PTS with a monotonic latch. Track startup composition and frame-commit intervals, move glow rotation reads to drawing and keep animated lift reads out of the video parent. Suppress redundant stationary map/tower clock reads, preserving immediate seek epochs and moving cadence. |
| Thermal adaptation was disabled. | Follow the viewer's choice through severe for archive policy, preserve critical backoff and memory guards. Record thermal state and buffer before and after each action. No device-model overrides. |
| One failed switch hid independent results. | Preserve the failed row and campaign failure. Resume only from a settled playing single-decoder owner matching an independent step's expected selection. Record skipped dependencies and retain the original restoration path. Continue using F1 Live and driver onboards. |
| Compressed queue diagnostics omitted 353 events. | Merge overlapping exports and count repeat records once. Separate 482 queue refusals from playback stalls. Keep physical presentation unverified until actual display evidence exists. |

Run `python3 scripts/a401_switch_timing.py Benchmark.zip` on each export separately. Compare matched edits by direction, starting channels, readiness, quality, speed and buffer. Examine the failed row before timing successful actions. Verify actual movement, continuous sound, UI responsiveness, memory stability and recovery before closing A4-01.

#### Candidate #14 · dabc2ee · recovery and foreground priority

Three 1× runs recorded 39 of 60 actions. Only the middle run completed. Eighteen met the internal limit, 19 were slow and two failed. Keep all 21 unattempted actions in the report. Median completed addition was 8.80 s. The export contains 17 rebuffer episodes totalling 57.572 s. Fetch group median rose from 337 ms in #13 to 1,943 ms in #14. These captures cannot separate network conditions from application contention.

| Observation | Change | Device verification still required |
|---|---|---|
| Trace 20 declined the 8→4 projection at 3,737 ms of reserve. Group 460 became ready during a stall. Trace 42 also encountered a route refusal. | Permit a verified removal to hide slots without an undo extension. Delay cold retirement while starved for at most four seconds. Check temporary buffering separately before readiness checks and transfer. Keep the original programme and revalidate ownership. | Record display time separately from actual retirement. Verify the incumbent keeps playing and no obsolete selection publishes during a pause or seek. |
| The foreground reached 87 ms of buffer before a new read. | During low reserve allow up to 750 ms for replenishment before cold media preparation. Budget at most three seconds total for media admission and buffering recovery. Limit competing startup workers to two under four seconds of wall-clock reserve. No minimum sleep for a healthy player. | Check overlap and repeat rebuffer counts under comparable bandwidth. Compare camera reads with and without other source reads active at open. |
| Trace 46 lost groups 441 and 442 with four sources. | Apply bounded retry runway checks regardless of source count. Keep local groups eligible. No third transfer or relaxed cut validation. | Confirm four- and five-feed recovery and latency. |
| Both partial runs left the original layout unrestored. | Attempt bounded recovery after action failure only while the run still owns a playing session. Keep failure rows, recovery outcome and restoration evidence separate. | Verify original channels, audible programme, layout, position and one decoder. Never overwrite a user or lifecycle interruption. |
| All 56 source split rejections involved trailing boxes. | Preserve validated absolute producer timestamps after the final virtual payload. Keep unknown clocks, events and indexes on the whole-fragment path and identify their rejection separately. | Check actual box types on provider media. Earlier captures do not identify the trailing box. |
| Six paired app input attaches, detaches and releases. All 324 dequeue refusals were nonblocking, 684 detach warnings (678 free slots, six acquired) around six output destructions, 26 cancel errors at codec release, 13 callbacks after planned release time. | Guard the async latch identity, time Media3 detach and include ingress latency in display pacing. Keep one decoder, existing owner checks and the 60 Hz path. | Check surface lifecycle, timestamps and presentation on phone and TV. Warning counts do not prove physical frame loss. |
| Severe thermal status with automatic quality adaptation disabled. | Apply actual device heat to speculative work and concurrency. Keep picture quality under the user's existing policy. | Check sustained stalls, thermal levels, memory and hidden-camera retirement. |

**Cache decision.** Keep the 32 MiB ceiling. It was active for 190/193 completed fetch groups. 182/273 optional stores succeeded and 30/98 video reads were cached or joined. Sixty-three byte-limit denials at 32 MiB are a reason to improve retention. They do not show that those bytes would have been requested before expiry. Minimum JVM headroom at clear-memory admission was 300.9 MiB, already below the 320 MiB threshold for expanding the cache. With fresh playback timing, prefer closer upcoming groups over more distant speculative entries on the same network and discontinuity. Preserve demand and picker reservations. Revisit 64 MiB only with evidence of useful evicted groups under sustained safe headroom.

Run `python3 scripts/a401_switch_timing.py Benchmark.zip` on one build at a time. Device counts cover the whole export, including manual playback. The reader deduplicates overlapping log exports without treating diagnostic echoes as new system errors. Read concurrency is sampled at request start. Physical presentation and the release criteria above remain unverified.

#### Candidate #13 · 02f2a6f · still open

The first 1× replay completed 20 actions, 12 within limits. The second recorded three slow additions and failed on the fourth action. Sixteen actions were never attempted. Keep the aborted run and the seven incomplete video reads in the evidence. The two builds therefore have different workloads.

| Device evidence | #12 | #13 |
|---|---:|---:|
| Completed additions, median / max | 24, 3.156 / 11.515 s | 11, 3.213 / 5.739 s |
| Removals, median / max | 30, 28.1 / 51.6 ms | 10, 34.8 / 49.5 ms |
| Single-source retirement proven within 650 ms | 0/15 | 0/5 |
| Optional source stores accepted | 47/526 | 75/238 |
| Video cache hits + in-flight joins | 19 + 3 of 106 | 6 + 0 of 49 |
| All resource hits + joins | 225 + 3 of 448 | 103 + 0 of 217 |
| Rebuffer episodes around seeks | 2, 2.034 s total | 2, 2.090 s total |

Only 52/144 completed fetch groups reported a 32 MiB budget. Of 163 declined optional stores, 156 were at 16 MiB (125 byte limits, 27 entry limits, four duplicates). Seven were at 32 MiB, all byte limits. The higher storage acceptance did not translate into higher video reuse. Capacity and eviction changed together. Thermal status reached severe with adaptation disabled before the second run failed.

**Failure sequence.** Trace 28 attempted four to five feeds. Prefetch rejected most inputs for groups 442 and 443. The candidate lost both boundaries after 1.695 and 5.778 s respectively, with five then two video reads unfinished. No splice was armed. Preflight abandoned the edit and kept the previous selection. Network admission took only 2 and 5 ms. This does not identify why transfer slowed. All seven picker HTTP failures followed a foreground-priority cancellation for the same epoch by 3–9 ms. Count them separately from the foreground failures. Only one of ten scheduled picker jobs reported a joined stored result.

**Changes to verify.** Initialize the candidate with the active thermal policy before its first lookup. Preserve a matching authorized entry when reducing capacity. Do not promote speculative hits to foreground. Sample the playing scene after a splice. When a wide cold transfer is cancelled mid-read, reserve adequate time on the final attempt without adding a sleep, a third attempt or a second decoder. Keep adjacent fully cached groups eligible.

**Separate presentation limit.** Traces 25 and 26 hit all video inputs. Their preparation took 162 and 150 ms but arming to callback took 2.239 and 2.098 s. This includes waiting for the scheduled picture. All 56 logged single-source cut rejections used the generic BOX_LAYOUT reason. Preserve a validated top-level producer timestamp in the first virtual piece and distinguish rejection causes. The log cannot establish which box was present. Check the new reasons, actual moving frames, five-feed recovery, seek stalls, hidden-source retirement, manual and TV input, and sustained thermal behavior before closing. Preserve the original targets and count failures.

#### Candidate #12 · 72a02c8 · implementation follow-up

Three captures at 1× completed 12, 13 and 12 in-limit actions out of 20. Removals passed 30/30, re-additions 3/3, replacements 0/3 and additions 4/24. Median addition took 3.156 s. Worst took 11.515 s. Two rebuffer events of 1.129 and 0.905 seconds coincided with the final backward seeks. All 15 returns to one tile lacked proof of single-source retirement by 650 ms.

The switch event stream had 225 cache hits and three shared reads across 448 resource requests. Video alone had 19 hits and three joins out of 106. The full logs show 47 accepted and 479 rejected optional stores. These are storage decisions on already downloaded data, not 479 failed network requests. All 225 recorded non-low-memory budget samples exceeded 320 MiB heap headroom and 1 GiB available above threshold. The lowest recorded heap margin was about 327 MiB. This does not guarantee that every future sample can use the larger tier.

| Work | Implementation and safeguards | Evidence still required |
|---|---|---|
| Single-source boundaries | Allow validated free-space padding around a canonical CMAF fragment. Keep events, timing, encryption, dependency and clock checks. Report rejected source cuts separately. | Inspect CAMERA_SOURCE_CUT_REJECT and eligible cuts for the six slow two-feed transitions. No evidence yet that padding was the cause. |
| Missed boundary | Consider a later observed cut in the adjacent parent before skipping it. Reuse a verified matching cut inside the lead window. Retain final proof from both streams, ownership and deadlines. | Reproduce trace 30 without skipping a viable group or triggering unsafe claims. Compare expected media wait with callback time. |
| Video cache | At most 32 MiB and 24 entries on cool devices with both margins, otherwise 16 MiB and eight entries or less. Low memory disables reuse. Under pressure reclaim already played optional entries first for new optional stores. Record CAMERA_STORE_DECLINED reasons. | Compare downloaded bytes, cache hits, pressure, thermal and stalls. A zero rejection rate is not a release requirement. Keep the direct capture path at 16 MiB. |
| Picker | Apply the authorized short-lived snapshot policy on explicit picker selection. Separate the 4 MiB transfer ceiling from the shared cache budget. Preserve no-store, route, timing, expiry and entitlement checks. | Measure actual picker consumption and cancellations for manual and D-pad use. |
| Single survivor | Request retirement after a maximum 200 ms undo window when only one tile remains. Do not extend shorter deadlines. Keep old pictures until the replacement is ready. | Measure true retirement, bursts and rapid re-additions. An earlier request does not prove earlier retirement. |
| Seeks | Prime only the committed target through the existing bounded worker, including backward splice resets. Preserve epoch fencing, audio selection and exact seek. | Verify restoration latency and rebuffering for both paths, plus rapid consecutive seeks. |
| Benchmark | Distinguish installed, partly installed and absent incoming sources using intent evidence. Apply a 500 ms cap for fully installed incoming feeds. Absent proof stays unknown. | Installation does not prove full media readiness. Need pre-activation proof, display and audio evidence before release. |

The branch scan checked 332,838 lines in 1,809 tracked text files for relevant patterns and excluded 91 binary files. Manual review focused on switching, caching, warmup, playback, seek and measurement code. This is not a manual review of every file. BufferQueue ownership, physical presentation, sustained thermal behaviour and TV validation are still open.

#### Cache diagnosis · candidate #11 · 768fbfc

Both runs (828925299 and 829046964) completed 20 operations with 12 within limits each. Median submitted layout times were 28 ms for removal, 56 ms for re-addition, 1,853 ms for replacement and 3,215 ms for addition. No single-source return among ten met 650 ms. Four rebuffer episodes across the whole capture totalled 4,067 ms, including one before the first benchmark. Of 46 buffer checks, one waited 604 ms and the rest took at most 1 ms.

* All 215 completed group fetch reports recorded zero cached or joined lanes. The switch summaries logged 76 video reads. The old metadata instrumentation only emitted network reads, so those numbers alone cannot count metadata hits. All 109 observed playlist freshness records lacked an explicit lifetime. That does not establish the headers on every fragment.
* Previous playback reserved 16 MiB for source copies but only foreground reads could fill it. A background download could serve a simultaneous subscriber, then disappear. An identical verified playlist parse also saved no network time.
* The next candidate removes the refill wait. Optional lookahead can fill unused source slots without evicting demand. Reuse is in memory on the current authorized finite replay. For missing lifetimes only, a local snapshot lasts up to 20 seconds from response headers, without renewal on hit. No raw playlist response is served on this basis. Honor explicit expiry, no-cache, no-store, redirect, cookies, network, entitlement, clear-content and memory checks. Inspect CAMERA_SOURCE_STORE and per-role CACHE events. No new download is authorized by a snapshot.
* Traces 10 and 30 took 776 and 632 ms to arm but another 4,930 and 5,070 ms for the decoder callback. Neither had a future queued internal cut. Inspect provider single-feed packaging and presentation-time proof before claiming subsecond switches. Never infer a safe cut from cadence alone. Keep the original end-to-end limits and count every stall.

#### Fourth camera regression · candidate #10 · 5094c5e

Run 826877379 stopped with a composition failure. Two slow additions, one failed addition, 17 unattempted operations. No removal or eight-feed evidence. The following compares the opening sequence with #9 run 823163493 on the same replay. Times end at matching moving frame submission, not physical display.

| Selection | #9 | #10 | #10 observation |
|---|---:|---:|---|
| 1 → 2 | 3.036 s | 9.011 s | 4.91 s before arming, another 4.06 s awaiting the picture |
| 2 → 3 | 2.464 s | 19.705 s | Group 440 timed out. Group 441 switched at a verified internal cut at 2,542.080 s |
| 3 → 4 | 5.710 s | Failed | 10.87 s before the video probe. Groups 444 and 445 timed out after 5.76 and 10 s |

* Six rebuffer episodes on the programme totalled 26.497 s excluding startup and seek. Three overlapping the fourth request totalled 12.396 s, including recovery after the failure. The active layout's main lane took 5.67, 9.35 and 14.28 s for successive 5.76 s segments. The last two downloads could not sustain playback. No source cache hits or joined reads were reported for those groups.
* Across successful mandatory reads, median first byte rose from 213 to 999 ms and median total from 328 to 2,004 ms (1,015 vs 92 samples). Different request mixes and network conditions prevent attributing the change to one build or server. One speculative socket timeout occurred later. The internal cut worked once. This run cannot validate the previous eight-camera cancellation fix.
* Changes for the next candidate stop retired video lookahead at claim and check the buffer before metadata and the first media probe. An advancing replay keeps four seconds in reserve, eight after slow reads, with one shared eight-second maximum wait. CAMERA_REFILL reports wait and buffer separately. A first probe with a queued later cut may use the remaining parent window up to the existing ten-second cap. Continue to enforce queue checks, one retry, actual output proof and original end-to-end limits.
* Still open. Verify no competing retired reads, no rebuffer during edits, correct fourth-camera output and normal fast-link latency. Check first-cut availability after seek, exact source reuse, eight-feed cancellation, true single-source retirement, audio and physical output. Do not count an unattempted operation as passed.

#### Three complete phone runs · candidate #9 · be1c849

The capture contains 34,394 text lines in two overlapping files plus three summaries. Deduplicating identical log lines gives 33,969 distinct lines. The scripted picker used F1 Live and onboards at 1×. All three runs restored the initial selection and visual mode. All 60 operations produced a matching moving layout. The #8 selection failure did not recur. Times below end at the app's EGL submission, before physical display.

| Run | Within the existing limits | Slow | Add a second camera after returning to one | Replace an onboard | Restore at step 11 | Expand 4 → 8 |
|---|---:|---:|---:|---:|---:|---:|
| 823163493 | 12/20 | 8 | 5,774 ms | 3,760 ms | 65 ms | 9,581 ms |
| 823352219 | 12/20 | 8 | 5,739 ms | 5,674 ms | 58 ms | 5,728 ms |
| 823486235 | 11/20 | 9 | 5,755 ms | 1,794 ms | 4,753 ms | 5,701 ms |

* All 30 removals met 100 ms. Median 28 ms, exploratory pooled p95 48 ms, worst 64 ms. Feedback submission met 100 ms on 59/60 actions, with one 104 ms result. Returning to actual single-source operation is a separate gate. None of the 15 one-tile actions proved the 650 ms target. Seven observed the transition by the end of the measurement, with upper bounds of 3.76–11.97 s. Eight had no single-source observation before the next edit. The undo policy deliberately retains hidden sources for up to 8 s, or 3 s above five sources. Shortening it could trade faster retirement for slower re-additions.
* Only five of 30 additions, replacements and restorations met their respective limits. Those five reused decoded video. The three retained eight-feed restorations took 48, 39 and 45 ms. The 25 changes that required a video handoff all missed. Median time before arming was 1,457 ms and median arm to decoder callback was 1,830 ms. These distributions are separate. A cache hit while arming proves readiness at that stage only. None of the 15 scheduled picker warm-ups proved a reusable foreground hit. Six yielded no reusable entry and nine gave priority to foreground playback. Four of those cancellations surfaced as HTTP data source exceptions.
* Across 1,015 unique successful mandatory reads, median / p95 time from client request to first body byte was 213 / 962 ms. The matched HTTP request headers to response headers interval was 181 / 762 ms. Full read and close took 328 / 1,079 ms. These client observations include delivery and network effects, span different resources and include ordinary playback. They cannot isolate origin server processing time. Never sum parallel lanes.
* During the worst 4 → 8 change, group 449 had eight video reads of 398–949 ms running concurrently. Fetch took 971 ms, composition 65 ms and verification 5 ms. The first prepared group was ready about 3.24 s into the action. Media3 cancelled the same 2,588,160–2,590,080 ms continuation 60 times. The app later prepared group 450, armed at 6.40 s and submitted the first matching moving layout at 9.58 s. Playback logged buffering for 12 ms and the audio position started again. Across the 60 edits there was one disruption signal, 57 with no disruption event and two with insufficient sink progress. No action reported an audio underrun or sink error. Actual sound remains unverified.
* There were also 708 producer ownership warning lines, eight distinct dead-thread lines and nine skipped-frame warnings. These are log observations, not separate proven playback failures. Track them with A4-02. No recorded fatal exception or ANR was found.

**Changes for the next candidate.** Sixteen single-camera preparations exposed zero cut points. All 11 single-camera samples with detailed inspection had two candidate internal IDRs. The original source packaging differs from the grid writer. Build virtual chunks over the original validated payload, retaining exact sample ranges, timestamps and track identity. Reject unsafe clocks, non-IDR sync pictures and unsupported metadata. Preserve whole-parent playback when proof is missing. Recover indexing after a clipped seek. Require the exact unread queue boundary and predecessor before cancelling a tail. Yield at most once per arm. On an unclaimed miss, try a strictly later matching IDR in the same pinned parent before requesting another group. Preserve single-decoder ownership, quality, the existing rearm count and all deadlines.

**New evidence.** In each A4-01 switch row, `switchTiming` records client reads by resource, opaque request ID, video group and lane, with overlapping times relative to selection intent. Header wait is present only for matched OkHttp callbacks. The read duration includes retries, with request details for the final attempt. A reused or joined fragment carries its own source and wait time. The group records fetch wall time, composition, verification and verified piece starts. Each arm records the selected boundary, queued cuts and expected clock wait. Compare the last arm with the matching codec and moving-layout timestamps. Missing observations are unknown. Counts are bounded and overflow is reported. The snapshot distinguishes incoming cameras already installed at intent from later cache hits. Projection reports its remaining undo budget. The retirement log links the actual wait to the selection. Authorization, URIs and video bytes stay out of this trace.

**Feasibility under the original #9 thresholds.** At 1× with uniformly phased clicks, safe IDRs 1.92 s apart give a p95 of 1.824 s just to reach the next IDR, even if preparation and decoder lead were free. A 350 ms lead raises that example to 2.174 s before any additional preparation. This model is conditional on cadence and click phase. Achieving 500 ms for prepared switches and 1.5 s for cold single additions at p95 requires already advancing authorized cameras, more frequent independently decodable access points, or another way to make the new picture available sooner. The revised release targets above apply to future qualification.

Reproduce the comparison with `python3 scripts/a401_switch_timing.py Benchmark.zip --cadence-ms 1920`. On #9 all 25 handoffs reached the moving-layout submission within 40 ms of the offset predicted from the selected presentation timestamp and the intent playhead. The optional model uses the actual tap positions but assumes zero preparation time, uniformly spaced verified cuts starting at media time zero, the existing 350 ms lead, and no display cost. Under those assumptions just 4 of 10 two-feed handoffs have a cut inside 1.5 s. This is a timing illustration. It confers no benchmark credit.

#### Restoring the last hidden camera · candidate #8 · run 820381578

The 9,264-line log and benchmark report match commit `4edbb3c`. Of 20 planned edits, six met their internal limits, five were slow, one failed and eight never ran. The original selection was not restored. The measurements below end at the first matching moving layout submitted to EGL. Physical display and audible continuity remain unverified.

| Action | Measured result |
|---|---|
| Add feeds up to five | 3,048 / 2,475 / 1,853 / 2,740 ms |
| Close four tiles | 29 / 26 / 30 / 20 ms |
| Add 1009, replace with 1016 | 5,734 / 5,725 ms |
| Hide 1016 | 29 ms |
| Show 1016 again | Failed after about 6.5 s |

The four-to-five transition completed. No joined master or segment transfer was logged, so this trace cannot attribute the improvement to request sharing. The failure on `A4_READD_11` had a different cause.

1. Lines 8143–8152 show a 5,710 ms buffer, a 1,000 ms retirement window and one visible tile in a two-source decoder. The picker recognized 1016 as still decoded at line 8179.
2. Apply arrived 1,067 ms after removal. The existing offer was available immediately. The buffer had recovered to 16,159 ms. Line 8310 shows that expiry disallowed the layout edit even though retirement had not replaced the decoder.
3. The player prepared the same 1080p programme and 540p onboard again. Group 449 was ready. Lines 8627–8643 show a refusal of the unchanged selection before a video switch could be armed.

**Correction.** Revalidate the current owner, installed camera identities, authorized offers and renditions before deciding whether to keep any hidden sources. Showing every remaining hidden camera needs no further retention. Cancel the pending retirement in the same layout update. Whenever a camera stays hidden, the existing buffer, thermal and nonrenewable deadline rules still apply. A replaced owner or changed offer cannot use the old picture. Keep the unchanged-selection guard in the video switch path and the original one-second benchmark dwell.

**Regression checks.** Replay the recorded expiry and activation times, including the exact boundary, changed quality, retired tiles and a subsequent removal. Exercise all 247 nonempty onboard subsets across two to eight installed sources before and after expiry. On device, expect a projected restoration of 1016 with advancing frames, no second preparation of the same pair and eventual retirement after the next removal. Require all 20 steps and restoration before scoring a complete run.

**Separate findings.** Startup recorded three main-thread delays of 995, 975 and 712 ms. Buffer ownership and dead-handler warnings remain under A4-02. No crash, HTTP 5xx or media timeout was recorded for the failed selection. Keep the five latency misses in the results.

#### Five-feed preflight on 1.0.2486 · candidate 7 · device qualification open

The 7,998-line device capture for run 818026053 shows the initial three manual closes reflowed in 112, 52 and 48 ms. Their control feedback submissions took 239, 130 and 92 ms. All three hidden sources retired before the scripted replay ladder began. The scripted test stopped on action four and did not restore the original view. The measurements below are time to moving EGL submission, not physical display measurements.

| Requested feeds | From intent to first media read | From intent to motion | Camera preparation |
|---|---:|---:|---|
| 2 | 2.28 s | 8.80 s | 437 ready |
| 3 | 5.23 s | 17.80 s | 439 missed, 441 ready |
| 4 | 3.70 s | 16.61 s | 442 missed, 444 ready |
| 5 | 5.70 s | Failed after 16.25 s | 445 missed, 447 timed out with two reads outstanding |

The four actions recorded 68 fragment misses and zero hits. There were 25 verified playlist parse reuses and 40 missing-lifetime observations. The picker cancelled its first requests at 863, 677, 863 and 854 ms before headers arrived. A parse reuse still requires new bytes. The active four-feed scene and the five-feed candidate both fetched group 447. The incumbent finished at 20:09:53.865 while the replacement was still loading. The capture omits request URLs and headers, so it cannot establish the exact number of requests eligible to join. All five candidate lanes entered the read path. Lanes 0 and 4 were still in progress when the 7,588 ms timer expired. The original decoder continued rendering after the failure.

Candidate behavior and checks

* At Apply, let the exact selected foreground reader join an outstanding picker master request. Skip further speculative work on that request. A failed, redirected, expired or disallowed response goes back to foreground validation.
* Let a replacement join an in-progress clear segment transfer when account, network, source label, URI, range, initialization digest, programme time and discontinuity match. Verify the bytes independently. A missing lifetime permits only simultaneous delivery. No stored media hit is recorded. Check PICKER_MASTER_JOINED and CAMERA_JOINED_TRANSFER alongside sourceJoinedReads, actual request counts and bytes.
* Use recent cold read time to avoid an internal cut that is already too close. On the final attempt allow a later eligible cut in the same group inside the ten-second cap. The renderer still checks both streams and the unread queue before switching. Throttle optional prefetch using buffered surplus over four seconds. Leave mandatory reads independent.
* The trace also includes 228 detach and 12 cancel ownership messages, and eight MediaCodec dead-handler warnings at startup and teardown. Track these separately under A4-02. No app crash or ANR was logged.

Local regression run with HEVC and tiled HEVC fixtures enabled passed 233 targeted tests with zero skips. In `fifthFeedNeedsOnlyOneNewSegmentWhileFourMatchingReadsAreActive`, four simulated publishers supplied exact matching in-progress transfers. The five-feed session requested only the fifth segment over the test network and produced a nonempty composition. Separate picker cases checked one request for a simultaneous match and two for a no-store response. This establishes the eligible case. The actual provider match rate and time saved remain unknown.

Release remains conditional on two complete replays with restoration, per-class sample counts, latency targets, audio continuity and physical presentation. A successful build or synthetic fixture alone cannot close these gates.

#### Camera switching checkpoint · d50ff75 device evidence · open

Four reports and 16,504 log lines cover replay 1000010464. The three scheduled runs attempted 12 of 60 edits. Three rapid closes met the internal limit, six adds were slow and three actions were unverified. No run confirmed restoration. A fourth run closed before scheduling. Timings below measure advancing EGL submissions. They cannot certify what reached the display or the speakers.

| Run | Completed adds in seconds | Stop and interpretation |
|---|---|---|
| 814375916 | — | Selection refused while retirement of four hidden sources overlapped setup. One visible feed alone was insufficient evidence of readiness. |
| 814392082 | 8.816, 2.473, 3.731, 6.599 | Close submissions took 32, 29, 24 and 33 ms. The fourth did not qualify. Group 445 moved during preflight and the graph failed to settle. The log omits the new group number, so a newly queued earlier cut is a regression case to test, not a confirmed cause. |
| 814544384 | — | Playback closed before any scheduled action. The reason is unknown. |
| 814614391 | 14.558, 14.724 | Both 441 and 442 moved during ADD 2. The two successful adds spent 12.77 and 13.30 seconds reaching arm. The failure reached the trace as playback stopped. |

**Candidate changes**

* Fence setup and final restoration on single-source readiness. Keep rapid re-add intervals and unchanged F1 Live plus onboard selections. Report the upper bound to first observed single-source readiness separately from layout latency. Stop a failed retirement promptly.
* Keep a pending parent stable when the queue learns about earlier cuts. Exclude expired cuts using the same playback lead at startup and handoff. On a cold retry use the observed playback advance to budget a forward move. A ready local group keeps priority. The attempt count, claim checks and output deadline remain in force. A forward move can cost another group of waiting.
* Warm the parent that contains an available queued internal cut. Track its join deadline separately from the parent start. A short-lived, verified fragment can be useful even when the foreground must fetch metadata again. Keep the receipt, network, account, identity, encryption, expiry and memory checks. Speculative writes must leave demand entries intact.
* Four picker warm-ups returned no reusable entry and two reported HTTP read exceptions after foreground cancellation. One other attempt lacked buffer headroom. Those outcomes do not establish whether the provider supplied a cacheable fragment. Check actual consumption and network bytes before crediting a gain.
**Local verification** — 180 targeted Android unit and Robolectric tests passed with both independent and tiled HEVC fixtures enabled, zero skipped. Coverage includes advancing playback during a read, earlier queued cuts, prepared versus cold retries, one-use media transfer after metadata revalidation, cache pressure and selection transitions. Three branding checks passed separately.

**Still required** — Repeat the complete sequence on hardware and verify actual source retirement, restoration, audio continuity, physical presentation and independent latency distributions under the criteria above. Cover host and programme removal, pinned quality, custom layouts, remote and map input, thermal pressure, re-add, seek and route interruption. Inspect the eight dead-thread lines and one retrograde timestamp under A4-02. No causal link to the two preflight failures is established.

#### S22 Ultra #1234 · dd8e57f4 · regression, still open

The three reports cover 43 of 60 planned edits. Content 1000010453 passed 13/20 internal motion limits. 1000010442 stopped on the fourth feed with two slow edits, one unverified and 17 unattempted, without restoring the original selection. 1000010464 passed 12/20, down from 14/20. On that replay restoring eight improved from 5,572 to 70 ms while replacement regressed from 41 to 3,783 ms. Different start positions, buffer state and thermal conditions prevent attributing the change to one cause. The two logs include 12 internal claims among 23 total camera queue claims across all activity. An internal claim alone does not establish timely presentation.

At 11:37:36.564 the player armed group 176 while the incumbent loader was busy with group 180 until 11:37:37.366. The replacement never claimed 176. Its retry of 177 lost eligibility after 1,575 ms. The existing three cameras continued advancing. Code review found two gaps. The index load was outside the queue cancellation path, and the deadline watcher required a replacement index while that index was still being produced. The logs do not identify every load subclass.

* Allow a later index load to yield once for an unread queued target with its prefix intact. Keep an in-flight read eligible while a later incumbent cut remains possible. Only claim after matching replacement validation. Permit one further forward preparation within the original retry timeout when the clock advances.
* Use available whole seconds of buffered surplus for short undo windows. Keep the four-second reserve, thermal cutoff and fixed expiration. Record CAMERA_UNDO_WINDOW for admission decisions. No changes to benchmark limits or selection.
* Verify 176/177 recovery on a phone, all 20 actions per replay, original selection restoration, cold additions, thermal behavior and true presentation separately. Follow up the four failed picker HTTP warm-ups, late codec callbacks and queue pressure. Neither a local test nor a signed artifact closes A4-01.

#### S22 Ultra #1233 · 31a821ad · two replays

Both scripted F1 Live and driver-only runs restored the selection and recorded moving EGL submissions for all 20 edits. Each passed 14 timing checks. The switch to an already installed driver took 41 and 32 ms (previously 6,076 ms). The retained four-feed selection took 30 and 26 ms. All tile and batch removals reached motion in 17–51 ms. This measures the layout, not completed source retirement. Feedback submission peaked at 100.16 ms, above the 100 ms limit. Physical input, screen presentation and prepared-at-activation status remain unverified.

| Slow action | 1000010464 ms | 1000010442 ms |
|---|---:|---:|
| ADD 0 | 3113 | 3812 |
| ADD 1 | 6288 | 5098 |
| ADD 2 | 5658 | 5104 |
| ADD 3 | 4678 | 5099 |
| ADD 14 | 4662 | 7374 |
| ADD 18 | 5572 | 5584 |

The six slow edits per run spent 0.84–2.64 s reaching arm and another 2.04–5.28 s waiting for the codec callback. The final prepared lease was cached. A cache hit at handoff cannot eliminate earlier preparation or make the decoder switch inside a queued chunk. The sampled sources showed two internal IDR candidates per parent. That observation alone cannot authorize a cut.

#### Next phone candidate · qualification pending

* Split eligible clear archive video into independently queued Media3 chunks using the existing decoder, static manifest and parent cache. Inspect the actual emitted sample table, IDRs across tiles, timestamps and extents. Keep the original path for unsupported formats and clipped seeks. No extra preview stream or new provider range requests.
* Prepare against queued entry points at 1×. A later valid cut in the same parent can reuse preparation. Require the corresponding replacement timestamp and the exact surviving queue prefix before claim. Media3 checks renderer read position before discard. Require contiguous complete delivery by identity and epoch for cache retirement. A suffix cannot count as a complete read.
* Allow 6–8 installed cameras to use a three-second nonrenewable undo window with four seconds of buffer reserve and the existing thermal, playback, authorization and rendition checks. Reapply the installed atlas policy to inherited heights only. Hidden cameras still cost resources and do not count as actual single-source retirement.
* Inspect CAMERA_GOP_INDEX, CAMERA_QUEUE_CLAIM and CAMERA_UNDO_RETIRE against the action trace. An internal claim must have a matching moving replacement. Compare all six misses above, include cold starts, retained cases, audio gaps, decoder ownership, queue warnings and post-burst retirement. Keep the original limits, F1 Live and onboard-only selection. No claim of faster phone playback from host tests. Verify physical touch, TV remote, continuity and the sample counts in the release criteria before closure.


**Build #1232 on S22 Ultra.** The F1 Live plus driver-only campaign completed all 20 actions and restored the original selection. All ten removals met 100 ms to moving EGL submission (27–62 ms). Both decoded camera re-adds succeeded (21 and 59 ms, restored=1, one decoder). These were scripted actions. The earlier manual 7.1 s undo interval, physical presentation and idle expiry remain unverified. Eight changes missed their limits (3.15–6.29 s). The 8→4 and 8→1 removals showed surviving motion within 53 ms but the full actions took 5.74 and 5.68 s. Keep retirement latency open. Feedback submission was within 100 ms on 16 actions, late on three and missing on one. No action reported an audio underrun. There were 113 nonblocking queue refusals in action intervals, plus 122 detach and three cancel ownership warnings near teardown. No timed dequeues in those intervals.

A4_REPLACE_9 requested 1016 in place of 1009 while the five-source picture still contained both. The one-for-one switch path skipped the existing projection and waited for group 445. Attempt exact reuse after the authorization and publication checks, preserving the outgoing slot and incoming source identity. Verify restored=1 without another camera handoff. All eight slow changes reached motion within 55 ms of their chosen video boundary. Continue investigating earlier aligned random access for new cameras. The four speculative warm-ups returned no reusable entry. The cache reused 65 verified parses but recorded 125 playlist misses with missing lifetime. Keep A4-01 open.

**Adaptive camera undo after #1230, initial device evidence above.** The manual 8.597 s addition was a re-add of channel 1016. It arrived 7.107 s after the first of three closes. The outgoing single-feed handoff had already armed group 472, and published 2.84 s after Apply. The new handoff used group 473, another 5.76 s later. Avoid that pair of splices on eligible buffered replays. Keep the current clear decoder and restore only an identical authorized source and rendition with the original tile binding. Permit one non-renewing eight-second window for 2–5 sources at normal speed, with four seconds of buffer in reserve. Defer optional reads and request compaction on expiry or lost headroom when ownership is safe. A pause or transfer can delay cleanup. Required reads and hidden decoding may continue during the window. Measure bytes, thermal effects and actual release before closing 01b.

Verify A25_PROJECTED_CLEAR_SELECTION restored=1 and correlated motion for a repeated camera. Verify CAMERA_UNDO_RETIRE and the reduced source graph when there is no undo. A new camera or a changed offer must take the ordinary path. For cold additions, the observed 5.76 s group spacing still exceeds the target. Inspect aligned independent access points inside the current group and the decoder's unread horizon before enabling earlier handoff. Never substitute a still frame for motion.

**Build #1230 on S22 Ultra.** Both 20-step runs passed the initial seek and four additions. Both stopped at A4_TILE_4 with ATLAS_IDENTITY_MISMATCH. Each left 15 steps unattempted and did not restore the original selection. Moving EGL submissions took 3.01–3.03, 6.29–6.32, 5.66–5.67 and 4.62–4.68 seconds respectively. Both first removals produced motion in 31–35 ms while four tiles remained on a five-source decoder graph. The runner now checks the exact pre-close owner, survivors, submitted scene and generation during that transition. Do not count those old removals as passes.

All eight picker warm-ups returned no reusable entry. The second run ended with 167 lifetime missing-freshness observations and 87 verified parse reuses. Permit picker parsing work to be reused only against a freshly fetched identical finite response in the same scope. This does not skip a network read. For the manual addition, 8.60 s to motion included 3.34 s before startup preparation began and about 4.6 s after arming. Compare the same camera and replay position before claiming parity. Prioritize earlier preparation and independently decodable entry points while protecting programme continuity. Track the 1.22 s main-thread stall, buffer ownership warnings and late codec messages separately. A4-01 remains open.

**Build #1229 on S22 Ultra.** All three runs stopped at the configuration guard. Two entered the first addition and one stopped during the seek. No full campaign passed. Ordinary selection was detached by the runner and rebound by the viewer. A4 now keeps that owner and compares manual selection settings. Interrupted rows retain matching timing evidence without scoring it. Unattempted steps are separate.

Both F1 Live plus onboard additions missed 1.5 s. From handler to moving EGL submission they took 8,772 and 8,833 ms. A manual tile removal took 33 ms. These are internal submissions, with physical presentation still unverified. Both promotions cancelled a pending read after 200 ms. For a progressing 1× adaptive pair with the same upcoming group, allow up to 600 ms total for metadata while reserving 2 s of foreground time plus the 350 ms queue lead for any extension. Only completed media can advance the probe. Check cache consumption, group opening and actual motion together before claiming an improvement. A later random access boundary can still dominate. Keep the full F1 Live and driver-only run, latency and continuity gates open.

Build #1227 recorded 12 scripted changes, five manual picker actions and seven tile closes. All 24 traces lacked correlated presentation observations. Both routes used TextureView. The automated 1→2 action replaced the source using channel 1025 at 1080p while the manual action spliced 1009 at 540p into the playing programme. The 2.86 s decoder frame and 8.79 s splice callback measured different endpoints. Neither establishes visible latency.

**How to run.** Enable diagnostic logging, select an F1 Live replay of at least two minutes at 1× as the only audible feed, wait for session timing, and use local single-decoder Rust stitching with an unmodified Grid, Main + strip or TV layout. Open **Layout → Diagnostics → Run A4-01 feed switching test**. The original playback position is restored on normal completion. Stopping can leave the current selection active.

* A4 keeps F1 Live and selects unique driver onboards only. No International, map, tracker or data feeds. The catalogue must identify a driver by racing number. Unavailable feed counts are reported. No fallback to a default broadcast when F1 Live is missing.
* On replay 1000010464 with 1033 as F1 Live, the test seeks ahead of the captured first activation, then targets the recorded playback positions for 1009, 1016, 1011 and 1005. It closes 1011, 1016, 1005 and 1009 with target intervals of 861, 949 and 722 ms, waiting for each logical close before proceeding. Slow actions are never rewound to improve the comparison. Other catalogues use the same sequence up to the permitted number of drivers. The original add, replace, re-add and bulk scenarios follow, up to eight total feeds.
* The benchmark retains the user’s saved quality settings. Compare requested IDs, actual heights, recorded position deltas and quality matches before comparing results. Scripted Apply and tile close invoke the production handlers while the benchmark lock still guards external changes. A4 opts out of the comparative suites’ special playback routing.
* For clear TextureView, only successful swaps with the attached owner, matching frame format, atlas, window identities and advancing timestamps count. The first matching layout and the first frame of a confirmed moving pair are separate. Neither constitutes physical presentation. Direct codec callbacks cannot qualify motion.
* For a 1× two-source adaptive startup, attempt the nearer boundary with at least 1.5 s of preparation time after the existing 350 ms queue lead. The complete-cache hint, clock checks, lease checks and bounded retry remain in place. The trace 17 fixture reaches group 436 instead of 437 when preparation takes 771 ms. It advances to 437 if the first attempt misses its window. A group is 5.76 s in this fixture. Device savings are unknown.
* On eligible auxiliary removal, keep the playing adaptive host, bind remaining window identities before graph retirement and reflow automatic layouts immediately. Ownership changes and in-flight handoffs still use the guarded path. Detach the frame metadata listener during release and ignore callbacks reaching retired owners.

**Report.** Inspect `Download/Pitwall/Benchmark/PlanR/pitwall-plan-r-<run>-a401-summary.json`. Read `switches` with `actions`, including feedback submission, first matching layout, motion, preparation, arm/open/callback timing, programme continuity, decoder lifecycle, BufferQueue mode and dead-handler log counts. Log ingestion intervals cannot attribute a warning to a specific codec. Missing evidence remains unverified. A 500 ms comparison does not establish pre-action media availability.

**Remaining gates.** Verify on hardware that TextureView receipts arrive and that visible motion, input response, audible continuity and retirement meet the limits. Confirm platform callback warnings and buffer pressure independently. Further work includes pre-activation readiness classification, sustained repeat distributions, host and audio-owner removal, direct-surface evidence, map and remote input coverage. A single scripted run cannot close these items.

### 01a · Find the lost seconds

1. Start with [737 timed changes](A21_TO_A31_QUEUE.csv). Of these, 726 retained a prepared group. In 655332180, 34/34 hit, median intent to arm was 2.259 s, arm to codec callback 3.509 s, total 5.615 s. Selection 37 opened at 1.826 s and got its callback at 7.762 s. Reproduce this and the 2442 outlier. A callback is not physical display and this interval alone does not diagnose BufferQueue.
2. Extend SelectionPresentationTrace and PlanA31PickerInput with one operation ID, route, generation and monotonic clock. Record **down**, **handler acceptance/rejection**, **first presented acknowledgement**, **first correct advancing feed** separately. Record release, gesture arbitration, user confirmation, UI callback, application submission, presentation evidence, next motion and last removed-resource release. For removal measure disappearance and surviving motion. Count canceled gestures, ignored taps, repeats, held keys and supersession. Separate Android dispatch from physical touch. Use independent high-frame-rate picture and sound evidence where needed. Mark missing evidence unknown.
3. Trace authorization, playlist, first/last required bytes, cache type, worker wait, composition, chosen group and first usable frame, arm, claim, open, last irreversible sample, decode input/output, texture latch, EGL submission, presented timestamp and audio clock. Record queue depth in time, upcoming group boundaries, skipped opportunities and reasons. Measure against the advancing programme clock including playback speed. Avoid adding overlapping stages.
4. Replay identical inputs with controlled group durations, tap phase just before/after boundaries, network delay, cache state and queue depth. Separate deliberate playback lead, late preparation, blocked I/O, decoder starvation, callback delay and display backpressure. Compare current scheduling against the earliest safe legal boundary with the same pixels. First deliverable is a failing regression fixture, followed by the repair and trace comparison.

### 01b · Make removal immediate

* Start in AppState.removeSelected, projectFiniteArchiveSelection and RetainedArchiveProjection. The current fast path excludes removal of the host and has layout, playback and ownership guards. Record each rejection. Separate logical layout ownership from decoder ownership so an eligible survivor can become visible without waiting for graph retirement. Keep guarded fallback for unsupported routes.
* Apply the new crop, layout, input regions, accessibility tree and D-pad focus atomically at the next valid frame. Preserve custom sizes, locks, orientation and saved arrangements. Transfer programme ownership explicitly when necessary, retaining language, mute, track choice and captions. Test host, audio owner, last auxiliary, rapid undo and removing the final feed.
* Stop obsolete requests immediately, retain only in-use resources to a safe fence, shrink the actual composed canvas and release old slots at the next legal transition. Bound and measure lifetime, bytes and decoder count after removal. Prove the removed feed stops fetching and composing. Hiding a tile indefinitely fails.

### 01c · Accelerate additions and replacements

* Use the existing picker intent to prepare only likely, authorized choices while the race plays. Coalesce identical requests. Reuse eligible manifests, initialization, prevalidated inputs and the exact group lease. Never start another decoder. Cap bytes, concurrency, CPU and time, abandon stale choices and suspend speculation under buffer, memory or thermal pressure.
* HevcArchiveVodSession.unopenedVideoGroup currently uses segmentAt(position + speed-adjusted lead) + 1 on the adaptive path. ArchiveCameraChange uses a 350 ms base lead. Check whether this, the minimum group or already-read samples skip a usable boundary. Compare with measured codec setup and real unread headroom. Keep safety margins for parameter sets. Do not blindly set the lead to zero.
* Separate deep network buffering from the shorter decoder submission horizon. Preserve compressed bytes while switching only unread samples at the earliest mutually decodable, timestamp-aligned random access point. Inspect valid subsegment access points where available. Never split dependent frames or manufacture access points. Keep the current group when preparation is late, bound re-arming and report the actual wait. Where source spacing exceeds the goal, report that floor and retain the unmet goal.
* Use existing reserved capacity only where format, geometry and device limits permit. Reveal an already present source only after revalidating the exact offer, quality and clock. For a new source switch mappings with the matching frame, preserve the existing surface and playback clock, and verify two advancing samples per requested feed. Coalesce rapid intent to the latest desired set. Immediately roll back unclaimed work. Fence claimed work to completion or a bounded safe recovery. Never let old callbacks publish into a new selection.
* Cover 1↔2, 1↔4, 4↔8, 1↔8, five feeds, same-count replacement, bulk changes, rapid add/remove/re-add, rewind, seek during change, 1080→540→original, explicit pins, network changes, pause, PiP and rotation. Extend ArchiveCameraChangeTest, ArchiveVideoSpliceTest and RetainedArchiveProjectionTest with actual media fixtures and injected faults before and after claim. Verify the real UI and automation call the same production paths.

## A4-02 · BufferQueue, decoder lifetime and playback recovery

Treat as part of the first playback milestone. Latest evidence has 564 zero-wait messages, 3,334 producer-slot messages, 38 dead-thread lines and four retrograde lines, with zero timed dequeues observed in 64 bounded actions. Match by PID, producer, slot, codec, handler, surface and generation. Separate platform noise, repeated stack lines, legitimate nonblocking refusal, saturation and timed failure.

* Extend SceneBufferQueueEvidence, PlanA31Retirement and the queue analysis scripts. Track acquire, queue, cancel, release, swap, return and reconnect. Enforce one valid owner and exactly one terminal action per buffer. Bound outstanding work. Drain accepted callbacks, unregister listeners, invalidate stale generations and release resources before stopping their thread. Never use a retired surface. A process-wide zero alone cannot establish correct retirement.
* Separate media PTS, decoder ordering, monotonic render time and seek epochs. Investigate backward timestamps, wrap, unit conversion, B-frame ordering and discontinuities. Fix the responsible clock or generation. Do not mask errors by clamping all timestamps.
* Stress rapid changes, surface loss, rotation, sleep/wake, background, PiP, invalid streams and teardown. Reproduce the earlier transition timeout and ART pending-exception failure. Validate JNI error handling. Require zero attributable invalid slot use, double releases, dead-handler posts, unexplained timestamp reversals, stale publications, leaks, crashes, ANRs or persistent queue stalls. Classify unresolved warnings explicitly. Never suppress logs to pass.

## A4-03 · Cache, network and archive availability

1. Separate prepared media hits, validated HTTP reuse, index lookup and exact-body parsing. Record bytes, expiry, avoided requests, CPU saved, eviction, copy counts, pin duration and memory cost for cold, warm and expired cases. Preserve fresh authorization, network and account boundaries, protection and cache directives. Test changed bytes at the same URI, signed URL rotation, cancellation, memory trim and logout. No tokens, keys or signed URLs in exports.
2. Check the 1.0.2452 parse path in FiniteArchiveMetadataReuse and F1HlsFeedCapture against identical and changed responses. Verify native store, read, consumption and retirement on the intended action. A verified refetch can save parsing only. None of 47 historical payload rows qualified. Keep the provider comparison unavailable when no freshness is offered. Use controlled fixtures for correctness, retry the provider only when eligible. Never substitute a fixture or parsing hit for a network hit.
3. Reproduce segment 853 with eight-second header stalls, two-second admission expiry, interrupted reads, 404/500, token refresh and a draining incumbent. Reserve demand capacity for audio and current video before changes and prefetch. Budget admission and retries together against real buffer health. Deduplicate origin requests, cancel abandoned bodies and release permits exactly once. Preserve the previous selection, clear failed publication fences and support explicit retry. Exercise Wi-Fi loss and recovery without retry loops.
4. Separate video authorization from map and tower metadata. Verify exact season, content, session, UTC range, offset, timing source and circuit match. Preserve useful independent panel data, reject stale cross-race snapshots and retry only transient failures. Distinguish provider absence, bad session mapping, parse failure and rendering failure. Cover available 2021 races, Imola, Abu Dhabi, Spa, wet sessions and older archive formats.

## A4-04 · Imola and legacy single-decoder playback

Goal is one Media3 player and one active video decoder even for Imola 2021. Reproduce content 1000003917, International 1025, Hamilton 1006 and the two recorded four-feed combinations. Preserve the guarded authorized fallback after ACN_1005 / ACN_1006. Check that the returned channel is exactly the requested one.

* Inventory authorized common HEVC renditions first. Check dimensions, codec initialization, protection, independent frame cadence, clocks and adaptive device limits. Reuse the single-decoder path when eligible.
* AppState initially chooses ARCHIVE_AVC_COMPATIBILITY for qualifying AVC-only offers. Investigate provider-composed output or a standards-compliant AVC composition feasibility test on clear fixtures. Require independent decode, pixel, timestamp, quality, power and hardware compatibility proof. Arbitrary independent AVC streams cannot simply be concatenated into one decodable picture.
* Measure actual simultaneous players and decoder instances through start, add, remove, seek and teardown, including hidden or software decoding. Test sustained two- and four-feed motion, synchronization, commentary, subtitles and quality. If no safe single-decoder path exists, retain working compatibility, disclose the exact reason and leave this goal open. No DRM bypass, silent feature loss or unmeasured transcoding.

### Legacy AVC evidence after 24f3199

The December 16 Imola log for content 1000003917 shows ACN_1005 followed by ACN_1006 on International. The fallback reported one HLS URL. The selected video on channel 1025 was `avc1.4D402A`, 1920 × 1080 at 50 fps. This identifies one selected Main Profile stream. The log supplies neither a complete rendition inventory nor the slice and motion data for all cameras.

The local replay selector now inherits the parent channel and licence for named offers, invalidates a previous AVC decision when the alternative list changes, and checks the second authorized alternative when the first has an unsupported ladder. A transport failure cannot trigger another alternative. None of these changes can create a missing rendition.

Run `python3 scripts/a4_avc_slices.py` with FFmpeg, x264 and ffprobe. The experiment builds one taller AVC picture from equal-width slices, changes the first macroblock address, and restores byte alignment for CABAC. Input decodes serve only as pixel references. The combined stream is decoded once. The generated sources are 128 × 96, uncropped, with matching headers and deblocking disabled.

| Synthetic input | Observation |
|---|---|
| Baseline at 25 fps and Main at 50 fps, all IDR, two and four cameras each | All 100 output pictures across four runs matched every plane. Frame dimensions and synthetic presentation times matched. No re-encoding. |
| Baseline with inter-picture prediction, two cameras | Frame one matched. Later output differed by 189 bytes on the local encoder and decoder. The exact count can vary. The IDR-only experiment rejects this input. |

Prediction can refer beyond the old edge of a camera into the neighbouring band. Real inputs can also have cropped macroblock rows, different reference histories, and filtering across slice boundaries. The positive fixtures prove only a restricted bitstream transformation. They do not qualify an Android decoder, a provider timeline, or an Imola stream. Keep the experiment offline. The single-decoder goal remains open on independent AVC until a compatible provider offer or a verified general composition path exists.

### Temporal AVC experiment after 7d3e86c

The predictive corruption above belongs to spatial stacking. A second experiment keeps each frame at its original dimensions and interleaves complete frames from each camera. One decoder keeps one reference per camera. Only the first picture of each group resets the decoder. Each predictive picture explicitly selects its own camera’s previous picture, including when the frame number wraps. The experiment preserves the coded picture payload, rebuilds CABAC alignment when needed, and updates the reference capacity and time base.

Run `python3 scripts/a4_avc_temporal.py` for the generated controls. FFmpeg decoded one combined track per case. Reference decodes were used separately to compare the SHA-256 of every YUV picture. Each lane contributes 50 pictures across two groups. The verifier checks every synthetic presentation timestamp and the order of all lanes.

| Input at 50 fps per lane | Two cameras | Four cameras |
|---|---:|---:|
| Baseline 128 × 96 | 100 matched | 200 matched |
| Main 128 × 96 | 100 matched | 200 matched |
| Main 1280 × 720 | 100 matched | 200 matched |
| Main 1920 × 1080 | 100 matched | 200 matched |

The 720p50 control uses Main level 3.2 per camera. Combined 100 and 200 fps require 360,000 and 720,000 macroblocks/s respectively. A mixed 1080p50 and 720p50 pair is rejected before producing any combined track.

The candidate workflow generates the small Main fixtures and independent reference hashes in the instrumentation assets directory. The A4 phone and TV runner requires six `AvcTemporalDecoderAndroidTest` cases. Each multiplex uses one Android decoder, verifies per-lane YUV planes and timestamps, and releases all output buffers. No real-time playback or GPU presentation claim follows from these checks.

**Production boundary.** The original I/P experiment accepts only controlled equal-size, aligned, progressive I/P sources with one reference, known parameter sets and no weighted prediction. The provider log does not establish these properties. B pictures, multiple references, independent keyframe intervals, different resolutions, encryption and discontinuities need separate handling. Two 1080p50 inputs require 816,000 macroblocks/s and four require 1,632,000. A decoder admitting a single 1080p50 stream need not admit either aggregate. Android still needs a verified stream admission path and presentation of complete synchronized camera groups without dropped, stale or mixed frames. The current HEVC surface expects the entire layout in one picture. Do not send the temporal track to it. Keep the experiment out of the application APK and preserve ordinary fallback.

### Rust AVC reorder experiment after build 39

Run `python3 scripts/a4_avc_ipb.py` with rustc, x264 and FFmpeg. The Rust
slice transform interleaves reference lists and picture order across two, three
or four generated Main streams. Rust parses the source parameter sets and
writes the combined timing and reference limits. The host harness checks the
output headers against an independent implementation and compares each
decoded picture with its original camera. Rust handles byte escaping,
camera order and output timestamps. A failed camera leaves the entire group
unpublished and the decode index unchanged. Controls
cover two references, one reordered picture, progressive closed 25-frame GOPs,
and zero bottom order deltas. All four resolutions also exercise seven-bit input
frame numbers. Compare all YUV hashes, including across the second IDR.
The 24 host combinations covered 128 × 96, 960 × 540, 1280 × 720 and
1920 × 1080 at 50 fps per input. All 3,600 pictures matched. A three-camera
stream uses 150 fps and rounds the timestamp of each sample individually
to avoid accumulated drift. The Android tests now queue the native writer's
presentation timestamps along with the corresponding small generated packets.
These checks still require execution on the phone and TV emulators.

**Imola 1000003917 used compatibility playback in this capture.** The recorded selection
used 1080p, 540p and two 720p channels at 50 fps. All used two reference
pictures, one reordered picture, POC type 0 and seven-bit frame numbers.
Those headers cannot establish slice structure, GOP alignment, prediction
weights or reference marking. An AVC sequence cannot freely change picture
dimensions while retaining the independent prediction state of these cameras.
The slice-interleaving experiment requires matching geometry. A separate
Rust sequence path accepts independently decodable clear groups with mixed
dimensions, retaining the original samples. Android extraction and a bounded
I420 queue pair outputs by camera and race timestamp. The generated 50 fps
test includes the four reported dimensions and seven-bit picture order counters.
This checks sample handling with generated content. It does not demonstrate
sustained hardware throughput. The conditional HLS route now supplies aligned samples to the same clock and rendering path. Do not send alternating
single-camera frames to the HEVC atlas renderer. Require a common authorized
format, full sample validation, hardware throughput and synchronized per-camera
presentation before switching routes.

### Clock and graphics validation

`AvcProgrammeClock` reads Media3 on its application looper and wakes the
decoder worker only for a requested presentation time. It waits while the
programme is paused or buffering. A seek invalidates the epoch. An expired
row is dropped for all cameras together. The decoder timeout excludes time
spent waiting after a buffer has been released.

`AvcSceneSink` accepts limited-range BT.709 SDR I420 pictures, verifies source
order, uses the existing scene windows and submits one EGL swap per complete
row. The worker owns a dedicated EGL context. The screen owner retains the
surface. A host Mesa shader check reproduced black, white, red, green and
blue within one code value and read distinct left and right camera patterns.
The Android integration test uses two clear fragmented MP4 playlists and a
stepped Player clock to read back the two windows. It does not measure real-time throughput.

Before enabling the route, require provider-authorized clear inputs, a common
replay timebase, bounded segment retention, one audio-only player, eligible
adaptive hardware and a reversible surface handoff. Account for all decoder,
YUV, staging and GPU texture buffers in the same resource decision. Reject
unsupported color metadata or insufficient memory before replacing playback.

### Validating archive inputs

The ordinary AVC diagnostic reads the active Media3 playlists at the first
camera's current position. It issues no requests. `avcHls=ALIGNED` means
each finite playlist maps that programme date and time to the same full
segment interval. The media sequence and segment index can differ across
cameras. Missing clocks, gaps, discontinuities, absent initialization maps,
protected entries and incompatible segment boundaries yield separate results.
Older reports have no playlist evidence.

The integration path bounds the bytes held for initialization and media.
It uses the existing authorized reader, validates single-track clear AVC,
checks sample timing against the shared interval and keeps each initialization
scoped to the owning playlist and byte range. Local extraction reads a joined
view of the two responses without writing video to disk. The caller selects
the rendition at each boundary. Closing the worker releases extractors and
clears the backing responses even when the consumer abandons the sequence.

Both host HLS fixtures contained 25 pictures. The first presentation timestamp
was 80 ms after decode time. Every relative presentation timestamp and decoded
picture matched the corresponding source. This verifies the generated media.
It does not validate a service response or a phone's decoder. ArchiveAvcLayer owns the playlist snapshots and programme for one selection and playback epoch.
Do not infer single-decoder operation from an aligned playlist receipt.

### Checking for a common AVC resolution

While recording diagnostics for a local AVC compatibility replay, inspect
`event=avcTrackInventory`. The scene sample records changes in the authorized
Media3 track lists. Each lane gives the channel, current decoder dimensions,
supported 50 fps AVC sizes and sizes with missing frame rate, in that order.
A pipe separates cameras. Only supported video tracks without reported DRM,
crypto or trick-play flags count. There are no extra playlist requests.

* `GEOMETRY_ONLY` means a common 50 fps size covers the current dimensions
  of every camera. This says nothing about bitrate, GOP structure or hardware.
* `RATE_UNKNOWN` means a possible full-size match needs rate confirmation.
* `LOWER_RESOLUTION_ONLY` and `LOWER_RESOLUTION_RATE_UNKNOWN` signal that
  a camera would lose resolution among the observed choices.
* `NO_OBSERVED_OVERLAP` only describes these track lists. A provider might
  have other offers. `INCOMPLETE` requires a fresh snapshot with distinct
  channel IDs and active AVC decoder formats.

This observation does not select tracks or switch decoders.

The five Build 40 inventory records all reported a lower common resolution.
They lack sample-level timing. Run `python3 scripts/a401_switch_timing.py Benchmark.zip`
on a diagnostic export to distinguish those older records from incomplete,
unsupported or non-overlapping windows. `TIMESTAMPS_ONLY` indicates aligned
sample clocks around sync flags. It cannot prove that each camera starts on
a self-contained keyframe. The reported YUV bytes cover one complete group
of uncompressed pictures. They exclude decoder, graphics and network memory.
For example, 25 pictures per lane at the four recorded sizes would occupy
166,320,000 bytes. This is a fixture calculation, not measured memory usage.

The Rust input path checks that every slice refers to its own camera's PPS
and that the PPS selects the supplied SPS. It rejects a repeated first
macroblock address, mismatched dimensions, incomplete timestamps, and
non-IDR starts. These checks cover a subset of AVC syntax. Hardware
qualification, adaptive playback capability and protected playback eligibility
remain separate checks.

## A4-05 · Finish the agreed Rust migration

Use app/src/main/assets/plan-a31-ownership.json and the existing source, packaging and runtime verifiers. Inventory every eligible ordinary caller, benchmark override, fallback, JNI export, compiled call site and ABI. Assign one authoritative decision and one platform effect per operation. The latest sample had 53 reference records each for selection begin/accept/cancel, 20 control and 73 seek. Establish whether each was a control, ineligible fallback or an outstanding migration. Map pose, rank and metadata consumption do not prove session ownership.

| Owner | Implementation and proof |
|---|---|
| Rust | Own eligible session reducer, selection, seek, timeline, cancellation, scheduling, demand and recovery policy, cache accounting, media validation and composition, timing histories, geometry, ranks and batch preparation. Port remaining decisions incrementally with deterministic parity and failure tests. |
| Kotlin and Android | Own Media3, lifecycle, surfaces, authorized platform I/O and DRM, Compose, input, accessibility, TV focus, platform drawing and cheap scalar calculations. Apply accepted decisions once. |
| Boundary | Batch work, reuse bounded buffers and avoid per-frame object graphs. Trace invoked, accepted, consumed, rejected and reference counts by operation and generation, plus bytes copied, time, locks and allocations. Reject duplicate accepted decisions, unused native answers and silent fallback. Keep comparison shadows in tests only. |

**Scalar decision.** Keep BrowseLayoutPolicy.cardWidthDp. The 7.85 ns Kotlin versus 15.22 ns JNI result belongs to experiments/plan-a2-ui-model/A2CardProbe.kt on the host. No nativeWidth caller was found in app or native production sources. Preserve Kotlin boundary tests for invalid inputs, thresholds, scales and orientations. Retire the probe's equivalent Rust card_width.rs, nativeWidth declaration and script invocation after checking references. Retain the historical result. Verify no equivalent application symbol or call remains on any ABI. Preserve unrelated, useful JNI operations.

Finish A3-40 with an automated source-to-runtime audit. On each supported route require exhaustive ownership classification, native consumption for every eligible migrated operation, zero duplicate authority and documented, tested reasons for each ineligible path. Compare ordinary and diagnostic settings, test all four ABIs, stale owner, failure, missing symbol and cancellation. Retire dead production branches after rollback and parity proof. Media3 stays. Rust NDK player A3.1-09 remains held throughout.

## A4-06 · Rendering, map and tower

* Profile overlays off, map only, tower only and both on identical replays. Earlier CPU was 138.17%, 173.27%, 147.83% and 175.26% respectively. Start with the map. Cache circuit paths, transforms, labels and glyph metrics. Separate static artwork from changing markers. Batch pose sampling and interpolation on the shared playback clock, coalesce invalidation to display cadence and stop hidden or unchanged draws. Avoid per-frame JNI, duplicate Compose/GLES work and rebuilding full histories. Verify live updates, paused interaction, rotation, gestures, pan, zoom, hit testing, modes, opacity and all 108 geometry probes.
* Keep rowOffscreen enabled. Disabling it raised CPU in six of six screens. Reuse dirty rows, tyre and gap glyphs, rank and sector updates. Preserve alternating black/dark-grey rows, readable contrast, team colours, scrolling and TV focus. Keep the retained Rust tower renderer unpromoted after 11/12 higher CPU readings. Native ranking and Android presentation can coexist.
* Test instancing on atlas versus atlas alone on capable devices. All six short comparisons favored instancing. Verify actual instanced calls, texture uploads, draw counts, GPU time, pixels, context loss and fallback. Test atlas alone, shared HUD surface, descriptor paths, fused pose, retained HUD, native lane and frame pacing independently. Do not force mixed candidates on. Promote only repeatable benefits above observer noise without visual, memory, battery or input regression.

## A4-07 · Playback CPU, memory, battery and sustained heat

| Workload with both overlays | CPU ceiling / stretch | Process PSS ceiling / stretch |
|---|---:|---:|
| One feed | 110% / 90–100% | 400 / 350 MiB |
| Four feeds | 130% / 110–120% | 475 / 425 MiB |
| Eight feeds | 130% / 115–125% | 575 / 500 MiB |

One core equals 100%. Latest four-feed metadata screens observed 183–184% and peak 833–846 MiB. These inform investigation and cannot establish a normalized steady result.

1. Profile one-feed passthrough, decode, network, demux, stitch, buffer copies, synchronization, wakeups and GPU submission separately with overlays disabled. Then enable overlays. Eliminate redundant stitching, needless conversions, polling, worker contention and duplicate prefetch. Preserve cadence, resolution, synchronization and manual quality.
2. Trace managed, native, direct, decoder and graphics allocations by owner without double counting. Bound pools by device class, reuse immutable data, release old graphs/textures, respond to trim and check peak, steady and post-retirement PSS. Run 100 automatic add/remove cycles, compare settled baselines, investigate any upward drift and require no unbounded growth or orphan resources.
3. Separate 1× and 1.5×, device, feed order, source resolution, network, refresh, brightness, charging and starting heat. Use observer-on/off A/A controls, randomized AB/BA, 12 s screening then 60–120 s stable windows, at least three valid repeats per order, variability and confidence intervals. Publish raw CPU time, wall time, memory samples, frame pacing and drops. Require ceilings on matched steady workloads and investigate spikes separately.
4. Run matched 30-minute phone and TV endurance followed by a race-length acceptance session on finalists. Record time to severe thermal state, throttling, temperature rise, energy/minute and energy/frame using supported counters or calibrated measurement. Require stable playback and no sustained regression versus matched control. Missing energy stays unverified. Respect temperature adjustments OFF in every path. With ON, pause diagnostic work at severe heat, checkpoint and resume safely. Never disable OS protections.

## A4-08 · Automated evidence, parity and release

* First use recorded traces and deterministic clock, media, cancellation, network and renderer fixtures. Run relevant Kotlin/JVM, Rust tests, Clippy, Python evidence checks, Android lint, instrumentation, decoder pixel tests and receiver checks before one candidate build per ready milestone. Recheck ownership, warnings, logs and changes. Address failed tests at source. Do not loosen assertions, lower quality or count skipped checks as passes.
* Keep Layout → Diagnostics accessible by touch and remote. Run focused remaining checks by default with immediate acknowledgement, progress, ETA, cancel and reason per checkpoint. Keep the 5–10 minute diagnostic goal. Display the 12 active A3.1 checkpoints and held 09. Preserve 29/29 on 2440 and 2450 as scoped history. Re-run affected switches after changes to playback, not for an unrelated metadata-only upgrade. Skip unchanged provider blockers. Store immutable source, APK, device, boot, route, replay, protection, speed, configuration and test-version identities. Historical results can determine scheduling only. Reject incompatible resume data before changing playback.
* Keep the advanced 20-minute campaign for a stable decision candidate. Verify 15 pairs, 30 arms, six continuity rounds, six HUD windows, 108 geometry probes, interrupted resume and final export within 1,200 s including reserve. Checkpoint complete pairs. Report partial for unverified requirements. On every terminal path stop owned playback, restore settings, return to catalogue, save and read back the ZIP and notify. Separate publication from qualification.
* Check clear and authorized protected, live and replay, phone including S22 Ultra, foldable, tablet, Android TV including D-pad, Cast, external display, PiP, background, rotation, network change and process recreation. Cover layouts, customization, search, navigation, themes, saved state, radio, captions, audio, quality, map, tower, recording and accessibility. Require evidence specific to each claimed route. No secrets in fixtures or logs.
* Maintain independent coding, local verification, packaged activation, physical phone, TV and independent review columns. Pin one signed candidate, verify signer, app/native source, ABI exports, version, alignment and SHA-256. Compare with #1226, retaining #1225 phone history separately. Roll out each optimization independently with reversible controls, tested downgrade-safe state and last known working route. Roll back on lost feeds, audio, incorrect ownership, crashes, latency or resource regressions. No release while required evidence is missing.

## Audit basis and order of delivery

Original consolidation (prior repository commit/6cdc301c) and [current A3.1](GRANDVISOR_PLAN_A3_1.md) share the same 156-item inheritance mapping and 13 checkpoints. [Branch history](NATIVE_RUST_HISTORY.csv), [builds](NATIVE_RUST_BUILDS.csv), [phone review](GRANDVISOR_A3_1_BUILD_2450_DEVICE_AUDIT.md), [campaigns](A21_TO_A31_RUNS.csv) and [comparisons](A21_TO_A31_COMPARISONS.csv) remain the evidence base. The [A4 crosswalk](A4_REQUIREMENTS.csv) maps every original obligation to work below. Preserve conditional scope and physical gates. Earlier coding completion is historical. A4 grants no new passes.

| Earlier work | Finding carried forward |
|---|---|
| Architecture G, Plans I/J/O/R and S–V, A1 | Retain media correctness, permission boundaries, Cast, platform parity, event overlays, input, sustained workload and rollback checks. A1 coding history does not qualify hardware. |
| A2 and A3 revision 2 | Separate Android effects and Rust decisions. Confirm activation, numerical parity and measurable benefit. No blanket migration of cheap UI arithmetic. |
| A2.1–2.3 | Preserve playback on rejection, lifecycle and moving-clock tests. Keep candidate identity and physical evidence separate. |
| A2.4–2.6 | Keep complete/resume coverage and real budget accounting. Historical 14/15 comparisons and 6/6 rounds were different attempts. Do not combine them. |
| A3.1-03/04 → A4-01/02 | First deliver immediate removal, prepared addition and lower cold-switch delay. Prove frame and audio continuity, including failure paths. |
| A3.1-08/12 → A4-03/04/08 | In parallel with playback repairs address demand priority, cache correctness, Imola and archive parity. |
| A3.1-01/02/07 → A4-05 | Complete ownership by operation, remove duplicate execution, verify normal routes. |
| A3.1-05/06/11 → A4-06/07 | Optimize map and base workload, then tower, graphics and sustained resources. |
| A3.1-09 | Held. No player replacement work. |
| A3.1-10/13 → A4-08 | Automate checks from the first change. Final confirmation, independent review and rollback last. |

**Review scope.** [Tree inventory](A4_TREE_AUDIT.csv) covers Git objects at 2345581d before this proposal. All 1,775 object hashes were checked. A programmatic scan examined 324,960 lines in 1,751 text files, including tests, scripts, plans and generated text, for camera, ownership, lifecycle, queue, cache, resource and review terms. Counts are matching lines, not findings. Python AST (226), JSON (55) and XML (24) parsing passed. Other text had no syntax verdict. The 24 binary files were hashed only. Targeted source review concentrated on selection, handoff, queue timing, AVC eligibility, renderer controls, ownership and scalar JNI. This does not certify manual review of every line, runtime safety or zero defects. For implementation, review every affected caller, fallback, test and binary boundary against the frozen baseline and keep any unreviewed scope explicit.

### Follow-up source review on rustnativev2

The original tree inventory predates the AVC archive implementation. The follow-up review covers the current Android, Rust, tooling, fixture and documentation trees. Static review supplies no physical timing evidence.

* A4-01 and 02. Retain the player identity across a host tile move, require matching source revisions, stage descriptors before transferring audio and record removal feedback on commit. Keep activation, renderer submission, texture consumption and physical presentation separate.
* A4-03 and 06. Refuse replay cache writes that exceed reader limits. Use the visible retained geometry for badges and interaction during preparation.
* A4-04 and 05. At the time of this review, clear archive AVC used ordinary players to observe common timing and accepted up to four cameras. The admission update below supersedes that limit. Eight-lane fixtures alone cannot qualify eight-camera startup. A subset can reuse the active surface. Expansion still needs admission. Matching AVC and HEVC feature coverage remains open.
* A4-07 and 08. Check measured media advance after inventory, count missing frame reports, include AVC memory, and keep the raw critical thermal limit independent of optional adaptation. The energy conversion correction invalidates direct comparisons with older derived values.

Full validation and signed build remain deferred. No acceptance thresholds have been relaxed.

### Clear AVC archive admission update

This supersedes the four-camera direct route limitation in the preceding review. The multiple-decoder fallback remains capped at four. For two through eight clear, finite AVC HLS cameras, the viewer now examines authorized manifests and the first media interval without waiting for secondary pictures. Automatic selection uses tile dimensions. Manual quality stays capped by the offered rendition, up to 1080p. The actual fragment timing and maximum sync group size determine the allocation estimate. Missing frame-rate declarations do not imply 50 fps.

The programme supplies the clock. The worker keeps the inspected first interval for decoding, fences release of ordinary video and then starts the shared decoder. Idle secondary player objects can remain allocated. Resource reporting distinguishes them from a running player and from descriptors. A lower-capacity device can decline the request. This route does not establish encrypted AVC support, complete retained expansion, physical continuity or device speed.

### AVC retained projection

A reduction to one visible camera can show the existing programme from the current decoder during the existing dispatch grace. New lookahead waits while only one camera is visible. An exact, still-authorized full restore can use buffered rows within that grace. A changed account, network, offer, channel order, programme, playback epoch or speed requires new admission. Partial retirement does not qualify as a complete installed restore.

Motion evidence now samples owners at the texture update as well as after the action. A one-camera observation requires a retained removal, an advancing swap pair and a matching projection generation. Resource analysis separates inactive players from unmaterialized descriptors. These transitions require runtime verification.

### AVC decoder resource and quality changes

AVC frame storage uses shared-memory mappings with explicit release after presentation and decoding stop. Admission charges those mappings against OS headroom and keeps compressed staging in the JVM estimate. The compressed group limit scales with the number of cameras and includes framing on both sides of JNI. Hardware admission uses the aggregate AVC macroblock rate for mixed-resolution feeds.

Quality changes select the best rendition within the running decoder's admitted envelope. If the optional playlist fails or changes the replay timeline, playback keeps a fresh compatible playlist or returns to the initial one. Manifest, playlist, initialization and media reads for the first interval now appear in the selection trace. Playback seeks have a separate AVC generation so a map-offset edit cannot restart the video decoder.

New camera sets outside the retained selection still require decoder handoff. Same-codec expansion at a future synchronized IDR and sustained device capacity at the highest offered resolutions remain open. No benchmark threshold changed.

### AVC cache and preflight follow-up

AVC bootstrap now uses the shared metadata cache for fresh master playlists, rendition playlists and init ranges under the current account and network. Cache hits still pass clear AVC and timeline checks. A preflight that finishes after its media window has passed retries once at the current programme position before retiring the ordinary decoder. The brief installed reveal also checks that the selected quality has stayed the same.

### Same-decoder expansion qualification

The device test now exercises a two-camera GOP followed by an eight-camera GOP on one decoder, with independent pixel hashes and an unchanged codec generation. It uses existing low-resolution fixtures. This establishes a check for the decoder path and leaves production camera admission, full-resolution continuity and throughput open. Android's adaptive playback feature alone cannot qualify mixed-resolution image output because the AVC decoder uses buffer output.

### AVC picker preparation

The existing picker preparation budget now warms the selected clear AVC source while the programme continues playing. Manual quality warms the exact offered rendition. Auto warms the master and chooses a rendition once the final viewport is known. Apply reuses only fresh entries under the same account and network. This prepares metadata only. Media and synchronized decoder readiness still require separate evidence.

### Production AVC expansion

An append-only camera change can keep the existing AVC surface, programme and decoder when the original admission reserved enough capacity. Only incoming cameras prepare new playlists and fragments. The next group checks its full sync schedule, frame counts and compressed staging size before it adopts the new cameras. Late optional reads cannot delay the incumbent group. The viewer publishes the expanded geometry after a matching row swaps.

This route covers additions that retain the same programme and fit the decoder, memory and input envelope. Replacements, programme transfers and capacity failures still use existing handoff paths. Android device validation, sustained 1080p throughput and switching latency remain pending.

### Replacement within the running AVC decoder

A secondary camera can take a retired camera's reserved resolution and bitrate envelope when the programme owner remains unchanged. The worker prepares only incoming camera media. It checks the requested group in final lane order and passes only that set to the running decoder. Removed inputs release at the segment fence. This also allows a replacement in an eight-camera layout if memory can cover the overlapping read.

### AVC commentary selection guard

Prepare the requested commentary's ordinary source with both video and playback disabled. Require a supported audio track and the same finite replay timeline before changing the selected audio owner. Leave the current programme active on failed or superseded preparation. This still uses a programme handoff after validation. Switching preattached commentary tracks on the same Media3 owner remains open.

### Same-player AVC commentary

The AVC engine can attach separate, authorized audio playlists that match the replay start and duration. Optional playlist discovery runs alongside the video preflight. A discovered track is eligible only after Media3 reports support. The initial attachment uses the existing programme player and can briefly rebuffer before the AVC clock starts. If attachment cannot be confirmed, restore the original source with its video still disabled.

Once attached, track selection keeps the programme player, AVC decoder and camera order stable. The app marks the tile audible after Media3 selects the requested track. Captions continue to come from the original programme. Muxed audio and tracks without timeline proof continue through the validated programme handoff. Verify the one-time attachment delay, switch buffering, audible output, caption continuity and codec generation on hardware.

Reuse fresh validated alternate playlists in Media3's manifest loader under the same network and decoder attempt. The lookup never applies to media segments, licenses or keys. Without fresh verified bytes, use the established commentary handoff. The handoff token and the programme lease remain separate identities. Pass the exact lease when selecting a track. A selected commentary can belong to a deferred video camera while the original player still owns the audio clock. A failed attachment resumes at the latest position observed on the verified timeline.

### AVC startup and mid-replay quality changes

Validate the initial group's SDR format, cadence, sync schedule and staging size before relinquishing the ordinary video decoder. Pack the first group in Rust before the handoff and pass the same staged packets and buffer to the running decoder. When fragment metadata omits sample flags or sizes, inspect the existing body with a separate extractor.

A quality request keeps its current rendition while an optional worker prepares the target for the next shared IDR. Switch only after proving matching clocks, group boundaries, dimensions, color format and transfer budget. A late, stale or rejected offer leaves the previous rendition committed. An accepted rendition stays installed for the current replay epoch. New HTTP reuse still needs fresh bytes. Expose the admitted resolution when the provider offers a requested quality above the device's envelope. Verify mixed 720p and 1080p, both switch directions, failures, and sustained frame pacing on compatible devices.

When the device cannot reserve the highest rendition for every camera, evaluate mixed envelopes that prioritize the largest current layout windows. Preserve each existing camera's measured memory and throughput limits when reserving capacity for additional cameras. Charge each optional camera at the maximum size and bitrate its new slot permits.

### Remove the original AVC picture with its programme clock still running

If the original player already supplies a surviving camera's selected commentary, remove its visible camera and retain the existing player as the audio clock. If the outgoing camera is still audible, select and verify attached survivor commentary before removing the picture. A superseding selection invalidates the delayed removal. Require the same authorized replay, decoder attempt, network and speed. A multi-camera projection retires the discarded video lane at a shared IDR. A one-camera projection uses queued rows briefly before retiring the whole composed codec. For a last onboard described only by an offer, prepare its ordinary video and audio timeline with decoders disabled and verify it before committing the projection. If a still-authorized prepared standby loses its network or player before installation, restore the outgoing camera after decoder retirement and report the failed change. A seek uses the explicit target during retirement. Stop and confirmed Cast handoff stop local audio immediately. A missing alternate uses the established handoff.

### AVC ownership and overlay work

The AVC decoder now records input acquisitions and queues, output acquisitions and returns, unmatched output tokens, and codec release for its exact generation. Ordinary terminal completion requires balanced slots and no pending output. Cancellation reports outstanding slots separately from successful codec release. Compare observed texture and submitted media timestamps for the entire surface generation, including in-place edits. Retired owners and legitimate new seek or surface generations cannot contribute regressions to a new owner.

The AVC clock records why its epoch ended. Explicit seeks, other decoder-clock discontinuities, source transitions, source errors, end of replay and worker retirement remain distinct so a camera edit cannot hide a timestamp regression behind a generic teardown report.

Paused timing towers wait for a relevant shared-clock or data change after their existing update cap. TV maps without selectable driver targets suppress unchanged metadata publications while keeping car motion on the draw clock. Keep full metadata updates for moving TV focus targets, pit prediction and baked capture. AVC frame delivery also avoids boxed memory-counter updates and duplicate timestamp sorting. Measure resource savings on the same workload before qualifying A4-06 or A4-07.

### Validated AVC fragment reuse and edit evidence

Use the existing replay cache and 64 MiB ceiling for clear AVC video. Match the replay, network, rendition, aligned time, byte range and validated initialization identity. Keep the origin's freshness deadline. A fragment cache miss does not delay the video request for a new initialization download. Recheck the initialization identity and the media before using a cached fragment. Count accepted cached video separately from manifest reuse and record useful bytes only after the selected extractors consumed the complete fragment.

The benchmark records decoder generation and programme player identity at the input and a matching AVC texture update. Report unknown when either witness is missing. Compare the captured generation and active owner separately from later retirement. These fields leave existing acceptance limits and the F1 Live and driver-onboard feed policy in place.

### Rust archive admission authority

Foreground and prefetch lanes publish correlated Rust or fallback receipts for queue entry and claims. Reopen a disabled, refused or unavailable Rust lane only when its Android lane is idle and has no waiting group. Active workers and existing waiters keep their current admission ownership. Distinguish waiting, queued, full and granted outcomes. The APK inventory checks the native lane symbol across supported ABIs, and the runtime reports flag duplicate grants and show unexercised lanes.

### Batched AVC frame transfer

The AVC worker now copies cropped Y, U and V from each decoded Android image in one Rust call. The batch checks all plane windows, strides and output bounds before writing. Shared chroma input views are supported. A frame uses the existing I420 pool and passes the original buffer positions and limits without allocating plane slices. Keep the old single-plane adapter for the host baseline and regression fixture. The host benchmark compares Kotlin staging, individual JNI calls and the batch with identical pixels. Production ownership receipts start at a successful initial packet submission or completed pooled frame copy. End-to-end CPU, memory and frame pacing still require matched Android runs.

### Archive video clocks and decoder handoff after candidate 66

The four-camera Imola capture reached one hardware video decoder. All 15 six-second transport timing tables passed reconstruction. Each had 300 pictures at 50 fps. The first two proposed windows expired while the player was advancing. The accepted window had 920 ms of rows and required four 100-picture prediction groups. The decoder queued 500 pictures across two windows. All 47 attempted rows were late, zero rows reached the scene and a later pack failed. The trace contains timing and configuration headers but lacks the rejected compressed picture. A specific corrupt picture or transport padding failure cannot be inferred from it.

* Share the archive startup clock, preparation estimate, foreground read limits and queue lead with HEVC. During preflight retain the current segment and its validated successor, advance only expired lanes and recheck the live position before releasing the incumbent. Estimate decoding lead separately from network readiness.
* Preserve AVC access units and independent timestamps. HEVC spatial tile stitching requires compatible HEVC inputs. AVC sends independent prediction groups through one Android video decoder, then selects pictures whose intervals cover the programme time. Rust validates the timing plan, decoder packets and picture selection. The Android player owns audio, the clock and surface lifecycle.
* Accept compatible constant cadences from 1 through 120 fps, subject to the input, hardware and memory limits. Use original timestamps and rational boundaries. Keep a 240-picture group limit and 100-row presentation windows. Reject gaps, unsupported parameter changes and unsafe inputs. Never change the declared playback speed to force compatibility.
* Validation includes generated High Profile AVC at 23.976, 29.97, 30, 59.94 and 60 fps, existing 25 and 50 fps fixtures and a mixed eight-camera timing plan. The host checks original timestamps and decoded picture hashes. Device acceptance requires sustained scene updates on one video decoder, uninterrupted audio and no fallback across segment rollover. A successful native plan, APK build or launch alone cannot establish this.

### Build #70 investigation and Rust execution audit

The [A4 Rust production execution audit](A4_RUST_EXECUTION_AUDIT.md) traces the nine operations missing from the build #62 capture. Build #70's raw Imola run separately observed all four AVC operations, with the plane receipt requiring the copy-site correction described in the audit. The associated changes stage AVC packets once, preserve the outgoing clear frame during a serial handoff, reduce phase residency, forward media headers, correct tile-map evidence, share exact finite timeline indices, and give a mostly resident HEVC cut a bounded chance while programme demand is safe. A4 release status still depends on physical phone/TV playback, authorized replay coverage, matched resource tests and the plan's existing latency and continuity criteria.

### Build #71 regression follow-up

* Cache admission now accepts additional native media variants only when the canonical OkHttp request proves their absence or proves its exact range. The existing authorization, network, representation and freshness scopes still govern reuse. The build #71 trace did not reveal the actual rejected selector names. New receipts record known selector names and an unknown count. Use a same-position cold/warm pair to measure reusable bytes and then rerun the four slow HEVC edits.
* The HEVC queue preserves a proved continuation during tail loading, and handoff searches retained exact leases independently of a cold preparation hint. Confirmed incoming renditions may fill spare read slots while other prerequisites finish. Keep the existing renderer fence, cutoff, and playback reserve.
* Phased AVC coalesces overdue complete rows against one current programme-clock sample and releases expired incomplete rows without releasing pictures needed by a newer row. Handoff promotion correlates the actual texture latch with its EGL swap and renders normalized quads using the backing surface dimensions. On a current-owner failure, direct playback gets a short opportunity to show its first frame while the previous picture remains in place. A held picture is never credited as motion.
* For Imola, test International and Ricciardo at 1× near the recorded failure position for at least 60 seconds. Verify real video on both tiles and continued audio, using the latch and decoder receipts to confirm ownership. Also interrupt a pending AVC handoff with a camera change. Follow with the four HEVC timing misses, the retained feedback pair, the seek, and the two source retirement probes. The build and synthetic checks do not close physical latency, continuity, bandwidth or thermal gates.

### Build #72 device results and AVC picture verification

Build #72 restored the 2026 replay's authorized source reuse (275 benchmark hits versus zero in #71). The four previous misses submitted in 3.172, 1.890, 2.546 and 3.766 seconds, within their revised limits. This leaves 20/20 internally measured submissions, zero of eight fully prepared additions, two unsettled rapid attempts, and one feedback miss. The phone's Imola run entered three single-video-decoder stints. The longest was 29.4 seconds before a seek, with no AVC stall-fallback receipt. Black video with audible programme still failed the device check.

* The clear AVC handoff now correlates a small, layout-aware luma sample with its EGL submission and makes a sparse pixel copy from the actual TextureView consumer. It leaves the previous programme frame in place until that consumer has usable pixels and matching playback timing. An absent tile with signal in the decoded frame triggers one viewport/plane rebind on the same decoder. Persistent black output, lack of a usable latch and submission stalls retire the AVC codec before restoring direct programme video, keeping the selected feeds available for retry under the single-decoder preference. Ordinary incompatible-format handling retains its existing compatibility path. No protected-content pixel copy is part of this route.
* The renderer refreshes the backing viewport on surface-size events and clears uncovered space transparently. The phase pool returns idle mappings from obsolete size classes after two unused windows, keeping live picture leases intact. The timing tower retains individual row actions inside a local accessibility traversal group.
* The #72 HEVC admission, cut selection and provider cache behavior remain in place. Retest the four known edits only if a relevant HEVC change or a matched physical run requires it. The first open Imola device check is one minute of two-camera moving pictures with audio at 1×, then a seek and a removal, followed by a four-camera and TV case. The diagnostic acknowledges codec output and sampled texture pixels separately from physical display results.
* The late VSync post was on the Media3 playback thread after video and audio release. Media3's API-33-and-later VSync sampler binds to that thread. The trace contains no attributable app double return. The queue report now joins the duplicated exception and warning into one incident and identifies the nearby retirement on the same posting thread. Preserve the verified callback drains and keep the Android VSync retirement investigation open. Match the next physical run by owner, surface and exact teardown action before changing the playback looper.
* The prepared cohort, unmatched pacing/physical acceptance cases, five uncovered native authority paths, steady memory and CPU measurements, thermal endurance and device parity remain release gates.

### AVC playback default after build #73

Build #73's Imola capture showed two `NO_VERIFIED_PICTURE` outcomes during single-decoder activation. Ordinary AVC playback now uses independent Media3 decoders, even with the global Single decoder preference selected. The AVC compositor and its tests remain available in source. The HEVC archive route keeps the existing single-decoder policy. A4-04 single-decoder qualification remains on hold.

### Post-#74 coding and physical acceptance

The A4-01 camera suite may stage the same checked HEVC picker cut as ordinary playback. The supplemental `preparedPickerProbe` can activate once a verified cut enters the 500 ms window. A normal fixed-dwell action still follows its original input schedule. The new probe retains an unverified readiness result if the cut is unavailable or lost before Apply, and needs moving output on the claimed cut for a time result. Staging failures release the exact target so a newer eligible attempt can stage. The account, transport, network epoch, rendition, input residency, programme reserve and renderer fences still apply.

The Android native integration gate observes an eligible origin-recovery grant consumed for a real `DataSource` read against fixture bytes. Assertions cover the first body progress, speculative rejection and no additional native decision on the next healthy open. The existing coordinator fixture checks native cancel, restore, reserve and claim receipts. These gates exercise the consumer on Android. Authorized app sessions still need separate receipts from the actual interruption, restore and playback effects.

Replay timing preserves circuit corner labels as soon as their geometry can be published. Repeated reads at the same playhead reuse the visible panel choices until a timing topic, clock or session changes. Camera and resource runs also fence the temperature adjustment policy by generation. Toggling it off and back on between samples can no longer qualify a mixed policy run. Media3 and the production AVC hold remain in effect. See the [physical acceptance checklist](A4_PHYSICAL_ACCEPTANCE.md) for the device tests and required evidence.

### Build #76 phone acceptance checkpoint

The signed build 76 phone export (`1212174578`, 1.0.2624) recorded 20/20 revised internal switching submissions within limits and 273 source-cache hits. All 47 scripted actions passed the programme observation with zero recorded underruns. Three graphics owners were created and released and 30 observed timestamp windows had zero backward codec PTS. Two scheduled single-source settlements met 2.5 seconds, one exceeded the limit at 3.746 seconds, and one intermediate removal was superseded. The late retirement dispatched in 153 ms and the renderer fence left a 2.316-second wait to the selected cut. Four ladder feedback samples and both supplemental installed edit feedback samples exceeded 100 ms. The matched pacing comparison remains unverified because prerequisite read paths differed.

The prepared picker probe used exact 1080p and 540p quality pins. It had a stored fragment, but at activation the incoming video for the selected cut was missing and no verified cut was available. The same edit submitted in 1.314 seconds and stays classified as cold/partial. The stage now permits mixed clear HEVC quality pins when every rendition is exact. The programme preference controls preparation, every lane keeps its pin, and the measured codec, network, memory and cut fences still apply. Verify the prepared cohort on the next candidate before awarding prepared timing credit. Physical input, screen presentation, audio continuity, TV, five unexercised native authority effects and the sustained resource and platform checks remain release gates.
