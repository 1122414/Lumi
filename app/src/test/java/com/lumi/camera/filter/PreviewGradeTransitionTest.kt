package com.lumi.camera.filter

import com.lumi.camera.camera.Extent
import org.junit.Assert.*
import org.junit.Test

class PreviewGradeTransitionTest {
    @Test fun shutterUsesOnlyPresentedFrameDuringAndAfterTransition() {
        val effect = PreviewGradeTransition()
        val target = FilterGrade(intensity = 1f, contrast = 0.2f)
        effect.target = target
        effect.presented = PresentedFilterFrame(effect.nextFrame(1000), 1f)
        assertEquals(FilterGrade.IDENTITY, effect.presented.grade)
        effect.presented = PresentedFilterFrame(effect.nextFrame(1050), 2f)
        val shot = effect.presented
        assertEquals(50f / 220f, shot.grade.intensity, 0.0001f)
        val missedSwap = effect.nextFrame(1220)
        assertEquals(target, missedSwap)
        assertEquals(shot, effect.presented)
        effect.presented = PresentedFilterFrame(effect.nextFrame(1230), 3f)
        assertEquals(target, effect.presented.grade)
        assertNotEquals(target, shot.grade)
        assertEquals(2f, shot.grainSeed, 0f)
    }

    @Test fun memoryBudgetIncludesCropReadbackAndQueuedJpegs() {
        val size = Extent(4032, 3024)
        assertEquals(1, PhotoFilterRenderer.renderSample(size, 4032, 3024, true, 300L shl 20))
        assertEquals(2, PhotoFilterRenderer.renderSample(size, 4032, 3024, true, 90L shl 20))
        assertEquals(1, PhotoFilterRenderer.renderSample(size, 2016, 1512, true, 90L shl 20))
        assertEquals(2, PhotoFilterRenderer.renderSample(Extent(8000, 6000), 8000, 6000, false, 512L shl 20))
    }
}
