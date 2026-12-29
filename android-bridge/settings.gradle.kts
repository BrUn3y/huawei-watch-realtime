pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // RootEncoder (RTMP/RTMPS para Instagram Live) solo se publica
        // en JitPack; licencia Apache-2.0.
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "hr-bridge"
include(":app")
