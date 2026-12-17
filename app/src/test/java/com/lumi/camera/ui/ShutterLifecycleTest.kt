package com.lumi.camera.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import org.junit.Assert.*
import org.junit.Test

class ShutterLifecycleTest {
    @Test fun systemReceivesUnconsumedAndRepeatedVolumeEvents() {
        var calls = 0
        assertFalse(consumeVolumeShutter(0, null))
        assertFalse(consumeVolumeShutter(0) { calls++; false })
        assertFalse(consumeVolumeShutter(1) { calls++; true })
        assertTrue(consumeVolumeShutter(0) { calls++; true })
        assertEquals(2, calls)
    }

    @Test fun orientationIsActiveOnlyBetweenResumeAndPause() {
        val owner = object : LifecycleOwner {
            override val lifecycle: Lifecycle get() = error("Observer does not need the registry")
        }
        var active = false
        val listener = OrientationLifecycle({ active = true }, { active = false })
        listener.onStart(owner)
        assertFalse(active)
        listener.onResume(owner)
        assertTrue(active)
        listener.onPause(owner)
        assertFalse(active)
        listener.onStop(owner)
        assertFalse(active)
        listener.onResume(owner)
        assertTrue(active)
        listener.onStop(owner)
        assertFalse(active)
    }
}
