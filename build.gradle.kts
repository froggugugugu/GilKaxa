// GilKaxa ルート。共通部は shared/* の KMP モジュール(ARCH §3 / §4)。
plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.sqldelight) apply false
}

// 依存ロック(NFR-011)。更新: ./gradlew dependencies --write-locks
subprojects {
    dependencyLocking {
        lockAllConfigurations()
    }
}

// ARCH §3.2 / §3.3: shared/* 間のモジュール依存が許可表どおりか静的に検査する。
// 許可表の外への project 依存があれば失敗する。検査対象は main のソースセットの依存だけ。
// テスト用の configuration(名前に test を含むもの)は検査対象外(テストは crypto の Hashes などを使ってよい)。
val allowedProjectDeps = mapOf(
    "crypto" to setOf(),
    "platform" to setOf(),
    "testvectors" to setOf(),
    "domain" to setOf("crypto", "platform"),
    "storage" to setOf("domain", "platform"),
    "sync" to setOf("domain", "platform"),
    "app" to setOf("domain", "storage", "sync", "crypto", "platform"),
)

/** 検査対象の configuration か。テスト用(名前に test を含む)と内部ツール用(swiftPM)は対象外。 */
fun isLayerCheckedConfiguration(name: String): Boolean =
    !name.contains("swiftPM", ignoreCase = true) && !name.contains("test", ignoreCase = true)

/** configuration 群に宣言された project 依存を (依存先のパス, configuration 名) で返す(検査対象の configuration だけ)。 */
fun declaredProjectDeps(configs: Iterable<Configuration>): List<Pair<String, String>> =
    configs.filter { isLayerCheckedConfiguration(it.name) }
        .flatMap { c -> c.dependencies.withType<ProjectDependency>().map { it.path to c.name } }

/**
 * 許可表に照らした違反の一覧。[deps] は「shared 配下のモジュール名 → (依存先のパス, configuration 名)」。
 * 許可表に無いモジュール(表を更新せずに足したもの)と、shared 以外の project への依存も違反にする。
 */
fun layerViolations(deps: Map<String, List<Pair<String, String>>>, allowed: Map<String, Set<String>>): List<String> {
    val violations = mutableListOf<String>()
    for ((name, list) in deps) {
        val ok = allowed[name]
        if (ok == null) {
            violations += "shared:$name は許可表(allowedProjectDeps)に無い。ARCH §3.2 を確認して表に足すこと"
            continue
        }
        for ((path, conf) in list) {
            val target = path.removePrefix(":shared:")
            if (!path.startsWith(":shared:") || target !in ok) violations += "shared:$name -> ${path.removePrefix(":")} ($conf)"
        }
    }
    return violations.distinct()
}

val checkLayers = tasks.register("checkLayers") {
    group = "verification"
    description = "shared/* のモジュール依存方向を検査する(ARCH §3.2)"
    doLast {
        // 許可表のモジュールと、実在する shared/* のモジュールの両方を調べる(表に無い新モジュールを見逃さない)
        val names = allowedProjectDeps.keys + project(":shared").subprojects.map { it.name }
        val deps = names.associateWith { n ->
            findProject(":shared:$n")?.let { declaredProjectDeps(it.configurations) }
                ?: throw GradleException("checkLayers: 許可表のモジュール shared:$n が存在しない")
        }
        val violations = layerViolations(deps, allowedProjectDeps)
        if (violations.isNotEmpty()) {
            throw GradleException("checkLayers: NG\n" + violations.joinToString("\n"))
        }
        println("checkLayers: OK (${deps.size} modules)")
    }
}

