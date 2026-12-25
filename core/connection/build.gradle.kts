plugins {
    id("jarvis.android.library")
}

android {
    namespace = "com.parallelarc.jarvis.core.connection"
}

dependencies {
    // api rather than implementation: this module's public API is made of the layers below it.
    api(project(":core:identity"))
}
