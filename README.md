# GrandVisor

<p align="center">
  <img src="branding/Store/Feature-RGB.png" alt="GrandVisor MultiView" width="900">
</p>

**F1 TV MultiView for Android phones, foldables, tablets and Android TV.**

Watch the broadcast alongside your favourite drivers. Tap a car on the map to switch to its onboard, check the gap and listen to team radio while the race stays in view.

## Build your race view

| Feature | What you can do |
| --- | --- |
| **MultiView** | Combine F1 Live, the international broadcast, driver cameras, the tracker and data feeds. Use up to four feeds in standard mode or more on compatible single-decoder replays. |
| **Custom layouts** | Start with a grid or a main view and side strip. Drag, resize, snap and lock windows. Save a default for each feed count or export layouts to another device. |
| **Playback** | Choose audio and commentary, style captions, set quality per feed and change speed. Jump 10 seconds, rewind supported live streams or find lights out and the chequered flag on the timeline. |
| **Replays** | Resume any of your last four sessions with its layout. Record video-only clips on supported replays or keep watching in picture-in-picture. |

## Follow the battle

| Race data | What you can see |
| --- | --- |
| **Overtake predictor** | Get an alert when rivals close to a gap you choose. Follow favourite drivers, filter safety car periods and see confirmed passes separately. |
| **Track map** | Choose a circuit, edge ribbon or pit view. Rotate and resize the map, adjust dots and labels, and align positions with the video. Hold a car for an estimated pit exit position. |
| **Race control** | See yellow sectors, red flags, safety car and virtual safety car periods, plus the countdown to an announced restart. |
| **Timing tower** | Follow gaps, tyres, laps and sectors. Resize or dock the tower, change text size and opacity, or give it space beside the video. |
| **Onboard cards** | Place position, speed, lap time, gap and colour-coded sectors on each driver's video. |
| **Team radio** | Browse clips by lap, tap to listen and follow new messages automatically. Optional transcription requires Android 13 or later and a compatible speech service. |

## From race weekend to the archives

- **Home and search** — Find live sessions, highlights, press conferences, documentaries and classic races back to 1981. Search by year, country, city or circuit. Try `British 2023` or `Silverstone 2025`.
- **Calendar** — See local session times, set reminders and get an optional Driver of the Day voting prompt during live Grands Prix.
- **Phones and foldables** — Switch between light and dark themes. Double-tap a feed on a narrow screen to enlarge it. Laptop mode puts video above the hinge and race data below.
- **TV** — Press Left from the first card to reach the side menu. During playback, press Down from the playback buttons to reach Feeds, then Down for Layout and Race data. Press Left to return to Play. Remotes with a Menu key can open Feeds directly.
- **Pairing and casting** — Pair GrandVisor with your phone or use Google Cast on compatible receivers.

## How MultiView works

![Rust, Kotlin, Media3, HEVC and Android TV](branding/technology.svg)

GrandVisor showed **eight feeds with one video decoder** in an Android replay benchmark. A decoder turns compressed video into pictures.

| Four-camera example | Standard MultiView | Single decoder |
| --- | --- | --- |
| Video path | Four streams → four decoders | Four streams → one shared picture → one decoder |
| When to use it | Up to four feeds, including older replays | Compatible HEVC replays, especially for larger layouts |

```mermaid
flowchart LR
    A["Camera feeds"] --> B["Rust aligns and packs the video"]
    B --> C["One Media3 player and one video decoder"]
    C --> D["Separate camera windows"]
    E["Map and timing"] --> D
```

Rust packs matching moments from each feed together without re-encoding the video. Android decodes the shared picture once. You can then move and resize each camera independently while playback continues.

Tiledmedia describes a similar single-player approach for F1 TV Premium. GrandVisor implements it independently. The number of feeds depends on the device and stream format.

---

GrandVisor is an independent project in testing. Requires Android 12 or later and an eligible F1 TV subscription. Some feeds require Premium. Video and timing coverage vary by region and session.

GrandVisor-owned code is proprietary. Component licenses and credits appear in `LICENSE`, `THIRD_PARTY_NOTICES` and `LICENSES/`.
