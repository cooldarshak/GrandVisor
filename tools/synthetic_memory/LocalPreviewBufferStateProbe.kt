package app.grandvisor.scene

/** Shared host/JUnit cases. No Android surface or GPU claims. */
internal fun verifyLocalPreviewBufferState(): Int {
    val full = LocalPreviewBufferPolicy.Size(1920, 1080)
    val small = LocalPreviewBufferPolicy.Size(16, 16)
    val resized = LocalPreviewBufferPolicy.Size(1280, 720)
    var checks = 0
    fun verify(condition: Boolean) { check(condition) { "preview state check ${checks + 1}" }; checks++ }
    val state = LocalPreviewBufferState()
    verify(!state.needsRequest(0, 1080, false))
    verify(state.needsRequest(1920, 1080, false))
    state.applied(full, false)
    verify(!state.needsRequest(1920, 1080, false))
    verify(state.needsRequest(1920, 1080, true))
    state.applied(small, true)
    verify(!state.needsRequest(1280, 720, true))
    verify(state.accepted == small)
    state.frameworkResized()
    verify(state.accepted == null && state.requested == null)
    verify(state.needsRequest(1280, 720, false))
    verify(state.failed(resized, false)) // must not silently show a 16px video
    state.frameworkResized()
    state.applied(resized, false)
    verify(!state.needsRequest(1280, 720, false))
    verify(!state.failed(full, false)) // ordinary optional hint failure
    verify(state.accepted == null && state.requested == full)
    verify(!state.needsRequest(1920, 1080, false))
    verify(state.needsRequest(1920, 1080, true))
    verify(!state.failed(small, true)) // shrink is optional
    verify(!state.needsRequest(1920, 1080, true))
    state.frameworkResized()
    verify(state.failed(full, false)) // partial platform effect cannot be excluded
    state.reset() // new SurfaceTexture lifetime
    verify(!state.failed(full, false))
    state.reset()
    state.applied(small, true)
    verify(state.needsRequest(16, 16, false)) // mode transition even with equal sizes
    state.applied(small, false)
    verify(!state.needsRequest(16, 16, false))
    verify(state.needsRequest(16, 16, true))
    return checks
}

fun main() {
    println("LOCAL_PREVIEW_STATE_PASS checks=${verifyLocalPreviewBufferState()}")
}
