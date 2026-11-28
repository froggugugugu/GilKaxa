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

// iOS テストリンク: storage の SQLite ドライバが libsqlite3 を要求する
kotlin.targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
    binaries.all { linkerOpts("-lsqlite3") }
}

// JVM テスト: crypto のテストが libsodium を JNA で読むため、ホスト向け共有ライブラリのパスを渡す
// (上書き: -Pgkx.sodium.path / 環境変数 GKX_SODIUM_LIB)。
val cryptoNativeOut = rootProject.layout.projectDirectory.dir("shared/crypto/native/out")
val hostLib: String = (findProperty("gkx.sodium.path") as String?)
    ?: System.getenv("GKX_SODIUM_LIB")
    ?: run {
        val os = System.getProperty("os.name").lowercase()
        if (os.contains("mac")) cryptoNativeOut.file("macos-arm64/lib/libsodium.dylib").asFile.absolutePath
        else cryptoNativeOut.file("linux/lib/libsodium.so").asFile.absolutePath
    }
tasks.withType<Test>().configureEach {
    systemProperty("gkx.sodium.path", hostLib)
}
