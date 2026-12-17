package com.lumi.camera.camera

import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.TrackedFace
import org.junit.Assert.*
import org.junit.Test

class Round7Wave2ExposureAndMeteringTest {
    private val caps = CameraCapabilities(isoRange = 50..800, shutterRangeNs = 1_000_000L..50_000_000L,
        evStep = 1f / 3f, supportsManualSensor = true)
    private val meter = ExposureBaseline(200, 10_000_000L, evIndex = 3)

    @Test fun d1ShutterLockSubtractsPositiveAndNegativeMeteredEv() {
        fun iso(index: Int, target: Float) = ExposureSolver.resolve(
            ManualExposureSettings(target, shutterNs = 10_000_000L), caps, meter.copy(evIndex = index)).manualIso
        assertEquals(200, iso(12, 4f))
        assertEquals(200, iso(3, 1f))
        assertEquals(100, iso(3, 0f))
        assertEquals(400, iso(-3, 0f))
        assertEquals(200, iso(-3, -1f))
        assertEquals(400, iso(0, 1f))
        assertEquals(50, iso(6, -2f))
        assertEquals(800, iso(-6, 2f))
    }

    @Test fun d1IsoLockClampsShutterAndAutoAndDoubleLockKeepTheirSemantics() {
        fun shutter(ev: Float) = ExposureSolver.resolve(ManualExposureSettings(ev, iso = 200), caps, meter).manualShutterNs
        assertEquals(10_000_000L, shutter(1f))
        assertEquals(5_000_000L, shutter(0f))
        assertEquals(1_000_000L, shutter(-3f))
        assertEquals(50_000_000L, ExposureSolver.resolve(ManualExposureSettings(3f, iso = 100), caps, meter).manualShutterNs)
        val auto = ExposureSolver.resolve(ManualExposureSettings(-1f), caps, meter)
        assertTrue(auto.aeAuto)
        assertEquals(-3, auto.evIndex)
        val both = ExposureSolver.resolve(ManualExposureSettings(-1f, 400, 10_000_000L), caps, meter)
        assertEquals(400, both.manualIso)
        assertEquals(10_000_000L, both.manualShutterNs)
    }

    private val faces = listOf(TrackedFace(11, FaceBox(.15,.32,.25,.48)), TrackedFace(22, FaceBox(.75,.32,.85,.48)))

    @Test fun d2MultiRegionAeAndAfStayInsideLockedFacesAtTheirSeparateLimits() {
        val regions = faceMeterRegions(faces, 1, 3)
        assertEquals(1, regions.count { it.af })
        assertEquals(2, regions.count { it.ae })
        assertEquals(faces.map { it.box }, regions.map { it.face })
        for (region in regions) assertTrue(faces.any {
            region.center.x in it.box.left..it.box.right && region.center.y in it.box.top..it.box.bottom
        })
        assertTrue(faceMeterRegions(faces, 0, 2).all { it.ae && !it.af })
        assertTrue(faceMeterRegions(faces, 1, 0).single().af)
        assertTrue(faceMeterRegions(faces, 0, 0).isEmpty())
    }

    @Test fun d2SingleRegionChoosesSameMemberAfterReorderOrCrossing() {
        val first = faceMeterRegions(faces, 1, 1).single()
        assertEquals(first, faceMeterRegions(faces.reversed(), 1, 1).single())
        assertTrue(first.af && first.ae)
        assertEquals(.20, first.center.x, 1e-9)
        val crossing = listOf(faces[1].copy(box = faces[0].box), faces[0].copy(box = faces[1].box))
        assertEquals(.80, faceMeterRegions(crossing, 1, 1).single().center.x, 1e-9)
    }

    private val calibration = LensWhiteBalance(2f, 1f, 1f, 1.5f,
        listOf(12,10, -2,10, 0,1, -1,10, 13,10, -2,10, 0,1, -1,10, 11,10))

    @Test fun d5NeutralPreservesCalibratedGainsAndExactNonIdentityMatrix() {
        assertEquals(calibration, ExposureSolver.manualWhiteBalance(5200, calibration))
        for (k in listOf(3200, 6800)) {
            val wb = ExposureSolver.manualWhiteBalance(k, calibration)!!
            val (r,g,b) = ExposureSolver.kelvinToRgbGains(k)
            assertEquals(2f * r, wb.red, 0f)
            assertEquals(g, wb.greenEven, 0f)
            assertEquals(g, wb.greenOdd, 0f)
            assertEquals(1.5f * b, wb.blue, 0f)
            assertEquals(calibration.transform, wb.transform)
        }
    }

    @Test fun d5AbsentAndInvalidCalibrationLeaveManualRequestEmpty() {
        val logical = caps.copy(logicalMultiCamera = true)
        val sample = FocalReadings.MeteredWhiteBalance(calibration = calibration)
        assertNull(sample.forCamera(logical))
        assertEquals(calibration, sample.copy(physicalId = "wide").forCamera(logical))
        assertEquals(calibration, sample.forCamera(caps))
        assertNull(ExposureSolver.manualWhiteBalance(5200, null))
        assertNull(ExposureSolver.manualWhiteBalance(null, calibration))
        assertNull(ExposureSolver.manualWhiteBalance(5200, calibration.copy(red = Float.NaN)))
        assertNull(ExposureSolver.manualWhiteBalance(5200, calibration.copy(transform = List(18) { 0 })))
        assertNull(ExposureSolver.manualWhiteBalance(5200, calibration.copy(transform = List(18) { 1 })))
    }
}
