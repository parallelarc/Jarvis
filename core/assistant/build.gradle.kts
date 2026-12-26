plugins {
    id("jarvis.android.library")
}

android {
    namespace = "com.parallelarc.jarvis.core.assistant"
}

dependencies {
    api(project(":core:connection"))
    // The photo for a visual question comes over airship.
    implementation(project(":core:media"))
    implementation(libs.okhttp)
    testImplementation("junit:junit:4.13.2")
}
