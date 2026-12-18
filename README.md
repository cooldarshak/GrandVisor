# GrandVisor

<p align="center">
  <img src="branding/Store/Feature-RGB.png" alt="GrandVisor MultiView wordmark with a racing car and red helmet" width="900">
</p>

<p align="center"><strong>Watch the race. Follow your driver. See the gaps.</strong><br>
F1 TV MultiView for Android phones, foldables, tablets, and Android TV.</p>

GrandVisor lets you watch the race broadcast and driver cameras together, with a track map and timing alongside them. Keep the main race big, put your favourite driver's onboard beside it, and change the layout as the race unfolds.

GrandVisor is an independent app in testing. It requires Android 12 or later and an F1 TV account with access to the video. Feed availability depends on your subscription, region, session, and device. Extra feeds may require F1 TV Premium.

## What we achieved

| Milestone | What the evidence shows |
| --- | --- |
| **Eight camera feeds with one video decoder** | A Galaxy S22 Ultra replay benchmark covered one, four, and eight feeds. Build 1166 recorded one active video decoder at every measured checkpoint and passed all **51 internal checks** for video readiness, layout, and programme position. |
| **Faster changes when the camera is already loaded** | Two Galaxy S22 Ultra runs on build 1233 measured **32–41 ms** for switching to a camera already in the shared picture. Removing feeds reached advancing output in **17–51 ms**. Both runs met **14 of 20** timing limits. |
| **Clear-replay continuity during camera changes and seeks** | Builds 2440 and 2450 each passed **29 of 29 internal continuity checks** over two rounds on the Galaxy S22 Ultra. Intermediate builds missed checks, so the two passes show what worked on those replays and builds. |
| **Automated regression coverage** | One historical checkpoint, version 1.0.2440, passed **2,371 Android JVM tests, 833 Python tests, and 220 Rust tests** locally. CI passed **886 focused JVM checks and 36 Android emulator checks**. The signed build was verified against the existing app's signing certificate and packaged for **four Android CPU architectures**. |

The phone timings measure advancing video inside the app. Physical screen timing, cold camera additions, and sustained performance across Android TV devices still need qualification. The app is in testing, and these results describe specific cases.

## What you can do

### Watch your way

- **Put several feeds on one screen.** Pick from the available broadcast, F1 Live, driver onboards, tracker, and data feeds. The standard **Multiple decoders** mode supports up to four feeds. **Single decoder** can support more on compatible replays, depending on the video and what your device can handle.
- **Arrange and save your setup.** Use a grid, a large main feed with smaller ones alongside it, or a TV layout. On touchscreens, drag and resize feeds freely or turn on magnetic snapping to line up the edges. Lock the layout, give it a name, and make it the default for that feed count. Export or import saved layouts to back them up or move them.
- **Run the whole view from one set of controls.** Play, pause, skip 10 seconds, change playback speed, and set video quality per feed. Choose which feed to hear, change the commentary language where available, or mute playback. Turn on closed captions and adjust how they look.
- **Find the key moments.** The timeline can mark lights out and the chequered flag. Scrub back through live video where the stream provides a rewind window. Record video-only clips on supported replays.
- **Pick up where you left off.** Continue Watching remembers up to four recent sessions, including the feed selection and layout. Pop out the picture into a small window on supported phones and tablets while using another app.

### Follow the action

