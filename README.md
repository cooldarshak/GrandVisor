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
  <a href="#development">Development</a>
</p>

GrandVisor puts the main broadcast, driver onboards, track map, and timing tower in one workspace. Give the race the full screen, then bring in the cameras and data you want for the next pit stop or on-track battle. Use touch on Android or a D-pad remote on Android TV.

## Availability

GrandVisor is in testing and requires Android 12 or newer. There is no public APK download from this page. Video requires an F1 TV account with access to the session. Feed, race, audio, and caption availability depend on your plan and F1 TV's coverage.

## Build your race view

| In GrandVisor | What you can do |
| --- | --- |
| **Choose feeds** | Open the side picker to add available broadcasts, driver onboards, tracker, and data feeds. Switch a camera from its tile or pick a driver on the track map. |
| **Arrange the screen** | Start from Grid, Main + strip, TV, or broadcast-style presets. Adjust the arrangement, lock it, and save named layouts. Export and import layouts to back them up or move them to another installation. |
| **Control playback** | Use the scrubber, skip controls, and playback speed. Pick your commentary or audio source, adjust caption appearance, and set quality per feed. Phone and tablet users can keep watching in picture-in-picture on supported routes. |
| **Choose your decoder** | Use **Single decoder** to compose compatible feeds into one HEVC video stream for one hardware decoder. **Multiple decoders** plays feeds independently and supports a wider range of source combinations. Available combinations depend on the session, source formats, and device. |

## Follow the race

- **Track map and timing tower.** Use the circuit map, edge ribbon, or pit view. Show or hide the map and tower independently, dock them alongside the video, or position them over the feeds. Follow positions, gaps, sectors, and tyre information where timing data is available.
- **Onboard data.** Choose which information appears beside each driver. Options include speed, position, lap time, gap, and sector colours. Display speed in mph or km/h.
- **Team radio.** Browse and play session radio. Optional transcription requires Android 13 or newer and a compatible speech service. Its handling of audio depends on the service.
- **Replay clips.** Record video-only clips on supported replay routes.

## Find a session

Search with a Grand Prix name, country, city, circuit, or year. Try **British 2023**, **Silverstone 2025**, or **Dutch 2026**. Use the calendar for sessions and reminders in your local time, browse the season archive for older races, or pick up from **Continue watching**. The app offers light and dark themes.

## Watch on TV

- **Android TV.** Install GrandVisor on the TV and use the D-pad to browse, open the picker, choose a layout, or control playback.
- **Receive from phone.** Open the receiver on the TV and pair from your phone on the same local network. Protected video requires the receiving device to meet the applicable account and playback requirements.
- **Google Cast.** Send supported playback to a compatible receiver. Scene and overlay support varies by Cast route and content protection. The registered layout receiver has a separate setup.

[Local TV receiver guide](docs/LOCAL_TV_RECEIVER.md) · [Decoder, layout, and Cast compatibility](docs/SINGLE_DECODER_LAYOUTS_AND_CAST.md)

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
