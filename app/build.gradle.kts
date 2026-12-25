plugins {
    id("jarvis.android.application")
    id("jarvis.android.compose")
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.parallelarc.jarvis"

    defaultConfig {
        applicationId = "com.macedonga.visor.lab"
        // Preserve the installed application identity and allow local version overrides.
        versionCode = (providers.environmentVariable("JARVIS_VERSION_CODE").orElse(providers.environmentVariable("VISOR_VERSION_CODE"))).orNull?.toInt() ?: 19
        versionName = (providers.environmentVariable("JARVIS_VERSION_NAME").orElse(providers.environmentVariable("VISOR_VERSION_NAME"))).orNull ?: "0.1.0"
        buildConfigField("boolean", "TAGGED", (providers.environmentVariable("JARVIS_VERSION_NAME").orElse(providers.environmentVariable("VISOR_VERSION_NAME"))).isPresent.toString())
        val seedToken = providers.fileContents(rootProject.layout.projectDirectory.file("secrets/jarvis.token"))
            .asText.orNull?.trim().orEmpty().replace("\"", "")
        val seedUrl = providers.environmentVariable("JARVIS_SEED_URL").orNull
            ?: providers.exec { commandLine("ipconfig", "getifaddr", "en0") }.standardOutput.asText.orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { "http://$it:18768" }
            ?: "http://127.0.0.1:18768"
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
}
