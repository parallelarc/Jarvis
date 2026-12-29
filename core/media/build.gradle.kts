plugins {
    id("jarvis.android.library")
}

android {
    namespace = "com.parallelarc.jarvis.core.media"
}

dependencies {
    api(project(":core:connection"))
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.effect)
    implementation(libs.androidx.media3.common)
    testImplementation("junit:junit:4.13.2")
}
