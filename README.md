# GrandVisor

<p align="center">
  <img src="branding/Store/Feature-RGB.png" alt="GrandVisor MultiView wordmark with a racing car and red helmet" width="900">
</p>

<p align="center"><strong>Build your own race view.</strong><br>
Watch F1 TV on Android phones, foldables, tablets, and Android TV.</p>

<p align="center">
  <a href="#availability">Availability</a> ·
  <a href="#build-your-race-view">MultiView</a> ·
  <a href="#follow-the-race">Race data</a> ·
  <a href="#watch-on-tv">Android TV &amp; Cast</a> ·
  <a href="#one-player-one-video-decoder">Architecture</a> ·
  <a href="#development">Development</a>
</p>

GrandVisor puts the main broadcast, driver onboards, track map, and timing tower in one workspace. Give the race the full screen, then bring in the cameras and data you want for the next pit stop or on-track battle. Use touch on Android or a D-pad remote on Android TV.

**The engineering focus is MultiView on devices with limited decoder capacity.** On compatible sessions, GrandVisor plays several camera views through a single Media3 player and one hardware video decoder. The project tracks what happens between the viewer's input, the first acknowledgement, and the first correct moving picture. [Architecture, F1 TV comparison, and evidence](docs/GRANDVISOR_MULTIVIEW_CASE_STUDY.md)

## Availability

GrandVisor is in testing and requires Android 12 or newer. There is no public APK download from this page. Video requires an F1 TV account with access to the session. Feed, race, audio, and caption availability depend on your plan and F1 TV's coverage.

## Build your race view

| In GrandVisor | What you can do |
| --- | --- |
| **Choose feeds** | Open the side picker to add available broadcasts, driver onboards, tracker, and data feeds. Switch a camera from its tile or pick a driver on the track map. |
| **Arrange the screen** | Start from Grid, Main + strip, TV, or broadcast-style presets. On touch devices, position and resize feeds, then lock the arrangement and save named layouts. Export and import layouts to back them up or move them to another installation. |
| **Control playback** | Use the timeline, skip controls, and playback speed. Jump using session markers where they are available. Pick your commentary or audio source, adjust caption appearance, and set quality per feed. Phone and tablet users can keep watching in picture-in-picture on supported routes. |
| **Choose your decoder** | Use **Single decoder** to compose compatible feeds into one HEVC video stream for one hardware decoder. **Multiple decoders** plays feeds independently and supports a wider range of source combinations. Available combinations depend on the session, source formats, and device. |

## One player, one video decoder

A decoder produces an image. In GrandVisor's compatible single-decoder path, that image contains several camera regions. The renderer can crop and position each region in a different window. Moving a window can reuse the same decoded output. Adding a new camera may require authorized media, a compatible video boundary, and a verified output frame.

```mermaid
flowchart LR
    A["Authorized camera feeds"] --> B["Align and compose compatible HEVC tiles"]
    B --> C["One Media3 player"]
    C --> D["One hardware video decoder"]
    D --> E["Crop camera regions into the layout"]
    F["Live timing and track map"] --> E
    classDef brand fill:#031035,color:#FAF6EF,stroke:#E43A40
    class B,C,D,E brand
```

F1 TV Premium’s single-player MultiView approach is documented by Tiledmedia. GrandVisor builds a compatible track from authorized feeds with its own Android and Rust pipeline. The comparison describes the published approaches. It does not infer private APK internals, equal performance, or the same device support. [Side-by-side comparison and feed-switch flowchart](docs/GRANDVISOR_MULTIVIEW_CASE_STUDY.md#what-f1-tv-and-tiledmedia-disclose)

## Follow the race

- **Track map and timing tower.** Use the circuit map, edge ribbon, or pit view. Show or hide the map and tower independently, dock them alongside the video, or position them over the feeds. Follow positions, gaps, sectors, and tyres. The track view can show flags and safety-car or VSC status when the timing feed provides them.
- **Onboard data.** Choose which information appears beside each driver. Options include speed, position, lap time, gap, and sector colours. Display speed in mph or km/h.
- **Team radio.** Browse and play session radio. Optional transcription requires Android 13 or newer and a compatible speech service. Its handling of audio depends on the service.
- **Replay clips.** Record video-only clips on supported replay routes.

## Find a session

Search with a Grand Prix name, country, city, circuit, or year. Try **British 2023**, **Silverstone 2025**, or **Dutch 2026**. Use the calendar for sessions and reminders in your local time, browse the season archive for older races, or pick up from **Continue watching**. The app offers light and dark themes. Use the weekend page to jump between sessions, highlights and related coverage.

## Watch on TV

- **Android TV.** Use the D-pad to browse, open the picker, choose a layout, or control playback. The TV layout gives the video, timing tower, and map separate space.
- **Foldables and tablets.** The player adapts the layout as screen space changes. On compatible foldables, Laptop mode can put playback above the hinge and race data below it.
- **Receive from phone.** Open the receiver on the TV and pair from your phone on the same local network. Protected video requires the receiving device to meet the applicable account and playback requirements.
- **Google Cast.** Send supported playback to a compatible receiver. Scene and overlay support varies by Cast route and content protection. The registered layout receiver has a separate setup.

[Local TV receiver guide](docs/LOCAL_TV_RECEIVER.md) · [Decoder, layout, and Cast compatibility](docs/SINGLE_DECODER_LAYOUTS_AND_CAST.md)

## How we qualify MultiView

The replay benchmark records handler timing, layout or feedback submission, and advancing camera frames. Retained-camera edits and cold additions have different costs. The qualification plan also tracks programme continuity and the point at which a removed feed releases its resources. A successful Android build confirms packaging and regression checks. Device measurements determine whether the experience meets the latency and continuity targets.

[Architecture case study and project evidence](docs/GRANDVISOR_MULTIVIEW_CASE_STUDY.md#measurement-and-decisions) · [A4 benchmark and open acceptance gates](docs/GRANDVISOR_PLAN_A4.md)

## Development

Active development and signed candidates use [`rustnativev2`](https://github.com/cooldarshak/GrandVisor/tree/rustnativev2). Kotlin and Jetpack Compose handle the interface and Android integration, and Media3 owns playback. The Rust library handles work including HEVC composition, media parsing, and timing for supported routes.

| Area | Where to look |
| --- | --- |
| Android app and tests | [`app/`](app) |
| Rust playback and media processing | [`native/architecture-g/`](native/architecture-g) |
| Cast receiver | [`web/cast/`](web/cast) |
| Labs and experimental players | [`experiments/`](experiments) |
| GrandVisor artwork | [`branding/`](branding) |

Use JDK 21 and the Android SDK to run unit tests with `./gradlew :app:testDebugUnitTest`. Candidate builds include native compilation, Android regression checks, and signing verification.

**Diagnostics.** Enable local logs in **Settings → Diagnostics** when reproducing a problem. Include the build number, device, session, and steps. Review logs before sharing them. The feed-switch benchmark measures acknowledgement and first moving feed separately. Timing targets and physical-device qualification are tracked in [A4 playback qualification](docs/GRANDVISOR_PLAN_A4.md).

## Account, credits, and license

GrandVisor uses your F1 TV account to request the feeds your subscription authorizes. This is an independent project. Layout backups exclude F1 credentials and Widevine keys.

[GrandVisor’s proprietary terms](LICENSE) apply to GrandVisor-owned work. [Third-party notices](THIRD_PARTY_NOTICES) and [additional licenses](LICENSES) cover inherited and third-party material. [Brand assets and usage](branding/README.md)
