import java.net.URI
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.ZonedDateTime

plugins {
    id("jarvis.android.application")
    id("jarvis.android.compose")
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

val webProbe = providers.gradleProperty("webProbe").orNull == "true"
if (webProbe) {
    layout.buildDirectory.set(layout.projectDirectory.dir("build/web-probe"))
}

fun gitOutput(vararg args: String): String =
    providers.exec {
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.orNull?.trim().orEmpty()

fun stripLeadingTagV(raw: String): String =
    if (raw.startsWith("v") && raw.getOrNull(1)?.isDigit() == true) raw.substring(1) else raw

// Tag format: vYY.MMDD.HHMM (or vYY.MMDD.HHMM.N for multiple tags within the same minute, UTC+8).
// Maps to monotonically increasing Int32 versionCode = floor(epochSeconds / 60) * 10 + N (~3.0e8, >350 years headroom).
val calverTagRegex = Regex("""^v?(\d{2})\.(\d{2})(\d{2})\.(\d{2})(\d{2})(?:\.(\d+))?(?:-(\d+)-g[0-9a-fA-F]+)?$""")

fun deriveVersionCode(versionLabel: String, commitEpochSec: Long?): Int {
    val commitCode = commitEpochSec?.let { ((it / 60L) * 10L).toInt() }
    val m = calverTagRegex.matchEntire(versionLabel.trim())
    if (m != null) {
        val yy = m.groupValues[1].toInt()
        val month = m.groupValues[2].toInt()
        val day = m.groupValues[3].toInt()
        val hour = m.groupValues[4].toInt()
        val minute = m.groupValues[5].toInt()
        val seq = (m.groupValues[6].toIntOrNull() ?: 0).coerceIn(0, 9)
        val ahead = m.groupValues[7].toIntOrNull() ?: 0
        val tagCode = runCatching {
            val epochMin = ZonedDateTime.of(2000 + yy, month, day, hour, minute, 0, 0, ZoneOffset.ofHours(8)).toEpochSecond() / 60L
            (epochMin * 10L + seq).toInt()
        }.getOrNull()
        if (tagCode != null) {
            return if (ahead > 0 && commitCode != null) maxOf(tagCode, commitCode) else tagCode
        }
    }
    return commitCode ?: 19
}

val envVersionName = (providers.environmentVariable("JARVIS_VERSION_NAME").orElse(providers.environmentVariable("VISOR_VERSION_NAME"))).orNull?.trim()?.takeIf { it.isNotEmpty() }
val envVersionCode = (providers.environmentVariable("JARVIS_VERSION_CODE").orElse(providers.environmentVariable("VISOR_VERSION_CODE"))).orNull?.trim()?.toIntOrNull()
val gitDescribeRaw = gitOutput("describe", "--tags", "--always")
val gitExactTagRaw = gitOutput("describe", "--tags", "--exact-match", "HEAD")
val gitHeadEpochSec = gitOutput("log", "-1", "--format=%ct").toLongOrNull()
val resolvedVersionName = stripLeadingTagV(envVersionName ?: gitDescribeRaw.ifEmpty { "dev" })
val resolvedVersionCode = envVersionCode ?: deriveVersionCode(resolvedVersionName, gitHeadEpochSec)
val resolvedIsTagged = envVersionName != null || gitExactTagRaw.isNotEmpty()
val neuBundle = rootProject.file(".gradle/neutts")
val hasNeuTts = neuBundle.isDirectory

// Pinned sherpa-onnx JNI, Silero VAD and 3D-Speaker CAM++. No network access at runtime.
val ownerBundle = rootProject.layout.projectDirectory.dir(".gradle/jarvis-owner-v1")
val prepareOwnerVoice = tasks.register("prepareOwnerVoice") {
    val root = ownerBundle.asFile
    val artifacts = mapOf(
        "sherpa.aar" to ("v1.12.14/sherpa-onnx-static-link-onnxruntime-1.12.14.aar" to
            "05532ae681f14f13e22642db950b96ba20326db0d3da4fabf0b058ad6cd41f66"),
        "assets/voice/owner.onnx" to ("speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx" to
            "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25"),
        "assets/voice/vad.onnx" to ("asr-models/silero_vad.onnx" to
            "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"),
    )
    inputs.property("artifacts", artifacts.toString())
    outputs.files(artifacts.keys.map { root.resolve(it) })
    doLast {
        fun checksum(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        artifacts.forEach { (name, artifact) ->
            val target = root.resolve(name)
            val (path, sha) = artifact
            if (target.isFile && checksum(target) == sha) return@forEach
            root.mkdirs()
            val tmp = File.createTempFile("download", ".part", root)
            try {
                val source = URI("https://github.com/k2-fsa/sherpa-onnx/releases/download/$path").toURL()
                source.openConnection().apply { connectTimeout = 15000; readTimeout = 60000 }
                    .getInputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                check(checksum(tmp) == sha) { "Voice artifact checksum mismatch: $name" }
                target.parentFile.mkdirs()
                check(tmp.renameTo(target)) { "Could not install $name" }
            } finally {
                tmp.delete()
            }
        }
    }
}
tasks.named("preBuild").configure { dependsOn(prepareOwnerVoice) }

android {
    sourceSets.named("main") { assets.srcDir(files(ownerBundle.dir("assets")).builtBy(prepareOwnerVoice)) }
    androidResources.noCompress += "onnx"
    testOptions.unitTests.isIncludeAndroidResources = true
    namespace = "com.parallelarc.jarvis"

    defaultConfig {
        applicationId = "com.macedonga.visor.lab"
        buildConfigField("boolean", "HAS_NEUTTS", hasNeuTts.toString())
        // Preserve the installed application identity and derive version metadata automatically from Git tags.
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
        buildConfigField("boolean", "TAGGED", resolvedIsTagged.toString())
        val seedUrl = providers.environmentVariable("JARVIS_SEED_URL").orNull?.trim().orEmpty().replace("\"", "")
        val envSeedToken = providers.environmentVariable("JARVIS_SEED_TOKEN").orNull
        val seedToken = when {
            envSeedToken != null -> envSeedToken.trim().replace("\"", "")
            seedUrl.isNotEmpty() ->
                providers.fileContents(rootProject.layout.projectDirectory.file("secrets/jarvis.token")).asText.orNull?.trim().orEmpty().replace("\"", "")
            else -> ""
        }
        buildConfigField("String", "JARVIS_SEED_URL", "\"$seedUrl\"")
        buildConfigField("String", "JARVIS_SEED_TOKEN", "\"$seedToken\"")
    }

    // The release key comes from the environment: the CI's secrets, or a shell that exports the same names.
    // It is PKCS12, so the key has the keystore's password.
    val keystore = (providers.environmentVariable("JARVIS_KEYSTORE").orNull ?: providers.environmentVariable("VISOR_KEYSTORE").orNull)?.let(::file)
        ?.also { require(it.exists()) { "JARVIS_KEYSTORE points at a missing file: $it" } }
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = keystore
                storePassword = providers.environmentVariable("JARVIS_KEYSTORE_PASSWORD").orElse(providers.environmentVariable("VISOR_KEYSTORE_PASSWORD")).get()
                keyAlias = providers.environmentVariable("JARVIS_KEY_ALIAS").orElse(providers.environmentVariable("VISOR_KEY_ALIAS")).get()
                keyPassword = providers.environmentVariable("JARVIS_KEYSTORE_PASSWORD").orElse(providers.environmentVariable("VISOR_KEYSTORE_PASSWORD")).get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
            // Phones only; the emulator runs debug builds.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
    }

    // Only include the verified local bundle produced by app/prepare-neutts.sh.
    if (hasNeuTts) {
        check(neuBundle.resolve("assets/neutts/manifest.json").isFile() &&
            neuBundle.resolve("lib/arm64-v8a/libjarvis_neutts.so").isFile()) { "Incomplete NeuTTS bundle" }
        check(neuBundle.resolve("assets/neutts").listFiles()?.filter { it.extension == "mtv" }?.singleOrNull()?.name == "mei.mtv") {
            "Rebuild the Mei voice bundle with app/prepare-neutts.sh"
        }
        sourceSets.getByName("main") {
            assets.srcDir(neuBundle.resolve("assets"))
            jniLibs.srcDir(neuBundle.resolve("lib"))
        }
        androidResources.noCompress += "gguf"
    }

    // Shell-only experiments are absent from every standard APK.
    if (webProbe) {
        sourceSets.getByName("release") {
            manifest.srcFile("src/webProbe/AndroidManifest.xml")
            kotlin.directories.add("src/webProbe/kotlin")
            kotlin.directories.add("src/webProbe/shared")
        }
        sourceSets.getByName("testDebug") {
            kotlin.directories.add("src/webProbe/shared")
            kotlin.directories.add("src/webProbe/test")
        }
    }

    buildFeatures { buildConfig = true }

    // The glasses' model, stored uncompressed so the stage reads it without inflating.
    androidResources {
        noCompress += "glb"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(files(ownerBundle.file("sherpa.aar")).builtBy(prepareOwnerVoice))
    implementation(project(":core:design"))
    implementation(project(":core:protocol"))
    implementation(project(":core:transport"))
    implementation(project(":core:session"))
    implementation(project(":core:identity"))
    implementation(project(":core:connection"))
    implementation(project(":core:media"))
    implementation(project(":core:settings"))
    implementation(project(":core:assistant"))
    implementation(libs.okhttp)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.browser)
    implementation(libs.glasses.kit)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)
    implementation(libs.androidx.media)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    implementation(libs.filament.android)
    implementation(libs.gltfio.android)

    // The Android build is the .aar; the module's main artifact is the desktop jar.
    implementation(libs.zstd.jni) {
        artifact {
            type = "aar"
            extension = "aar"
        }
    }

    implementation(libs.hilt.android)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    ksp(libs.hilt.compiler)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
