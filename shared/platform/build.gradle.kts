import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvmToolchain(21)
    jvm()
    iosSimulatorArm64()
    iosArm64()
    macosArm64()

    compilerOptions {
        // expect/actual class・object の Beta 警告を抑える(動作に影響しない)
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.ktor.client.core)
            api(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            api(libs.ktor.client.okhttp)
        }
        appleMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            // テスト専用: SHA-256 は crypto の Hashes を使う(main は crypto に依存しない)
            implementation(project(":shared:crypto"))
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

// SPKI 固定を実 Darwin エンジンで検証する(PinnedTlsIosServerTest。iOS のシミュレータと macOS の両方)。iOS のテストは同一プロセスに
// TLS サーバーを立てられないので、Kotlin/Native のテストの直前にホスト側(この Gradle の JVM)で自己署名の HTTPS サーバーを起動し、
// URL と SPKI 指紋を環境変数で渡す。シミュレータはホストのループバックを共有する。外部ネットワークは使わない。
// 指紋の計算(SHA-256)はビルドスクリプト内だけ(製品コードではない。製品側は shared/crypto を使う)。
// サーバーはテストのタスクごとに 1 つ(同じビルドで iOS と macOS の両方が走るので、止めるタスクもテストのタスクごとに作る)。
val pinTestServers = mutableMapOf<String, HttpsServer>()

tasks.withType<KotlinNativeTest>().all {
    val testTask = name
    val stop = tasks.register("stopPinTestServerFor${testTask.replaceFirstChar { it.uppercase() }}") {
        doLast { pinTestServers.remove(testTask)?.stop(0) }
    }
    finalizedBy(stop) // テストが失敗しても止める
    doFirst {
        val dir = temporaryDir.also { it.deleteRecursively(); it.mkdirs() }
        val ks = dir.resolve("server.p12")
        val pass = "changeit" // テスト用の使い捨て鍵ストア(毎回作り直す)
        val proc = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").absolutePath,
            "-genkeypair", "-alias", "s", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1",
            "-validity", "2", "-storetype", "PKCS12", "-keystore", ks.absolutePath, "-storepass", pass,
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.readBytes().decodeToString()
        check(proc.waitFor(60, TimeUnit.SECONDS) && proc.exitValue() == 0) { "keytool failed: $out" }
        val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, pass.toCharArray()) } }
        val spki = store.getCertificate("s").publicKey.encoded
        val fingerprint = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(spki))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(store, pass.toCharArray()) }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        val server = HttpsServer.create(
            InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0,
        ).apply {
            httpsConfigurator = HttpsConfigurator(ctx)
            createContext("/ping") { ex ->
                val body = "pong".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        pinTestServers.put(testTask, server)?.stop(0)
        // simctl は SIMCTL_CHILD_ を外して子プロセスへ渡す。プラグインが接頭辞を足す版でも届くよう両方の名前で渡す
        // (テスト側は GKX_TLS_URL / SIMCTL_CHILD_GKX_TLS_URL のどちらでも読む)。
        for (prefix in listOf("", "SIMCTL_CHILD_")) {
            environment("${prefix}GKX_TLS_URL", "https://127.0.0.1:${server.address.port}/ping")
            environment("${prefix}GKX_TLS_FP", fingerprint)
        }
    }
}