- **Track every car on the map.** Choose a circuit view, a ribbon around the screen edge, or a pit view. See turn numbers and start and finish lines where available. Move, resize, rotate, or lock the map. Adjust the driver dot size, driver label size, transparency, and timing alignment. Use it during live sessions and replays with timing coverage.
- **See what race control is doing.** The map can show yellow sectors, safety car and virtual safety car periods, red flags, and a countdown when a restart has been announced.
- **Swap to a driver's onboard from the map.** On touchscreens, select the video window you want to replace, then tap the driver's dot. In supported map views, hold a car to see where it could rejoin after a pit stop. The pit view also helps you see the gaps around a driver.
- **Set up the timing tower.** See the running order, gaps, laps, sector times and tyres when the data is available. Change the text size, transparency, width, height, and position. Lock it in place or reserve room beside the video. Show or hide the tower and map independently.
- **Choose what appears on each onboard.** The driver card can show position, lap time, gap, speed, and coloured sector indicators. Choose mph or km/h, the badge size and transparency, and where the badge sits in the corner.
- **Get a heads-up on possible overtakes.** The predictor checks timing for nearby drivers fighting for position. A separate notice can show when an overtake is confirmed. Set the gap that triggers a prediction, limit alerts to favourite drivers, choose whether to include safety car and virtual safety car periods, and adjust the popup size, transparency, duration, or sound. Prediction depends on available timing and is an estimate.
- **Listen to team radio.** Browse published clips by lap and tap to listen. Dock the radio beside the timing tower or move and resize it. Optional auto-scroll keeps new clips in view. Optional transcription needs Android 13 or newer and a compatible speech service, which may process audio online.
- **Vote for Driver of the Day.** GrandVisor can remind you around six laps from the end of a live Grand Prix. It opens F1's voting page, and compatible browsers can show it beside playback. Turn the reminder off in Settings if you prefer.

### Find more to watch

- **Get straight to the weekend.** Home surfaces available live sessions, upcoming coverage, highlights, post-race shows, press conferences, and related races when the catalogue provides them.
- **Search in your own words.** Try **British 2023**, **Silverstone 2025**, **Dutch 2026**, or just **2025**. Search matches race names, countries, cities, circuits, and seasons.
- **Explore the archive.** Browse available classic race replays back to the 1981 season, as well as shows, documentaries, and press conferences. The available library depends on F1 TV.
- **See the schedule in local time.** Use the season calendar and turn on reminders for upcoming sessions. You can narrow reminders to qualifying and races.
- **Make it comfortable to use.** Choose light or dark mode. The player has a help overlay for touch gestures and controls.

### Use a foldable or watch on TV

- **Foldables.** The layout adapts as the screen opens or closes. On narrow screens such as a cover display, double-tap a feed to fill the screen and tap it twice again to restore the arrangement. In **Laptop mode** on compatible half-folded devices, video stays above the hinge and race data goes below.
- **Android TV.** Browse and choose feeds with the arrows and **OK**. While watching with controls hidden, left and right skip 10 seconds. Up, down or **OK** brings up controls, and **Back** hides them. Choose a preset or use the on-screen move and resize handles with the remote.
- **Send the race to a bigger screen.** Pair with **Receive from phone** on a TV running GrandVisor on the same local network, or use Google Cast where supported. Available feeds and overlays depend on the receiver, playback mode, and content protection.

## How several cameras work with one player

A **player** controls play, pause, and the timeline. A **video decoder** turns the video file or stream into pictures. Normally, playing four separate video streams can mean running four decoders at once. That's a lot to ask of some phones and TVs.

In GrandVisor's **Single decoder** mode, compatible camera feeds are lined up at the same moment in the race and packed into one large video picture. The device decodes that picture once. GrandVisor then shows each camera's part of the picture in its own window. You still get separate views and one set of controls.

```mermaid
flowchart LR
    A["Race and driver cameras"] --> B["Put matching moments into one shared picture"]
    B --> C["One player and one video decoder"]
    C --> D["Show each camera in its own window"]
    E["Track map and timing"] --> D
    classDef brand fill:#031035,color:#FAF6EF,stroke:#E43A40
    class B,C,D brand
```

Moving or restoring a camera that is already in that shared picture can be quick. A new camera needs to be loaded and lined up with the race before it can take over. **Multiple decoders** is available when independent playback is a better fit for the source or device. Single decoder is an option for eligible feeds, and the larger shared picture still takes memory and work to display.

