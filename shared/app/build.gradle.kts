import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// apps/ios が取り込む XCFramework(フレームワーク名 GkxApp)。Swift の入口は gkx.app.wiring.AppFactory(T50)。
// 低層(crypto / domain / storage / sync / platform)は export() しない(ARCH §3: Swift には shared/app の型だけを見せる)。
// 低層の型は shared/app の公開 API が参照するもの(SyncEngine・SyncStatus・ItemContent など)だけがヘッダに載る。
// 生成: ./gradlew :shared:app:assembleGkxAppXCFramework(Debug / Release は assembleGkxAppDebugXCFramework など)。
// 静的リンクにして libsodium(shared/crypto の cinterop)と SQLite ドライバを成果物に含める。
val gkxAppXcf = XCFramework("GkxApp")

// protocol/vectors の JSON を commonTest の Kotlin 定数へ変換する(iOS テストはリソースを読めないため。shared/sync と同じ仕組み)。
// 正は JSON(手で編集しない)。復元の宣言の検証・確認コード(T74)のテストが使う。
val vectorNames = listOf("restore_declaration", "approve_signature", "passkey", "family_recovery_complete")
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
        val dir = outDir.get().asFile.resolve("gkx/app").also { it.mkdirs() }
        // JVM のクラスファイルは 1 つの文字列定数を UTF-8 で 65535 バイトまでしか持てない。大きい JSON は分けてつなぐ
        val body = vectorNames.joinToString("\n") { n ->
            val text = srcDir.file("$n.json").asFile.readText()
            if (text.length <= 16000) "    const val ${ident(n)}: String = \"${esc(text)}\""
            else "    val ${ident(n)}: String = listOf(" + text.chunked(16000).joinToString(", ") { "\"${esc(it)}\"" } + ").joinToString(\"\")"
        }
        dir.resolve("AppVectorFiles.kt").writeText(
            "package gkx.app\n\n// 自動生成(shared/app/build.gradle.kts の generateVectorSources)。protocol/vectors/*.json の内容。\n" +
                "internal object AppVectorFiles {\n$body\n}\n",
        )
    }
}

kotlin {
    jvmToolchain(21)
    jvm()
    listOf(iosSimulatorArm64(), iosArm64(), macosArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "GkxApp"
            isStatic = true
            gkxAppXcf.add(this)
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared:domain"))
            implementation(project(":shared:storage"))
            implementation(project(":shared:sync"))
            implementation(project(":shared:crypto"))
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

// iOS / macOS のテストリンク: storage の SQLite ドライバが libsqlite3 を要求する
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

// ARCH §3.2: shared/app 内のユースケース(admin / onboarding / vault)間の直接依存を禁止する。
// 複数のユースケースで要る部品は gkx.app.device / gkx.app.common(ユースケースではない共有の土台)か shared/sync に置く。
// 共有の土台からユースケースを参照するのも禁止。import だけでなく完全修飾名での参照(KDoc を含む)も検出する。
// gkx.app.wiring は組み立ての入口(コンポジションルート。T50)で、ユースケースと土台のすべてを参照してよい。
// 逆向き(ユースケース・土台 → wiring)は禁止(組み立ての都合が下へ漏れないように)。
val checkUseCaseImports = tasks.register("checkUseCaseImports") {
    group = "verification"
    description = "shared/app のユースケース間(admin / onboarding / vault / importer)の直接依存が無いことを検査する"
    val sources = fileTree("src") {
        include("*Main/kotlin/gkx/app/**/*.kt")
    }
    val base = layout.projectDirectory.asFile
    inputs.files(sources).withPropertyName("sources").withPathSensitivity(PathSensitivity.RELATIVE)
    val marker = layout.buildDirectory.file("checks/useCaseImports.ok")
    outputs.file(marker)
    doLast {
        val useCases = setOf("admin", "onboarding", "vault", "importer")
        val shared = setOf("device", "common", "passkey")
        val compositionRoots = setOf("wiring")
        val ref = Regex("""\bgkx\.app\.([a-z]+)\b""")
        val violations = ArrayList<String>()
        for (f in sources.files.sortedBy { it.path }) {
            val rel = f.relativeTo(base).invariantSeparatorsPath
            val own = rel.substringAfter("/kotlin/gkx/app/", "").substringBefore('/', "")
            if (own !in useCases && own !in shared) continue // gkx.app 直下と組み立て(compositionRoots)は対象外
            f.readLines().forEachIndexed { i, line ->
                for (m in ref.findAll(line)) {
                    val target = m.groupValues[1]
                    if ((target in useCases || target in compositionRoots) && target != own) {
                        violations += "$rel:${i + 1}: gkx.app.$own -> gkx.app.$target"
                    }
                }
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "shared/app のユースケース間の直接依存(ARCH §3.2 で禁止)。共有の部品は gkx.app.device / gkx.app.common / shared/sync へ:\n" +
                    violations.joinToString("\n"),
            )
        }
        marker.get().asFile.apply { parentFile.mkdirs(); writeText("ok\n") }
    }
}
tasks.named("check") { dependsOn(checkUseCaseImports) }
tasks.matching { it.name == "allTests" }.configureEach { dependsOn(checkUseCaseImports) }
