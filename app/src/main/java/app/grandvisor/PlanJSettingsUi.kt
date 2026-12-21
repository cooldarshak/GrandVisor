package app.grandvisor

// Rendering preference widgets live in Sheets.kt so they reuse the existing
// focusable dropdown, pressable rows and Settings page navigation.
internal fun planJProfileDescription(entry:PlanJProfileRegistry.Entry):String=when(entry.canonical){
    "legacy" -> "Preserves the saved original renderer and layout-dependent behavior."
    "granular" -> "Proposed, unmeasured: retained circuit, GLES markers, shared clock and hosted dirty tower rows without a per-row offscreen layer."
    "retained-compose" -> "Retained Compose Track Map foreground and original Compose tower."
    "gles-hwui" -> "Dedicated GLES markers and independently hosted Compose tower."
    "engine-hwui" -> "GLES atlas, instancing and coordinated scheduling with a hosted Compose tower. Fine sprite tower is inactive with HWUI."
    "compose-hwui" -> "Full Compose map and independently hosted Compose tower."
    "atlas-plain-native" -> "GLES atlas without instancing; direct Native tower rows."
    "atlas-instanced-native" -> "GLES atlas and instancing; retained Native tower rows."
    "native-hwui" -> "Native retained markers and independently hosted Compose tower."
    "rust-gles2-map" -> "Rust retained GLES2 map renderer with device compatibility checks."
    "custom" -> "Choose supported techniques independently. Incompatible or unadmitted options cannot be applied."
    else -> "Explicit Compose comparison, separate from saved original preferences."
}
