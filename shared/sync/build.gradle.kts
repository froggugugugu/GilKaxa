// L3 同期。署名付き API クライアント・規約バージョン確認・同期エンジン。復号しない(依存は domain / platform のみ)。
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// protocol/vectors の JSON を commonTest の Kotlin 定数へ変換する(iOS テストはリソースを読めないため)。
// 正は JSON(手で編集しない)。生成の仕組みは shared/domain/build.gradle.kts と同じ。
val vectorNames = listOf("request_signature", "proto_negotiation", "version_sequence")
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
        val body = vectorNames.joinToString("\n") { n ->
            "    const val ${ident(n)}: String = \"${esc(srcDir.file("$n.json").asFile.readText())}\""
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
        }
    }
}
