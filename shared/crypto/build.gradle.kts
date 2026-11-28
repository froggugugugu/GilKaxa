// L1 暗号コア。libsodium は公式 tarball を native/build-libsodium.sh で自前ビルドし、
// JVM は JNA、iOS は cinterop(静的リンク)で呼ぶ(S-1b / ADR-002 新方針)。
// 先に shared/crypto/native/build-libsodium.sh を実行して native/out/<target>/ を作ること。
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val nativeOut = layout.projectDirectory.dir("native/out")

// protocol/vectors の JSON を commonTest の Kotlin 定数へ変換する(iOS テストはリソースを読めないため)。
// 正は JSON(手で編集しない。README の再生成手順に従う)。
val vectorNames = listOf("e_wrap", "admin_sign_wrap", "item_aead", "seal", "request_signature", "enroll_signature", "recovery_wrap", "recover_signature", "credentials_change")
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
        val dir = outDir.get().asFile.resolve("gkx/crypto").also { it.mkdirs() }
        val body = vectorNames.joinToString("\n") { n ->
            "    const val ${ident(n)}: String = \"${esc(srcDir.file("$n.json").asFile.readText())}\""
        }
        dir.resolve("VectorFiles.kt").writeText(
            "package gkx.crypto\n\n// 自動生成(shared/crypto/build.gradle.kts の generateVectorSources)。protocol/vectors/*.json の内容。\n" +
                "internal object VectorFiles {\n$body\n}\n",
        )
    }
}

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
        // protocol/vectors/*.json を Kotlin の文字列定数にした生成物(下の generateVectorSources)。JVM / iOS 共通で読める
        commonTest {
            kotlin.srcDir(generateVectorSources)
        }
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

// 静的検査(T30): shared/crypto 以外に暗号プリミティブの実装・直接呼び出しがないこと。
// 対象は shared/*(crypto 以外)と apps/ の Kotlin / Swift ソースのコード行(コメント行は除く)。
// Secure Enclave 用の Security.framework(SecKey 等)は端末鍵の保護で必要なので禁止しない(ARCH A.6)。
val checkNoPrimitivesOutsideCrypto = tasks.register("checkNoPrimitivesOutsideCrypto") {
    group = "verification"
    description = "shared/crypto 以外に暗号プリミティブの実装・直接呼び出しがないことを検査する(T30)"
    val root = rootProject.layout.projectDirectory.asFile
    inputs.files(fileTree(root) {
        include("shared/*/src/**/*.kt", "apps/**/*.swift", "apps/**/*.kt")
        exclude("shared/crypto/**", "**/build/**", "**/.build/**", "**/DerivedData/**")
    })
    doLast {
        val forbidden = listOf(
            Regex("""\b(import\s+)?(javax\.crypto|java\.security\.(MessageDigest|Signature|KeyPairGenerator|KeyFactory|SecureRandom))"""),
            Regex("""\bimport\s+(CryptoKit|CommonCrypto|Crypto|CryptoSwift)\b"""),
            Regex("""\bCC_(SHA|MD5)\w*\("""),
            Regex("""\bcom\.sun\.jna\b"""),
            Regex("""\blibsodium\b"""),
            Regex("""\b(crypto|sodium|randombytes)_[a-z0-9_]+\s*\("""),
            Regex("""(?i)chacha|poly1305|argon2|blake2|salsa20|curve25519"""),
            // SHA-256 の初期ハッシュ値・先頭ラウンド定数(自前実装の検出。テストのソースも対象)
            Regex("""(?i)\b(0x)?(6a09e667|bb67ae85|3c6ef372|a54ff53a|428a2f98|71374491)\b"""),
        )
        val violations = mutableListOf<String>()
        fileTree(root) {
            include("shared/*/src/**/*.kt", "apps/**/*.swift", "apps/**/*.kt")
            exclude("shared/crypto/**", "**/build/**", "**/.build/**", "**/DerivedData/**")
        }.forEach { f ->
            var inBlock = false
            f.readLines().forEachIndexed { i, raw ->
                val line = raw.trim()
                if (inBlock) { if ("*/" in line) inBlock = false; return@forEachIndexed }
                if (line.startsWith("/*")) { if ("*/" !in line) inBlock = true; return@forEachIndexed }
                if (line.startsWith("//") || line.startsWith("*")) return@forEachIndexed
                val code = line.substringBefore("//")
                forbidden.firstOrNull { it.containsMatchIn(code) }?.let {
                    violations += "${f.relativeTo(root)}:${i + 1}: ${line.take(100)}"
                }
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("checkNoPrimitivesOutsideCrypto: NG\n" + violations.joinToString("\n"))
        }
        println("checkNoPrimitivesOutsideCrypto: OK")
    }
}
tasks.matching { it.name == "allTests" || it.name == "check" }.configureEach { dependsOn(checkNoPrimitivesOutsideCrypto) }
