plugins {
    id("jarvis.android.library")
}

android {
    namespace = "com.parallelarc.jarvis.core.settings"
}

dependencies {
    api(project(":core:connection"))
    implementation(libs.flatbuffers.java)
    testImplementation("junit:junit:4.13.2")
}
