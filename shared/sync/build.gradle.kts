// L3 同期。署名付き API クライアント・規約バージョン確認・同期エンジン。復号しない(依存は domain / platform のみ)。
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// protocol/vectors の JSON を commonTest の Kotlin 定数へ変換する(iOS テストはリソースを読めないため)。
// 正は JSON(手で編集しない)。生成の仕組みは shared/domain/build.gradle.kts と同じ。
val vectorNames = listOf("request_signature", "proto_negotiation", "version_sequence", "restore_acceptance", "restore_declaration")
val generateVectorSources = tasks.register("generateVectorSources") {
    val srcDir = rootProject.layout.projectDirectory.dir("protocol/vectors")
    val outDir = layout.buildDirectory.dir("generated/vectors/commonTest/kotlin")
    inputs.files(vectorNames.map { srcDir.file("$it.json") })
    outputs.dir(outDir)
    doLast {
        fun esc(s: String) = buildString {
            for (c in s) when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '$' -> append("\\$")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
        fun ident(n: String) = n.split('_').mapIndexed { i, w -> if (i == 0) w else w.replaceFirstChar { it.uppercase() } }.joinToString("")
        val dir = outDir.get().asFile.resolve("gkx/sync").also { it.mkdirs() }
        // JVM のクラスファイルは 1 つの文字列定数を UTF-8 で 65535 バイトまでしか持てない。大きい JSON は分けてつなぐ
        val body = vectorNames.joinToString("\n") { n ->
            val text = srcDir.file("$n.json").asFile.readText()
            if (text.length <= 16000) "    const val ${ident(n)}: String = \"${esc(text)}\""
            else "    val ${ident(n)}: String = listOf(" + text.chunked(16000).joinToString(", ") { "\"${esc(it)}\"" } + ").joinToString(\"\")"
        }
        dir.resolve("VectorFiles.kt").writeText(
            "package gkx.sync\n\n// 自動生成(shared/sync/build.gradle.kts の generateVectorSources)。protocol/vectors/*.json の内容。\n" +
                "internal object VectorFiles {\n$body\n}\n",
        )
    }
}

kotlin {
    jvmToolchain(21)
    jvm()
    iosSimulatorArm64()
    iosArm64()
    macosArm64()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared:domain"))
            implementation(project(":shared:platform"))
        }
        commonTest {
            kotlin.srcDir(generateVectorSources)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            // テスト専用: SHA-256 は crypto の Hashes を使う(main は crypto に依存しない。sync は復号しない)
            implementation(project(":shared:crypto"))
        }
        // 相互運用テスト(T39。Kotlin ↔ Go の署名交換と Docker 上の実サーバーとの結合)。テスト専用の依存なので checkLayers の対象外。
        // 循環は無い: app の main は sync の main に依存し、sync の jvmTest だけが app に依存する。
        jvmTest.dependencies {
            implementation(project(":shared:app"))
            implementation(project(":shared:storage"))
        }
    }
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

// 失敗したテストの名前と例外を、コンソールにも出す(-q でも出す。CI のログだけで、どのテストがなぜ落ちたかを追えるようにする)。
tasks.withType<Test>().configureEach {
    testLogging {
        events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED)
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        quiet {
            events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED)
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}

// make interop-test が渡す環境変数(GKX_INTEROP_DIR / GKX_INTEROP_IMAGE)を入力にして、値が変わったらテストを再実行する。
tasks.withType<Test>().configureEach {
    listOf("GKX_INTEROP_DIR", "GKX_INTEROP_IMAGE", "GKX_INTEROP_NONCE").forEach {
        inputs.property(it, providers.environmentVariable(it).orElse(""))
    }
}
