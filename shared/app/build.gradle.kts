plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvmToolchain(21)
    jvm()
    iosSimulatorArm64()
    iosArm64()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared:domain"))
            implementation(project(":shared:storage"))
            implementation(project(":shared:sync"))
            implementation(project(":shared:crypto"))
            implementation(project(":shared:platform"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
