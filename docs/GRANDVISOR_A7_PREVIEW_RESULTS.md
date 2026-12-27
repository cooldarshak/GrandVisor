# A7 moving previews and all-driver playback

**Keep production unchanged.** The lab can promote a moving onboard very quickly. A driver absent from the decoder still depends on the next usable independent picture. Decoding the entire field concurrently caused playback failures.

[Plan](GRANDVISOR_PLAN_A7.md) · [Reproduction and limitations](a7/previews/README.md) · [Per-device summary](a7/previews/summary.csv) · [Individual requests](a7/previews/requests.csv) · [Host composition check](a7/previews/host.txt)

[Follow-up on late selection, adaptive previews and source compatibility](a7/switches/README.md)

## First screen

The clock runs from a scripted camera choice through two advancing pictures in the enlarged rectangle, checked against the same programme time and an advancing audio head. The seven official app estimates ended at first picture after selection acknowledgement. They do not establish what was cached, the entry cadence, or the resolution used for previews.

All values are milliseconds. Each group uses local compressed media on an API 31 emulator. The programme and previews run at 50 fps with 1,920 ms between independent entry pictures. Percentiles use observed rows. Missing selections count against the planned denominator.

| Test | Phone median | 2 GiB TV median | 3 GiB TV median | Motion under 700 ms | Interpretation |
|---|---:|---:|---:|---:|---|
| Fresh compressed camera | 1,127 | 1,116 | 1,110 | 3/24 | One fast result per device. No network wait was included. |
| Four visible previews | 61 | 45 | 41 | 24/24 | All under 100 ms after preparation. |
| Scripted Director | 1,377 | 1,289 | 1,244 | 8/30 | All eight prepared choices were fast. The other 22 missed. |
| Eight hidden previews | 58 | 48 | 40 | 24/24 | All three profiles had a programme gap over 100 ms during the run. |
| 25 hidden previews, pre-encoded | 225 | 132 | 88 | 75/75 | The phone reported 791 drops. TVs recorded 16 and 5 buffering events. |
| 22 hidden drivers, Rust-composed | Failed | 182 | 155 | 44/66 | All three profiles failed continuity. |

### Where the time goes

- Four visible previews took 1,314 ms on the phone, 1,491 ms on the smaller TV and 1,445 ms on the larger TV to move after the picker opened. Once ready, the median promotion took 55 ms across all profiles. The second moving 540p picture arrived a median 1,643 ms after selection. A preview can cover that quality wait.
- In the initial fresh test, the three fast results measured 532 ms, 477 ms and 478 ms. The next entry was 20–23 frames away. On trial five, each emulator had already submitted the next entry at the time of request. This added nearly a full group. Those trials took 2,030–2,106 ms.
- The early Director cues had 2.6 seconds of lead. The late cues had 450 ms. The test allowed pressure and incorrect prediction to prevent admission. A cue alone cannot guarantee readiness. This fixture evaluates the camera path with scripted events, independent of real detection accuracy.

### Why the entire field is expensive

The unchanged Rust writer successfully combined 22 independently encoded driver cameras with the main feed. It wrote a 96-frame group in a median 3.876 ms over 11 writes on the host. FFmpeg verified 2,208 synchronized markers. That time covers composition of resident compressed bytes alone. The 26-input attempt hit the writer's 24-input limit. The 25-preview Android case used a separately pre-encoded fixture.

On the 22-driver Android case the phone acquired all 22 markers before the first selection, then the picture counter jumped too far to prove continuous forward motion. The lab stopped and counted all 22 phone choices as misses. The 2 GiB TV recorded nine buffering events, 508 reported drops and a 504 ms maximum programme gap. The 3 GiB TV recorded twelve buffering events, 294 drops and a 291 ms gap. Neither TV reported a PCM underrun, but both failed video continuity.

The padded 3584×1920 composite requires about 344 million coded pixels per second, 3.32 times the pixel rate of 1080p50. The [historical 270p bitrate](GRANDVISOR_PLAN_A6.md) implies roughly 14.6 Mbit/s extra for 22 drivers, about 6.55 GB per hour excluding audio, the main stream and overhead. This is a bandwidth estimate. The lab made no service requests.

## Compact follow-up

The smaller layout uses one 960×540 programme and up to two 480×270 cameras. The 120 ms and 300 ms experiments used identical input hashes, the same scripted choices, one video decoder per case, one Media3 PCM AudioTrack and no observed decoder releases before teardown. All rows are available in the [timing CSV](a7/previews/requests.csv). Selection windows and full runs are scored independently.

