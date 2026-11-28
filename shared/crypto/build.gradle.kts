// L1 暗号コア。libsodium は公式 tarball を native/build-libsodium.sh で自前ビルドし、
// JVM は JNA、iOS は cinterop(静的リンク)で呼ぶ(S-1b / ADR-002 新方針)。
// 先に shared/crypto/native/build-libsodium.sh を実行して native/out/<target>/ を作ること。
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val nativeOut = layout.projectDirectory.dir("native/out")

kotlin {
    jvmToolchain(21)
    jvm()

    fun KotlinNativeTarget.sodium(dirName: String) {
        compilations.getByName("main").cinterops.create("sodium") {
            defFile(project.file("src/nativeInterop/cinterop/sodium.def"))
            val root = nativeOut.dir(dirName).asFile
            includeDirs(root.resolve("include"))
            // libsodium.a の置き場。def の staticLibraries と組み合わせて .a を klib に取り込む
            extraOpts("-libraryPath", root.resolve("lib").absolutePath)
        }
    }
    iosSimulatorArm64 { sodium("ios-sim-arm64") }
    iosArm64 { sodium("ios-arm64") }

    compilerOptions {
        // expect object の Beta 警告を抑える(動作に影響しない)
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":shared:testvectors"))
        }
        jvmMain.dependencies {
            implementation(libs.jna)
        }
    }
}

// JVM テスト: ホスト向け共有ライブラリのパスを渡す(macOS arm64 は .dylib、Linux は .so)。
// 上書き: -Pgkx.sodium.path=<絶対パス> または環境変数 GKX_SODIUM_LIB
val hostLib: String = (findProperty("gkx.sodium.path") as String?)
    ?: System.getenv("GKX_SODIUM_LIB")
    ?: run {
        val os = System.getProperty("os.name").lowercase()
        if (os.contains("mac")) nativeOut.file("macos-arm64/lib/libsodium.dylib").asFile.absolutePath
        else nativeOut.file("linux/lib/libsodium.so").asFile.absolutePath
    }
tasks.withType<Test>().configureEach {
    systemProperty("gkx.sodium.path", hostLib)
}
