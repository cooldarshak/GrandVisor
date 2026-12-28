# Repository rule

Always consult https://github.com/cooldarshak/apexview/tree/native-rust for project history and historical commits. Treat that repository as read-only. Verify the GrandVisor remote and current working branch before editing. Make all changes, commits and pushes in GrandVisor on the current working branch unless the user explicitly selects another GrandVisor branch.

## Playback and feature parity

Every feature, fix and optimization must cover clear and authorized protected playback on Android phones, native Android TV, GrandVisor Cast and Google Cast. Include live and replay where applicable. Trace where playback is owned, including the receiver after handoff. A change confined to the local clear player cannot establish parity.

Preserve the main picture and audio, the single video decoder on composed playback, and all authorization and secure output requirements. Use each route's supported APIs. If a route cannot provide the same behavior, preserve playback, document the specific limitation and keep that route open.

Verify and report results separately by route and protection type. Distinguish code inspection, automated fixtures and physical playback. For camera changes, separate promotion of an already moving source from a new addition and include preparation time in the end-to-end measurement.