// 負例の常設テスト(T40): 禁止依存が検出されること、許可された依存・テスト用の依存が誤検出されないこと。
val checkLayersSelfTest = tasks.register("checkLayersSelfTest") {
    group = "verification"
    description = "checkLayers の検査ロジックの自己テスト(禁止依存の負例)"
    doLast {
        val failures = mutableListOf<String>()
        fun expect(label: String, cond: Boolean) { if (!cond) failures += label }
        fun v(module: String, vararg deps: Pair<String, String>) = layerViolations(mapOf(module to deps.toList()), allowedProjectDeps)

        // 1. 許可表に対する判定(純粋な関数)
        expect("crypto -> domain は違反", v("crypto", ":shared:domain" to "commonMainImplementation").size == 1)
        expect("crypto -> platform は違反", v("crypto", ":shared:platform" to "commonMainApi").size == 1)
        expect("domain -> storage は違反(上位層への依存)", v("domain", ":shared:storage" to "commonMainImplementation").size == 1)
        expect("domain -> sync は違反", v("domain", ":shared:sync" to "jvmMainImplementation").size == 1)
        expect("storage -> crypto は違反(復号は上位層)", v("storage", ":shared:crypto" to "commonMainImplementation").size == 1)
        expect("storage -> sync は違反", v("storage", ":shared:sync" to "commonMainImplementation").size == 1)
        expect("sync -> crypto は違反", v("sync", ":shared:crypto" to "commonMainImplementation").size == 1)
        expect("sync -> storage は違反", v("sync", ":shared:storage" to "iosMainImplementation").size == 1)
        expect("platform -> crypto は違反", v("platform", ":shared:crypto" to "commonMainImplementation").size == 1)
        expect("循環(domain <-> app)は違反", v("domain", ":shared:app" to "commonMainImplementation").size == 1)
        expect("shared 以外の project への依存は違反", v("domain", ":apps:ios" to "commonMainImplementation").size == 1)
        expect("許可表に無いモジュールは違反", v("newmodule").size == 1)
        expect("domain -> crypto / platform は許可", v("domain", ":shared:crypto" to "commonMainImplementation", ":shared:platform" to "commonMainApi").isEmpty())
        expect("app -> 全下位層は許可", v("app", ":shared:domain" to "a", ":shared:storage" to "a", ":shared:sync" to "a", ":shared:crypto" to "a", ":shared:platform" to "a").isEmpty())
        expect("依存なしは許可", v("crypto").isEmpty())
        expect("複数の違反をすべて報告する", v("crypto", ":shared:domain" to "a", ":shared:app" to "b").size == 2)

        // 2. configuration 名の絞り込み
        expect("main の configuration は対象", isLayerCheckedConfiguration("commonMainImplementation") && isLayerCheckedConfiguration("jvmMainApi"))
        expect("テスト用は対象外", !isLayerCheckedConfiguration("commonTestImplementation") && !isLayerCheckedConfiguration("iosSimulatorArm64TestCompileOnly"))

        // 3. 実際の Gradle の configuration から禁止依存を拾えること(crypto に app への依存を持つ一時的な構成)
        val crypto = project(":shared:crypto")
        val forbidden = crypto.configurations.detachedConfiguration(crypto.dependencies.project(mapOf("path" to ":shared:app")))
        val picked = declaredProjectDeps(listOf(forbidden))
        expect("一時的な構成から project 依存を拾う: $picked", picked.map { it.first } == listOf(":shared:app"))
        expect("一時的な構成の禁止依存が違反になる", layerViolations(mapOf("crypto" to picked), allowedProjectDeps).size == 1)
        val allowedConf = project(":shared:domain").let { it.configurations.detachedConfiguration(it.dependencies.project(mapOf("path" to ":shared:crypto"))) }
        expect("一時的な構成の許可された依存は違反にならない", layerViolations(mapOf("domain" to declaredProjectDeps(listOf(allowedConf))), allowedProjectDeps).isEmpty())

        if (failures.isNotEmpty()) throw GradleException("checkLayersSelfTest: NG\n" + failures.joinToString("\n"))
        println("checkLayersSelfTest: OK")
    }
}

// 各モジュールの check / allTests に結ぶ(単独でも ./gradlew checkLayers で実行できる)。
subprojects {
    tasks.matching { it.name == "check" || it.name == "allTests" }.configureEach {
        dependsOn(checkLayers, checkLayersSelfTest)
    }
}
