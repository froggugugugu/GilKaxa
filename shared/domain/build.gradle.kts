// L2 ドメイン。鍵階層・保管庫・アイテム・版管理・競合ルール・権限(純粋ロジック)。暗号は shared/crypto の公開 API だけを使う。
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// protocol/vectors の JSON を commonTest の Kotlin 定数へ変換する(iOS テストはリソースを読めないため)。
// 正は JSON(手で編集しない)。生成の仕組みは shared/crypto/build.gradle.kts と同じ。
val vectorNames = listOf("item_aead", "rollback_detection", "version_sequence", "seal", "e_wrap", "restore_acceptance", "member_roster", "key_rotation", "vault_key_wrap_v2", "family_recovery_state", "family_recovery_share", "item_retention")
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
        val dir = outDir.get().asFile.resolve("gkx/domain").also { it.mkdirs() }
        // JVM のクラスファイルは 1 つの文字列定数を UTF-8 で 65535 バイトまでしか持てない。大きい JSON は分けてつなぐ
        val body = vectorNames.joinToString("\n") { n ->
            val text = srcDir.file("$n.json").asFile.readText()
            if (text.length <= 16000) "    const val ${ident(n)}: String = \"${esc(text)}\""
            else "    val ${ident(n)}: String = listOf(" + text.chunked(16000).joinToString(", ") { "\"${esc(it)}\"" } + ").joinToString(\"\")"
        }
        dir.resolve("VectorFiles.kt").writeText(
            "package gkx.domain\n\n// 自動生成(shared/domain/build.gradle.kts の generateVectorSources)。protocol/vectors/*.json の内容。\n" +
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

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared:crypto"))
        }
        commonTest {
            kotlin.srcDir(generateVectorSources)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

// JVM テスト: crypto と同じくホスト向け libsodium のパスを渡す(上書き: -Pgkx.sodium.path / 環境変数 GKX_SODIUM_LIB)。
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
