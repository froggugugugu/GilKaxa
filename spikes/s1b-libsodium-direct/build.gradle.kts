// S-1b スパイク(使い捨て): libsodium 公式 tarball を自前ビルド -> JVM は JNA、iOS は cinterop(静的リンク)
// 先に native/build-libsodium.sh を実行して native/out/<target>/ を作ること。
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    kotlin("multiplatform") version "2.4.21"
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

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmMain.dependencies {
            implementation("net.java.dev.jna:jna:5.19.1")
        }
    }
}

// JVM テスト: ホスト向け共有ライブラリのパスを渡す(macOS arm64 は .dylib、Linux は .so)
val hostLib = run {
    val os = System.getProperty("os.name").lowercase()
    if (os.contains("mac")) nativeOut.file("macos-arm64/lib/libsodium.dylib").asFile
    else nativeOut.file("linux/lib/libsodium.so").asFile
}
tasks.withType<Test>().configureEach {
    systemProperty("gkx.sodium.path", hostLib.absolutePath)
}

tasks.withType<AbstractTestTask>().configureEach {
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
