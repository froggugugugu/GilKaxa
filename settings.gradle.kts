rootProject.name = "gilkaxa"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

// ARCH §4: 共通部(Kotlin Multiplatform)。apps/ は M1 後半で別途追加する。
include(
    ":shared:crypto",
    ":shared:domain",
    ":shared:storage",
    ":shared:sync",
    ":shared:app",
    ":shared:platform",
    ":shared:testvectors",
)
