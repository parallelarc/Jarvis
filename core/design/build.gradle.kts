plugins {
    id("jarvis.android.library")
    id("jarvis.android.compose")
}

android {
    namespace = "com.parallelarc.jarvis.core.design"
}

dependencies {
    // MaterialTheme, fed Visor's colours and type in Theme.kt.
    implementation(libs.androidx.compose.material3)
}
