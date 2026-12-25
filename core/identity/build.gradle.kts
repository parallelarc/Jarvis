import java.util.Properties

plugins {
    id("jarvis.android.library")
    alias(libs.plugins.kotlin.serialization)
}

// Meta's app tokens are not in the repository: they come from local.properties, or from the CI's secrets.
val localProperties = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties"))
    .asText.orNull
    ?.let { text -> Properties().apply { load(text.reader()) } }

fun metaToken(name: String): String {
    val legacy = name.replaceFirst("JARVIS_", "VISOR_")
    return providers.environmentVariable(name).orNull
        ?: providers.environmentVariable(legacy).orNull
        ?: localProperties?.getProperty(name)
        ?: localProperties?.getProperty(legacy).orEmpty()
}

android {
    namespace = "com.parallelarc.jarvis.core.identity"

    defaultConfig {
        buildConfigField("String", "META_HW_TOKEN", "\"${metaToken("JARVIS_META_HW_TOKEN")}\"")
        buildConfigField("String", "META_AR_TOKEN", "\"${metaToken("JARVIS_META_AR_TOKEN")}\"")
        buildConfigField("String", "META_FRL_TOKEN", "\"${metaToken("JARVIS_META_FRL_TOKEN")}\"")
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    // api: this module's API exposes session types.
    api(project(":core:session"))

    implementation(libs.bouncycastle)
    implementation(libs.kotlinx.serialization.json)
}
