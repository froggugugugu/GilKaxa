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

tasks.register("checkLayers") {
    group = "verification"
    description = "shared/* のモジュール依存方向を検査する(ARCH §3.2)"
    doLast {
        val violations = mutableListOf<String>()
        allowedProjectDeps.forEach { (name, allowed) ->
            val p = project(":shared:$name")
            for (c in p.configurations) {
                if (c.name.contains("swiftPM", ignoreCase = true)) continue // 内部ツール用 configuration
                if (c.name.contains("test", ignoreCase = true)) continue // テストの依存は検査対象外
                for (d in c.dependencies.withType<ProjectDependency>()) {
                    val target = d.name
                    val ok = target in allowed
                    if (!ok) violations += "shared:$name -> shared:$target (${c.name})"
                }
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("checkLayers: NG\n" + violations.distinct().joinToString("\n"))
        }
        println("checkLayers: OK")
    }
}