| Video lead | Case | Motion under 700 ms | Also passed request continuity | Median | P95 |
|---|---|---:|---:|---:|---:|
| 120 ms | Fresh compressed camera | 4/24 | 1/24 | 1,266 ms | 2,335 ms |
| 120 ms | Two moving previews | 300/300 | 271/300 | 46 ms | 64 ms |
| 120 ms | Director | 3/30 | 2/30 | 1,304 ms | 1,533 ms |
| 300 ms | Fresh compressed camera | 7/24 | 7/24 | 1,107 ms | 2,164 ms |
| 300 ms | Two moving previews | 300/300 | 299/300 | 45 ms | 61 ms |
| 300 ms | Director | 11/30 | 11/30 | 1,278 ms | 1,517 ms |

Each set pools the three emulator profiles for description. The compact 300 ms fresh group recorded 3/8 on the phone and 2/8 on each TV. Only the standard TV passed the full-run continuity checks for that fresh group. These are small screens. They cannot establish the frequency of successful additions in real races.

### One queued picture cost almost two seconds

In the 300 ms compact fresh test, **trial five** requested camera 2 at exactly programme picture 852 on all three profiles. The next independent picture was 864.

| Profile | Last submitted picture at choice | Actual entry | First picture | Confirmed motion |
|---|---:|---:|---:|---:|
| [Phone](a7/previews/control-phone31.txt) | 863 | 864 | 235 ms | 265 ms |
| [2 GiB TV](a7/previews/control-tv31-lowram.txt) | 864 | 960 | 2,174 ms | 2,208 ms |
| [3 GiB TV](a7/previews/control-tv31-standard.txt) | 864 | 960 | 2,155 ms | 2,164 ms |

The phone could still choose the contents of picture 864. The TV readers had already submitted it. Both waited for picture 960. The test already held compressed video in memory. Faster downloads would leave this delay intact. Reducing the queue everywhere to 120 ms led to frequent buffering, so that approach failed the continuity requirement.

### Two moving previews at startup

| Profile | Both advancing from player start | Promotion median | P95 | Under 700 ms with clean request | Max programme gap over full run |
|---|---:|---:|---:|---:|---:|
| Phone | 349 ms | 45 ms | 58 ms | 99/100 | 113 ms |
| 2 GiB TV | 401 ms | 45 ms | 60 ms | 100/100 | 113 ms |
| 3 GiB TV | 435 ms | 45 ms | 62 ms | 100/100 | 103 ms |

At 300 ms lead, all three pair runs recorded zero buffering transitions, zero reported drops and zero AudioTrack underruns. At 120 ms lead, the same cases recorded 81, 89 and 94 buffering transitions respectively. The 300 ms runs still exceeded the original 100 ms gap limit somewhere in each run. One phone promotion took 130 ms with a 113 ms gap. The other 299 promotions all completed in under 100 ms. An observation gap includes emulator scheduling and GL sampling, so physical interruption is unresolved.

Eleven of 30 Director selections were already advancing at the decision in the compact 300 ms case. Those took a median 43 ms. The other 19 took a median 1,500 ms and all missed 700 ms. The priority is camera coverage within available resources. This sequence used scripted hints and budgets, so it does not estimate real event prediction accuracy.

## Decision

- Keep the 300 ms queue as the experimental control. Two likely 270p cameras are the strongest candidate for physical validation. The 100-choice runs lasted about 39 seconds each. There is no sustained playback qualification.
- Reject continuous all-driver decoding as a default on this evidence. The lab demonstrates correct Rust composition and very fast promotion of selected regions, alongside unacceptable overload on the tested profiles.
- Keep the fresh 700 ms objective open. The result remains sensitive to when the camera becomes known and which independent pictures are still writable. Staging earlier can improve coverage for known choices. It cannot guarantee a surprise choice.
- The startup clock starts after fixture loading. All runs omit production network and licence acquisition. No service playback, physical hardware decoder, audible output, protected-content or Cast validation was performed. Production playback, signing and distribution are unchanged.

The [full screen](https://github.com/cooldarshak/GrandVisor/actions/runs/52125828410) retained its failed phone case. The [120 ms](https://github.com/cooldarshak/GrandVisor/actions/runs/52126878766) and [300 ms](https://github.com/cooldarshak/GrandVisor/actions/runs/52127708833) jobs both completed data collection. Across all three runs there are 929 observed choices out of 951 planned. The 22 unmeasured phone selections remain misses.
