plugins {
    id("visor.android.library")
}

android {
    namespace = "com.macedonga.visor.core.assistant"
    buildFeatures { buildConfig = true }
    val labKey = providers.fileContents(rootProject.layout.projectDirectory.file("secrets/lab-p1.token"))
        .asText.orNull?.trim().orEmpty()
    require(labKey.isEmpty() || labKey.matches(Regex("[0-9a-f]{64}")))
    defaultConfig.buildConfigField("String", "LAB_KEY", "\"$labKey\"")
    fun localSetting(name: String) = providers.fileContents(
        rootProject.layout.projectDirectory.file("secrets/voice-lan.$name")
    ).asText.orNull.orEmpty().trim()
    val labCert = localSetting("crt").lineSequence().filterNot { it.startsWith("-----") }.joinToString("")
    val labHost = localSetting("host")
    require(labHost.matches(Regex("[0-9.]{0,15}")) && labCert.matches(Regex("[A-Za-z0-9+/=]*")))
    defaultConfig.buildConfigField("String", "LAB_CERT", "\"$labCert\"")
    defaultConfig.buildConfigField("String", "LAB_HOST", "\"$labHost\"")
}

dependencies {
    api(project(":core:connection"))
    // The photo for a visual question comes over airship.
    implementation(project(":core:media"))
    implementation(libs.okhttp)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
