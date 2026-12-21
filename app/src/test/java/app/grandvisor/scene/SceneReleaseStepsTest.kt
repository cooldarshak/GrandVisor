package app.grandvisor.scene

import org.junit.Assert.assertEquals
import org.junit.Test

class SceneReleaseStepsTest {
    @Test fun terminalGlRetirementKeepsQueueOpenUntilIngressIsClosed() {
        val pending = ArrayDeque<Runnable>()
        val events = mutableListOf<String>()
        var open = true
        fun post(task: Runnable): Boolean {
            if (!open) return false
            pending.addLast(task)
            return true
        }
        fun quit() { open = false; events += "quit" }
        assertEquals(true, postSceneRetirement(false, ::post, { events += "old-output" }, ::quit))
        pending.removeFirst().run()
        assertEquals(true, postSceneRetirement(true, ::post, {
            events += "listener-removed"
            pending.clear() // ingress.close removes its queued drain
            events += "ingress-closed"
        }, ::quit))
        // A producer can still signal before the queued GL task runs.
        assertEquals(true, post(Runnable { events += "stale-frame" }))
        pending.removeFirst().run()
        assertEquals(false, open)
        assertEquals(true, pending.isEmpty())
        assertEquals(listOf("old-output", "listener-removed", "ingress-closed", "quit"), events)
    }

    @Test fun rejectedPostAndFailingTeardownStillStopTheTerminalThread() {
        var stops = 0
        assertEquals(false, postSceneRetirement(true, { false }, { error("wrong looper") }) { stops++ })
        assertEquals(1, stops)
        val failure = runCatching {
            postSceneRetirement(true, { it.run(); true }, { error("teardown") }) { stops++ }
        }.exceptionOrNull()
        assertEquals("teardown", failure?.message)
        assertEquals(2, stops)
    }

    @Test fun failingCaptureAndEglStepsDoNotSkipOtherOwners() {
        val events = mutableListOf<String>()
        val steps = SceneReleaseSteps { name, _ -> events += "failed:$name" }
        steps.run("capture") { throw IllegalStateException("capture") }
        steps.run("decoder") { events += "decoder" }
        steps.run("egl-window") { throw IllegalStateException("window") }
        steps.run("egl-context") { events += "context" }
        steps.run("surface") { events += "surface" }
        assertEquals(listOf("failed:capture", "decoder", "failed:egl-window", "context", "surface"), events)
        assertEquals(2, steps.failedCount)
    }
}
