// S-1 スパイク(使い捨て): KMP + ionspin libsodium bindings の動作検証
plugins {
    kotlin("multiplatform") version "2.4.21"
}

kotlin {
    jvmToolchain(21)
    jvm()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            implementation("com.ionspin.kotlin:multiplatform-crypto-libsodium-bindings:0.9.6")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

tasks.withType<AbstractTestTask>().configureEach {
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
