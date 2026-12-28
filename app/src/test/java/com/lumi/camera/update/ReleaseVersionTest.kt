package com.lumi.camera.update

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class ReleaseVersionTest {
    @Test fun packagedManifestCodesClearEveryPreviousChannelAndMatchAbi() {
        // processDebugResources builds these merged manifests before the JVM test task.
        val dir = File("build/intermediates/packaged_manifests/debug/processDebugManifestForPackage")
        val codes = mutableSetOf<Int>()
        for ((abi, offset) in mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "x86_64" to 3)) {
            val file = dir.resolve("$abi/AndroidManifest.xml")
            val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
            val code = root.getAttribute("android:versionCode").toInt()
            val version = root.getAttribute("android:versionName")
            assertEquals("0.4.5", version)
            assertTrue(AppUpdater.isNewerVersion("v$version", "0.4.0"))
            assertFalse(AppUpdater.isNewerVersion("v$version", version))
            assertEquals(110 + offset, code)
            assertTrue(code - offset > 103)
            assertTrue(codes.add(code))
            val features = root.getElementsByTagName("uses-feature")
            val required = (0 until features.length).associate {
                val attr = features.item(it).attributes
                attr.getNamedItem("android:name").nodeValue to attr.getNamedItem("android:required")?.nodeValue
            }
            assertEquals("true", required["android.hardware.camera.any"])
            assertEquals("false", required["android.hardware.camera"])
        }
    }
}
