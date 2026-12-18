# GrandVisor

GrandVisor is an F1 TV companion for Android and Android TV. Build a MultiView
layout with the race feed, driver onboards, a track map, and timing data.
Browse races by season, circuit, or location and control playback by touch
or TV remote.

An F1 TV account with the appropriate subscription is required for video.
GrandVisor is an independent project.

## Install

Download a signed APK from [GrandVisor releases](https://github.com/cooldarshak/GrandVisor/releases).
Existing GrandVisor users can install a newer build over the current app when
the application ID and signing certificate match.

## Development

Use JDK 21 and the Android SDK. Run `./gradlew :app:testDebugUnitTest` for
Android unit tests and see [the A4 plan](docs/GRANDVISOR_PLAN_A4.md) for playback
qualification. The **GrandVisor signed candidate** workflow builds a native
Android APK for testing. See [Signing and upgrade verification](docs/SIGNING_AND_UPGRADES.md).

## License

[GrandVisor's proprietary terms](LICENSE) apply to material owned by GrandVisor.
[Third-party notices](THIRD_PARTY_NOTICES) identify inherited and third-party
material subject to other terms.
