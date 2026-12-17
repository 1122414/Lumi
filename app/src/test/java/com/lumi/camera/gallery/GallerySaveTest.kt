package com.lumi.camera.gallery

import androidx.exifinterface.media.ExifInterface as Exif
import com.lumi.camera.vision.NormalizedCrop
import com.lumi.camera.vision.RecropAspect
import com.lumi.camera.vision.PostShotRecrop
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class GallerySaveTest {
    @Test fun recropPreservesCameraTagsAndSubsecondsButRewritesGeometryAndOmitsLocation() {
        val shooting = mapOf(Exif.TAG_DATETIME_ORIGINAL to "2014:02:03 04:05:06",
            Exif.TAG_OFFSET_TIME_ORIGINAL to "+08:00", Exif.TAG_SUBSEC_TIME_ORIGINAL to "731",
            Exif.TAG_MODEL to "camera", Exif.TAG_MAKE to "maker", Exif.TAG_FOCAL_LENGTH to "5/1",
            Exif.TAG_PHOTOGRAPHIC_SENSITIVITY to "640", Exif.TAG_EXPOSURE_TIME to "0.008")
        val input = shooting + mapOf(Exif.TAG_ORIENTATION to "7", Exif.TAG_PIXEL_X_DIMENSION to "4000",
            Exif.TAG_GPS_LATITUDE to "30/1,0/1,0/1", Exif.TAG_MAKER_NOTE to "private")
        val copy = GalleryJpeg.outputTags(input, 1200, 900)
        shooting.forEach { (k, v) -> assertEquals(v, copy[k]) }
        assertEquals("1", copy[Exif.TAG_ORIENTATION])
        assertEquals("1200", copy[Exif.TAG_IMAGE_WIDTH])
        assertEquals("1200", copy[Exif.TAG_PIXEL_X_DIMENSION])
        assertEquals("900", copy[Exif.TAG_IMAGE_LENGTH])
        assertEquals("900", copy[Exif.TAG_PIXEL_Y_DIMENSION])
        assertFalse(copy.containsKey(Exif.TAG_GPS_LATITUDE))
        assertFalse(copy.containsKey(Exif.TAG_MAKER_NOTE))
        assertEquals(Instant.parse("2014-02-02T20:05:06.731Z").toEpochMilli(), GalleryJpeg.originalTime(copy))
    }

    @Test fun aspectStraightenOrSmallDragCanSaveWithoutAnyProposalId() {
        assertFalse(PostShotRecrop.hasEdit(NormalizedCrop.FULL, RecropAspect.ORIGINAL, 0f))
        assertTrue(PostShotRecrop.hasEdit(NormalizedCrop.FULL, RecropAspect.RATIO_1_1, 0f))
        assertTrue(PostShotRecrop.hasEdit(NormalizedCrop.FULL, RecropAspect.ORIGINAL, -0.2f))
        assertTrue(PostShotRecrop.hasEdit(NormalizedCrop(0.01f, 0f, 1f, 1f), RecropAspect.ORIGINAL, 0f))
    }

    @Test fun galleryUsesOriginalMillisOrFallsBackToAddedSeconds() {
        assertEquals(1234L, LumiGalleryStore.captureTime(1234, 8888))
        assertEquals(8888000L, LumiGalleryStore.captureTime(0, 8888))
    }

    @Test fun publishReturnsOnlyTheSingleWrittenRow() {
        val events = mutableListOf<String>()
        assertEquals("row", GalleryJpeg.publish("row", { events += "write" },
            { events += "publish"; 1 }, { events += "delete" }))
        assertEquals(listOf("write", "publish"), events)
    }

    @Test fun missingRowWriteFailureAndProviderExceptionRollBackOnlyOwnUri() {
        for (mode in listOf("zero", "two", "write error", "provider error")) {
            val removed = mutableListOf<String>()
            val result = runCatching {
                GalleryJpeg.publish("new", { if (mode == "write error") error("storage full") },
                    { when (mode) { "zero" -> 0; "two" -> 2; else -> error("interrupted") } }, removed::add)
            }
            assertTrue(mode, result.isFailure)
            assertEquals(listOf("new"), removed)
        }
    }

    @Test fun directoryFiltersExcludeLuminaChildrenAndLumixInOtherFolders() {
        val (where, paths) = LumiGalleryStore.directorySelection(true, "/volume/Pictures")
        assertEquals("relative_path IN (?, ?)", where)
        assertTrue("Pictures/Lumi/" in paths && "Pictures/Lumi" in paths)
        assertFalse("Pictures/Lumina/" in paths || "Pictures/Lumi/sub/" in paths)
        val (legacy, patterns) = LumiGalleryStore.directorySelection(false, "/volume/Pictures")
        assertEquals("_data GLOB ? AND _data NOT GLOB ?", legacy)
        assertArrayEquals(arrayOf("/volume/Pictures/Lumi/*", "/volume/Pictures/Lumi/*/*"), patterns)
        assertFalse(legacy.contains("_display_name"))
        assertFalse("/volume/Pictures/DCIM/Lumix-01.jpg".startsWith(patterns.first().removeSuffix("*")))
    }

    @Test fun deletedRowFromSlowQueryCannotWinAfterDeleteOrReopen() {
        val queries = GalleryQueries()
        val beforeDelete = queries.begin()
        queries.begin()
        val duringDelete = queries.begin()
        val afterDelete = queries.begin()
        assertFalse(queries.isLatest(beforeDelete))
        assertFalse(queries.isLatest(duringDelete))
        assertTrue(queries.isLatest(afterDelete))
        val reopened = queries.begin()
        assertFalse(queries.isLatest(afterDelete))
        assertTrue(queries.isLatest(reopened))
    }

    @Test fun previewDecodeEnforcesBudgetAtOddAndExactEdges() {
        for ((edge, sample) in mapOf(1 to 1, 1600 to 1, 1601 to 2, 3199 to 2, 3200 to 2, 3201 to 4)) {
            assertEquals(sample, PostShotRecrop.previewSampleSize(edge, 1600))
            assertTrue((edge + sample - 1) / sample <= 1600)
        }
    }
}
