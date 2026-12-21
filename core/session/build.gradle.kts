plugins {
    id("visor.android.library")
}

android {
    namespace = "com.macedonga.visor.core.session"
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    api(project(":core:protocol"))
    api(project(":core:transport"))
}
