package com.lumi.camera.shotplan

import org.junit.Assert.*
import org.junit.Test

class ReferenceRequestIsolationTest {
    @Test fun recipeDeadlineIncludesDecodeAndExpiresBeforeMainThreadTimeoutRuns() {
        val requests = RecommendationRequests()
        val token = requests.begin(100, timeoutNs = 20)
        assertTrue(requests.acceptsSnapshot(token, 101, 119))
        assertFalse(requests.acceptsSnapshot(token, 101, 120))
        assertEquals(RecommendationRequests.Completion.EXPIRED, requests.finish(token, 121))
        assertEquals(RecommendationRequests.Completion.OBSOLETE, requests.finish(token, 122))
    }

    @Test fun sameModelAfterReconfigurationAndRetryCannotAcceptPreviousRecipe() {
        val requests = RecommendationRequests()
        val old = requests.begin(1)
        requests.useConfig(requests.config)
        val changed = requests.begin(2)
        assertNotEquals(old.configVersion, changed.configVersion)
        val retry = requests.begin(3)
        assertNotEquals(retry.id, changed.id)
        assertEquals(RecommendationRequests.Completion.OBSOLETE, requests.finish(old, 4))
        assertEquals(RecommendationRequests.Completion.OBSOLETE, requests.finish(changed, 4))
        assertEquals(RecommendationRequests.Completion.ACCEPT, requests.finish(retry, 4))
    }

    @Test fun clearingOrReplacingReferenceInvalidatesBothStreams() {
        val recipe = RecommendationRequests()
        val composition = RecommendationRequests()
        for (requests in listOf(recipe, composition)) {
            val a = requests.begin(1)
            requests.referenceChanged()
            val b = requests.begin(2)
            assertNotEquals(a.referenceVersion, b.referenceVersion)
            assertFalse(requests.acceptsSnapshot(a, 2, 3))
            assertEquals(RecommendationRequests.Completion.OBSOLETE, requests.finish(a, 3))
            requests.referenceChanged()
            assertEquals(RecommendationRequests.Completion.OBSOLETE, requests.finish(b, 4))
        }
    }

    @Test fun croppedSourceLosesSameEdgeSubjectsForPreviewRecipeAndComparison() {
        assertEquals(810 to 1080, ReferenceImageLoader.cropDimensions(1920, 1080, 0.75f))
        assertEquals(1080 to 1440, ReferenceImageLoader.cropDimensions(1080, 1920, 0.75f))
        assertEquals(1080 to 1080, ReferenceImageLoader.cropDimensions(1920, 1080, 1f))
        assertEquals(1080 to 1920, ReferenceImageLoader.cropDimensions(1080, 1920, 9f / 16))
    }
}
