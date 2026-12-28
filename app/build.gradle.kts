import com.android.build.api.variant.FilterConfiguration
import com.android.aapt.Resources
import com.android.apksig.ApkVerifier
import com.android.tools.build.bundletool.model.AndroidManifest
import java.io.OutputStream
import java.security.KeyStore
import java.util.jar.JarFile
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val modelSettings = listOf("LUMI_LLM_BASE_URL", "LUMI_LLM_MODEL", "LUMI_LLM_API_KEY")
val gatewaySettings = listOf("LUMI_GATEWAY_URL", "LUMI_GATEWAY_MODEL", "LUMI_GATEWAY_TOKEN")
val localSettings = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.reader()?.use { load(it) }
}

fun rawSetting(key: String): String =
    System.getenv(key)?.takeIf { it.isNotBlank() } ?: localSettings.getProperty(key).orEmpty()

fun buildSetting(key: String): String {
    val clean = rawSetting(key).trim().takeUnless { s -> s.any(Char::isISOControl) }.orEmpty()
    return "\"" + clean.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

val releaseStoreFilePath = rawSetting("LUMI_SIGNING_STORE_FILE")
val releaseStorePassword = rawSetting("LUMI_SIGNING_STORE_PASSWORD")
val releaseKeyAlias = rawSetting("LUMI_SIGNING_KEY_ALIAS")
val releaseKeyPassword = rawSetting("LUMI_SIGNING_KEY_PASSWORD")
val hasReleaseSigning = releaseStoreFilePath.isNotBlank() &&
    file(releaseStoreFilePath).isFile &&
    releaseStorePassword.isNotBlank() &&
    releaseKeyAlias.isNotBlank() &&
    releaseKeyPassword.isNotBlank()

// AGP 8.10 builds a bundle from one base manifest. ABI APKs require three manifests.
val bundleBuild = gradle.startParameter.taskNames.any {
    it.substringAfterLast(':') in setOf("bundle", "bundleDebug", "bundleRelease")
}
gradle.taskGraph.whenReady {
    val packagingApks = allTasks.any { it.path in setOf(":app:packageDebug", ":app:packageRelease") }
    val packagingBundle = allTasks.any { it.path in setOf(":app:packageDebugBundle", ":app:packageReleaseBundle") }
    check(!(packagingApks && bundleBuild) && (!packagingBundle || bundleBuild)) {
        "Build APKs and bundles separately: ./gradlew :app:assembleRelease then ./gradlew :app:bundleRelease"
    }
}

android {
    namespace = "com.lumi.camera"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    // MediaPipe reads immutable slices of the APK using AssetManager.openFd().
    androidResources {
        noCompress += listOf("tflite", "task")
    }

    defaultConfig {
        applicationId = "com.lumi.camera"
        minSdk = 26
        targetSdk = 36
        versionCode = 110
        versionName = "0.4.5"
        modelSettings.forEach { buildConfigField("String", it, "\"\"") }
        gatewaySettings.forEach { buildConfigField("String", it, buildSetting(it)) }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFilePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        named("debug") {
            modelSettings.forEach { key ->
                buildConfigField("String", key, buildSetting(key))
            }
        }
        named("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // Produce lean per-ABI APKs (~45-55 MB instead of ~133 MB universal APK) for direct/beta distribution,
    // while keeping Android App Bundle (.aab) splits cleanly enabled when running bundle* tasks.
    splits {
        abi {
            isEnable = !bundleBuild
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    bundle {
        abi { enableSplit = true }
        density { enableSplit = true }
        language { enableSplit = true }
    }

    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Assign deterministic, strictly distinct versionCodes per ABI split (arm64-v8a > armeabi-v7a)
// so multi-APK store/beta distribution never rejects duplicate versionCodes.
val abiVersionOffsets = mapOf(
    "armeabi-v7a" to 1,
    "arm64-v8a" to 2,
    "x86_64" to 3,
)
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters.find { it.filterType == FilterConfiguration.FilterType.ABI }?.identifier
            val offset = abiVersionOffsets[abi]
            if (offset != null) {
                val baseCode = output.versionCode.get()
                output.versionCode.set(baseCode + offset)
            }
        }
    }
}
// Run after building each channel. This task verifies the files intended for publication.
tasks.register("verifyReleaseArtifacts") {
    mustRunAfter(":app:assembleRelease", ":app:bundleRelease")
    group = "verification"
    description = "Verify the signed release AAB and the three ABI APKs before publication"
    val output = layout.buildDirectory.dir("outputs")
    val base = requireNotNull(android.defaultConfig.versionCode)
    val version = requireNotNull(android.defaultConfig.versionName)
    val application = requireNotNull(android.defaultConfig.applicationId)
    val aapt = File(androidComponents.sdkComponents.sdkDirectory.get().asFile,
        "build-tools/${android.buildToolsVersion}/aapt")
    doLast {
        check(hasReleaseSigning) { "Configure LUMI_SIGNING_STORE_FILE, STORE_PASSWORD, KEY_ALIAS and KEY_PASSWORD for publication." }
        check(base > 103 && base % 10 == 0) { "Reserve a new version-code block above the previous release." }
        val signer = KeyStore.getInstance(file(releaseStoreFilePath), releaseStorePassword.toCharArray())
            .getCertificate(releaseKeyAlias) ?: error("Release signing alias has no certificate")
        val dir = output.get().asFile
        val apkDir = dir.resolve("apk/release")
        val expected = abiVersionOffsets.mapKeys { (abi, _) -> "app-$abi-release.apk" }
        check(apkDir.listFiles().orEmpty().filter { it.extension == "apk" }.map { it.name }.toSet() == expected.keys) {
            "Expected exactly three signed ABI APKs in $apkDir"
        }
        for ((abi, offset) in abiVersionOffsets) {
            val apk = apkDir.resolve("app-$abi-release.apk")
            val result = ApkVerifier.Builder(apk).build().verify()
            check(result.isVerified && result.signerCertificates == listOf(signer)) { "Invalid release signature: ${apk.name}" }
            val badging = providers.exec { commandLine(aapt, "dump", "badging", apk) }.standardOutput.asText.get()
            check("package: name='$application' versionCode='${base + offset}' versionName='$version'" in badging &&
                badging.lineSequence().any { it.trim() == "native-code: '$abi'" }) { "Unexpected manifest or ABI: ${apk.name}" }
            logger.lifecycle("${apk.name} verified ($version, ${base + offset})")
        }
        val bundle = dir.resolve("bundle/release/app-release.aab")
        JarFile(bundle, true).use { jar ->
            val manifest = AndroidManifest.create(Resources.XmlNode.parseFrom(
                jar.getInputStream(jar.getJarEntry("base/manifest/AndroidManifest.xml"))))
            check(manifest.packageName == application && manifest.versionCode.orElse(-1) == base &&
                manifest.versionName.orElse("") == version) { "Unexpected AAB version or package" }
            val abis = mutableSetOf<String>()
            for (entry in jar.entries()) {
                if (entry.isDirectory || entry.name.startsWith("META-INF/")) continue
                jar.getInputStream(entry).use { it.transferTo(OutputStream.nullOutputStream()) }
                check(entry.codeSigners?.singleOrNull()?.signerCertPath?.certificates?.firstOrNull() == signer) {
                    "Invalid AAB entry signature: ${entry.name}"
                }
                if (entry.name.startsWith("base/lib/")) abis += entry.name.split('/')[2]
            }
            // Play also serves 32-bit x86, which has no standalone GitHub APK.
            check(abis == abiVersionOffsets.keys + "x86") { "Unexpected AAB ABIs: $abis" }
        }
        logger.lifecycle("${bundle.name} verified ($version, $base)")
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    val cameraX = "1.5.2"
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("androidx.camera:camera-extensions:$cameraX")
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.mlkit:object-detection:17.0.2")
    implementation("com.google.mediapipe:tasks-vision:0.10.35")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    testImplementation("junit:junit:4.13.2")
}
