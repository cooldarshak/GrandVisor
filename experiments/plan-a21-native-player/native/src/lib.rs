//! Standalone pilot uses the same bounded NDK decoder as the experimental in-app replay probe.
#[cfg(target_os = "android")]
#[path = "../../../../native/architecture-g/src/bmff.rs"]
#[allow(dead_code)] // The pilot uses only the box iterator from the shared parser.
mod bmff;
#[cfg(target_os = "android")]
#[path = "../../../../native/architecture-g/src/probe_dates.rs"]
mod probe_dates;
#[cfg(target_os = "android")]
#[path = "../../../../native/architecture-g/src/player_probe/seek_profile.rs"]
mod seek_profile;
#[path = "../../../../native/architecture-g/src/player_probe.rs"]
mod player_probe;
