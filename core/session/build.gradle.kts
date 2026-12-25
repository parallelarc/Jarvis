plugins {
    id("jarvis.android.library")
}

android {
    namespace = "com.parallelarc.jarvis.core.session"
}

dependencies {
    api(project(":core:protocol"))
    api(project(":core:transport"))
}