### Why Rust is in GrandVisor

Video arrives in small pieces. GrandVisor has to read those pieces, check which frames go together, place the parts of compatible camera feeds into one picture, and hand the result to Android fast enough to keep the race playing. It does this **without decoding and re-encoding each source camera first** on the compatible local path.

We use **Rust** for reading video data, putting compatible HEVC camera pieces together, tracking timing, and managing the memory that holds video pieces. Rust lets us control when large buffers can be reused or released and catch many classes of memory mistakes at compile time. We send groups of related work to Rust together to avoid repeated calls between languages. Small calculations, Android controls and device integration can stay in **Kotlin**. **Media3** manages playback, and Android's video hardware turns the finished stream into pictures.

### How that compares with F1 TV

Tiledmedia publicly describes the single-player MultiView approach used by F1 TV Premium. The shared idea lets a viewer see several camera angles with one player and one video decoder. The broadcaster and its technology partner can prepare their own delivery feeds for the service. GrandVisor starts with the feeds already available to the signed-in viewer, checks if they can be combined, and assembles the compatible ones on the device.

GrandVisor is an **independent Android implementation of that shared idea**. It uses its own Rust and Android pipeline, with an attributed MIT-licensed HEVC stitching reference, and does not use the Tiledmedia SDK. The public descriptions do not establish the exact internals of every official Android APK or prove that both apps have the same speed or device support. The GrandVisor source is public to read, with proprietary terms for GrandVisor-owned work and separate licenses for inherited components.

*The comparison draws on F1 TV's Premium support page, Tiledmedia's “Why F1 TV Opted for Single-Player Multiview”, and its MultiView solution overview.*

## How we know a camera change worked

**Did the button respond? Did the right camera start moving? Did the rest of the race keep playing?** GrandVisor measures those separately. Removing a feed from the layout and releasing its video resources are also separate steps.

```mermaid
flowchart LR
    A["Press a control"] --> B["App shows it accepted the request"]
    B --> C["Correct camera starts moving"]
    C --> D["Check that the race and audio carried on"]
    classDef brand fill:#031035,color:#FAF6EF,stroke:#E43A40
    class B,C,D brand
```

The measurements changed where work went next. In a four-camera Wi-Fi replay trace, preparing a batch of downloaded video took **37–55 ms**, while the downloads themselves took **4.39–7.74 seconds**. That made download timing and when the player could accept new video more important targets than rewriting more code in Rust. In build 1234, one eight-feed restore took **70 ms**, but a camera replacement in the same replay took **3.78 seconds**. Start position, buffering, and device heat varied across runs.

The historical audit covered **66 benchmark campaigns** across **23 source revisions**. It used those records to choose where to invest next. The priorities are adding a camera that has yet to load, keeping playback moving while feeds change, and lowering the rendering cost of the track map. Real device tests and automated checks are recorded separately.

*Measurement records, by name, are the A2 Rust-first architecture baseline, the A2 Cast and browser subsystem audit, the A3.1 build 2450 device audit and build 2440 verification entry, and the A4 build 1233 and 1234 Galaxy S22 Ultra reports.*

## Testing, support, and credits

- **Diagnostics.** Settings includes local diagnostic logs, playback statistics, benchmark reports, and tools to investigate startup, seeks, and camera changes. Some rendering and transport controls are experiments for testers.
- **Development.** Active work and signed candidates use the `rustnativev2` branch. Android UI and playback live in `app/`, Rust media processing in `native/architecture-g/`, and receiver code in `web/cast/`. Use JDK 21 and the Android SDK with `./gradlew :app:testDebugUnitTest`.
- **Account and license.** GrandVisor uses your own F1 TV subscription. Layout backups exclude credentials and media keys. See `LICENSE` for GrandVisor's terms and `THIRD_PARTY_NOTICES` and `LICENSES/` for inherited and third-party credits.
