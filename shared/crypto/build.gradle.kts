// L1 暗号コア。libsodium は公式 tarball を native/build-libsodium.sh で自前ビルドし、
// JVM は JNA、iOS と macOS は cinterop(静的リンク)で呼ぶ(S-1b / ADR-002 新方針)。
// 先に shared/crypto/native/build-libsodium.sh を実行して native/out/<target>/ を作ること。
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val nativeOut = layout.projectDirectory.dir("native/out")

// protocol/vectors の JSON を commonTest の Kotlin 定数へ変換する(iOS テストはリソースを読めないため)。
// 正は JSON(手で編集しない。README の再生成手順に従う)。
val vectorNames = listOf("e_wrap", "admin_sign_wrap", "item_aead", "seal", "request_signature", "enroll_signature", "recovery_wrap", "recover_signature", "credentials_change", "restore_declaration", "totp", "passkey", "vault_key_wrap_v2", "member_roster", "key_rotation", "family_recovery_wrap", "family_recovery_share", "family_recovery_complete")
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
        // JVM のクラスファイルは 1 つの文字列定数を UTF-8 で 65535 バイトまでしか持てない。大きい JSON は分けてつなぐ
        val body = vectorNames.joinToString("\n") { n ->
            val text = srcDir.file("$n.json").asFile.readText()
            if (text.length <= 16000) "    const val ${ident(n)}: String = \"${esc(text)}\""
            else "    val ${ident(n)}: String = listOf(" + text.chunked(16000).joinToString(", ") { "\"${esc(it)}\"" } + ").joinToString(\"\")"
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
    // Mac アプリ用(ADR-021)。JVM のテストが読む dylib(macos-arm64)とは別の静的ライブラリ
    macosArm64 { sodium("macos-arm64-static") }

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
// 対象は shared/*(crypto 以外)と apps/ の Kotlin / Swift ソース(テストのソースも含む)。コメントは除いて調べる。
// Secure Enclave 用の Security.framework(SecKey 等)は端末鍵の保護で必要なので禁止しない(ARCH A.6)。
// 検査ロジックは下の関数で、負例は checkNoPrimitivesSelfTest が毎回確かめる(検査が空振りしていないことの確認)。

/** 禁止パターン(名前つき)。コメントを除いたコード(文字列リテラルは残す)の各行に当てる。 */
val primitiveRules: List<Pair<String, Regex>> = listOf(
    // JCA / JCE(ワイルドカード import と、import 後の短い名前での利用も含む)
    "jca-package" to Regex("""\b(javax\.crypto|java\.security\.(\*|MessageDigest|Signature|KeyPairGenerator|KeyFactory|SecureRandom|KeyAgreement|spec\b|interfaces\b))"""),
    "jca-class" to Regex("""\b(MessageDigest|KeyPairGenerator|KeyAgreement|KeyGenerator|SecretKeyFactory|Cipher|Mac|Signature)\s*\.\s*getInstance(Strong)?\b"""),
    "jca-ctor" to Regex("""\b(SecureRandom|SecretKeySpec|IvParameterSpec|GCMParameterSpec|PBEKeySpec|ChaCha20ParameterSpec)\s*\("""),
    // Apple(Swift の import、Kotlin/Native の platform.CoreCrypto、CommonCrypto の関数・定数)
    "apple-import" to Regex("""\bimport\s+((struct|class|enum|protocol|func|typealias|var|let)\s+)?(CryptoKit|CommonCrypto|Crypto|CryptoSwift|_CryptoExtras|Sodium|Clibsodium)\b"""),
    "apple-corecrypto" to Regex("""\bplatform\.(CoreCrypto|CommonCrypto)\b"""),
    "apple-cc" to Regex("""\b(CC_(SHA|MD)\w*|CCHmac\w*|CCCrypt\w*|CCKeyDerivation\w*|CCRandom\w*)\s*\(|\bkCC[A-Z]\w+"""),
    // libsodium への直接の依存(shared/crypto だけが持つ)
    "jna" to Regex("""\bcom\.sun\.jna\b"""),
    "libsodium" to Regex("""\blibsodium\b"""),
    "sodium-call" to Regex("""\b(crypto|sodium|randombytes)_[a-z0-9_]+\s*\("""),
    // 別の暗号ライブラリ
    "third-party" to Regex("""\b(org\.bouncycastle|org\.spongycastle|org\.kotlincrypto|dev\.whyoleg\.cryptography|com\.goterl\.lazysodium|com\.ionspin\.kotlin\.crypto|korlibs\.crypto|com\.soywiz\.krypto|org\.signal\.libsignal|com\.google\.crypto\.tink)\b"""),
    // プリミティブの名前(自前実装・直接利用の兆候)
    "name-sodium" to Regex("""(?i)chacha|poly1305|argon2|blake2|salsa20|curve25519"""),
    // scrypt は語頭だけ(platformOsCrypto のような名前の途中の一致を避ける)
    "name-legacy" to Regex("""(?i)hmac|pbkdf2|hkdf|(?<![a-z])scrypt|bcrypt|md5|sha[-_]?1(?![0-9])|(?<![a-z])aes(?![a-z])|aes[-_/]?(gcm|cbc|ctr|ecb|128|192|256)|rijndael"""),
    // 自前実装の検出: SHA-256 / SHA-1 / MD5 の初期値・先頭の定数、ChaCha の定数
    "const-sha256" to Regex("""(?i)\b(0x)?(6a09e667|bb67ae85|3c6ef372|a54ff53a|428a2f98|71374491)\b"""),
    "const-sha1-md5" to Regex("""(?i)\b(0x)?(67452301|efcdab89|98badcfe|10325476|c3d2e1f0|d76aa478|e8c7b756)\b"""),
    "const-chacha" to Regex("""expand 32-byte k|(?i)\b(0x)?(61707865|3320646e|79622d32|6b206574)\b"""),
)

/**
 * 規則ごとの例外(リポジトリルートからの相対パス)。ここに足すときは理由を書く。
 * - OsCrypto: OS 提供の暗号(Secure Enclave の署名など)の**契約だけ**を定義するインターフェース(ARCH A.6)。実装は持たない。
 * - S2SecureEnclaveTests: スパイク S-2(実機のみ)。Security.framework の Secure Enclave 鍵と OS の ECIES
 *   (`SecKeyAlgorithm.eciesEncryptionCofactorVariableIVX963SHA256AESGCM`。名前に AES-GCM を含む)を使うだけで、自前の実装は無い(ARCH A.6 / ADR-003)。
 */
val primitiveAllow: Map<String, Set<String>> = mapOf(
    "name-legacy" to setOf(
        "shared/platform/src/commonMain/kotlin/gkx/platform/OsCrypto.kt",
        "shared/platform/src/commonTest/kotlin/gkx/platform/ClockRandomTest.kt",
        "apps/ios/Tests/Spikes/S2SecureEnclaveTests.swift",
    ),
)

/**
 * Kotlin / Swift のソースからコメントを空白に置き換える(行数は保つ)。文字列リテラルの中のコメント開始記号はコメントにしない
 * (URL の後ろのコードを見落とさないため)。ブロックコメントは入れ子に対応する(Kotlin / Swift とも入れ子可)。
 */
fun stripComments(src: String): String {
    val out = StringBuilder(src.length)
    var i = 0
    var depth = 0 // ブロックコメントの入れ子の深さ
    var str: String? = null // 開いている文字列の閉じ記号("、"""、')
    while (i < src.length) {
        val c = src[i]
        when {
            depth > 0 -> when {
                src.startsWith("/*", i) -> { depth++; out.append("  "); i += 2 }
                src.startsWith("*/", i) -> { depth--; out.append("  "); i += 2 }
                else -> { out.append(if (c == '\n') '\n' else ' '); i++ }
            }
            str != null -> when {
                str != "\"\"\"" && c == '\\' && i + 1 < src.length -> { out.append(c).append(src[i + 1]); i += 2 }
                src.startsWith(str!!, i) -> { out.append(str); i += str!!.length; str = null }
                c == '\n' && str != "\"\"\"" -> { out.append(c); i++; str = null } // 閉じ忘れは行末で打ち切る
                else -> { out.append(c); i++ }
            }
            src.startsWith("//", i) -> { while (i < src.length && src[i] != '\n') { out.append(' '); i++ } }
            src.startsWith("/*", i) -> { depth = 1; out.append("  "); i += 2 }
            src.startsWith("\"\"\"", i) -> { str = "\"\"\""; out.append(str); i += 3 }
            c == '"' -> { str = "\""; out.append(c); i++ }
            // 文字リテラル('x' / '\n' / 'A')。Swift には無いが、アポストロフィ単独は文字列を開かない
            c == '\'' && Regex("""^'(\\u[0-9a-fA-F]{4}|\\.|[^\\'\n])'""").find(src.substring(i, minOf(src.length, i + 8))) != null -> {
                val m = Regex("""^'(\\u[0-9a-fA-F]{4}|\\.|[^\\'\n])'""").find(src.substring(i, minOf(src.length, i + 8)))!!
                out.append(m.value); i += m.value.length
            }
            else -> { out.append(c); i++ }
        }
    }
    return out.toString()
}

/** [files] の違反を「相対パス:行: [規則] 行の内容」で返す。 */
fun primitiveViolations(root: File, files: Iterable<File>): List<String> {
    val violations = mutableListOf<String>()
    for (f in files) {
        val rel = f.relativeTo(root).invariantSeparatorsPath
        val original = f.readText().lines()
        stripComments(f.readText()).lines().forEachIndexed { i, code ->
            for ((name, re) in primitiveRules) {
                if (rel in primitiveAllow[name].orEmpty()) continue
                if (re.containsMatchIn(code)) {
                    violations += "$rel:${i + 1}: [$name] ${original.getOrElse(i) { code }.trim().take(100)}"
                    break
                }
            }
        }
    }
    return violations
}

fun primitiveCheckTargets(root: File) = fileTree(root) {
    include("shared/*/src/**/*.kt", "apps/**/*.swift", "apps/**/*.kt")
    exclude("shared/crypto/**", "**/build/**", "**/.build/**", "**/DerivedData/**")
}

val checkNoPrimitivesOutsideCrypto = tasks.register("checkNoPrimitivesOutsideCrypto") {
    group = "verification"
    description = "shared/crypto 以外に暗号プリミティブの実装・直接呼び出しがないことを検査する(T30)"
    val root = rootProject.layout.projectDirectory.asFile
    inputs.files(primitiveCheckTargets(root))
    doLast {
        val targets = primitiveCheckTargets(root).files
        check(targets.isNotEmpty()) { "checkNoPrimitivesOutsideCrypto: 検査対象が 0 件(パターンの誤り)" }
        val violations = primitiveViolations(root, targets)
        if (violations.isNotEmpty()) {
            throw GradleException("checkNoPrimitivesOutsideCrypto: NG\n" + violations.joinToString("\n"))
        }
        println("checkNoPrimitivesOutsideCrypto: OK (${targets.size} files)")
    }
}

// 負例の常設テスト: 一時ディレクトリに違反ファイル・違反でないファイルを置き、検査関数が期待どおり判定することを確かめる。
val checkNoPrimitivesSelfTest = tasks.register("checkNoPrimitivesSelfTest") {
    group = "verification"
    description = "checkNoPrimitivesOutsideCrypto の検査ロジックの自己テスト(負例が検出され、正例が誤検出されないこと)"
    doLast {
        val root = temporaryDir.also { it.deleteRecursively(); it.mkdirs() }
        val q3 = "\"\"\""
        // 違反(ファイル名 → 中身 → 検出されるべき規則)
        val bad: List<Triple<String, String, String>> = listOf(
            Triple("JcaImport.kt", "import javax.crypto.Cipher\n", "jca-package"),
            Triple("JcaDigest.kt", "import java.security.MessageDigest\n", "jca-package"),
            Triple("JcaWildcard.kt", "import java.security.*\nval x = 1\n", "jca-package"),
            Triple("JcaShortName.kt", "fun h(b: ByteArray) = MessageDigest.getInstance(\"SHA-256\").digest(b)\n", "jca-class"),
            Triple("JcaMac.kt", "val m = Mac.getInstance(alg)\n", "jca-class"),
            Triple("JcaRandom.kt", "val r = SecureRandom()\n", "jca-ctor"),
            Triple("JcaKeySpec.kt", "val k = SecretKeySpec(bytes, alg)\n", "jca-ctor"),
            Triple("FullyQualified.kt", "val d = java.security.MessageDigest.getInstance(n)\n", "jca-package"),
            Triple("SwiftCryptoKit.swift", "import CryptoKit\n", "apple-import"),
            Triple("SwiftScoped.swift", "import struct CryptoKit.SHA256\n", "apple-import"),
            Triple("SwiftCommonCrypto.swift", "@testable import CommonCrypto\n", "apple-import"),
            Triple("NativeCoreCrypto.kt", "import platform.CoreCrypto.CC_SHA256\n", "apple-corecrypto"),
            Triple("NativeCoreCryptoWildcard.kt", "import platform.CoreCrypto.*\n", "apple-corecrypto"),
            Triple("CcCall.swift", "CC_SHA256(p, n, &out)\n", "apple-cc"),
            Triple("CcConst.swift", "let a = kCCAlgorithmAES\n", "apple-cc"),
            Triple("Jna.kt", "import com.sun.jna.Native\n", "jna"),
            Triple("Cinterop.kt", "import libsodium.crypto_box_seal\n", "libsodium"),
            Triple("SodiumCall.kt", "val rc = crypto_secretbox_easy(c, m, n, k)\n", "sodium-call"),
            Triple("Bouncy.kt", "import org.bouncycastle.crypto.digests.SHA256Digest\n", "third-party"),
            Triple("NameChaCha.kt", "class MyChaCha20 { fun quarterRound() {} }\n", "name-sodium"),
            Triple("NameHmac.kt", "fun hmacSha256(k: ByteArray, m: ByteArray): ByteArray = TODO()\n", "name-legacy"),
            Triple("NameSha1.kt", "fun sha1(b: ByteArray): ByteArray = TODO()\n", "name-legacy"),
            Triple("NameSha1Dash.kt", "val alg = \"SHA-1\"\n", "name-legacy"),
            Triple("NameAes.kt", "val t = \"AES/GCM/NoPadding\"\n", "name-legacy"),
            Triple("NameAesClass.kt", "class AesGcm\n", "name-legacy"),
            Triple("NamePbkdf2.kt", "fun pbkdf2(p: String) = Unit\n", "name-legacy"),
            Triple("NameScrypt.kt", "fun scrypt(p: String) = Unit\n", "name-legacy"),
            Triple("ConstSha256.kt", "val H0 = 0x6a09e667\n", "const-sha256"),
            Triple("ConstSha1.kt", "val h = intArrayOf(0x67452301, 0xEFCDAB89.toInt())\n", "const-sha1-md5"),
            Triple("ConstChaCha.kt", "val sigma = \"expand 32-byte k\"\n", "const-chacha"),
            // コメント除去をすり抜ける形
            Triple("AfterBlockComment.kt", "/* note */ import javax.crypto.Mac\n", "jca-package"),
            Triple("AfterUrlString.kt", "val u = \"https://example.invalid\"; val d = java.security.MessageDigest.getInstance(n)\n", "jca-package"),
            Triple("StarContinuation.kt", "val x = 2\n    * crypto_generichash(a, b)\n", "sodium-call"),
            Triple("AfterMultiLineComment.kt", "/* a\n b */ import com.sun.jna.Library\n", "jna"),
            Triple("AfterNestedComment.kt", "/* a /* b */ c */ import com.sun.jna.Library\n", "jna"),
            Triple("InsideRawStringThenCode.kt", "val s = ${q3}// not a comment$q3; val r = SecureRandom()\n", "jca-ctor"),
        )
        // 違反でない(誤検出しないこと)
        val good: List<Pair<String, String>> = listOf(
            "Plain.kt" to "package x\nimport gkx.crypto.Hashes\nfun f(b: ByteArray) = Hashes.sha256(b)\n",
            "LineComment.kt" to "// import javax.crypto.Cipher\nval x = 1 // crypto_box_seal(a) で封印\n",
            "BlockComment.kt" to "/*\n * import javax.crypto.Cipher\n * HMAC-SHA1, AES-GCM\n */\nval x = 1\n",
            "KDoc.kt" to "/** XChaCha20-Poly1305 は shared/crypto が行う。 */\nclass A\n",
            "NestedComment.kt" to "/* a /* import com.sun.jna.Native */ SecureRandom() */\nval x = 1\n",
            "TlsOnly.kt" to "import java.security.cert.X509Certificate\nimport java.security.KeyStore\nimport javax.net.ssl.SSLContext\n",
            "SecureEnclave.kt" to "import platform.Security.SecKeyCopyExternalRepresentation\n",
            "Sha256Port.kt" to "fun interface Sha256 { fun digest(data: ByteArray): ByteArray }\nval sha256Hex = \"\"\n",
            "Words.kt" to "val phrases = listOf(\"raes\", \"aesthetic\", \"sha10\", \"cipherText\", \"macAddress\")\nfun signatureOf(x: Int) = x\n",
            "OsCryptoName.kt" to "actual fun platformOsCrypto(): OsCrypto = UnsupportedOsCrypto\n",
            "Swift.swift" to "import Foundation\nimport Security\n// import CryptoKit\nlet x = 1\n",
        )
        val dir = root.resolve("shared/x/src/commonMain/kotlin").also { it.mkdirs() }
        val failures = mutableListOf<String>()
        for ((name, body, rule) in bad) {
            val f = dir.resolve(name).also { it.writeText(body) }
            val v = primitiveViolations(root, listOf(f))
            if (v.none { "[$rule]" in it }) failures += "検出されない: $name(期待 $rule、結果 $v)"
        }
        for ((name, body) in good) {
            val f = dir.resolve(name).also { it.writeText(body) }
            val v = primitiveViolations(root, listOf(f))
            if (v.isNotEmpty()) failures += "誤検出: $name → $v"
        }
        // 例外リストはパスが完全に一致するファイルだけに効く(同じ名前の別の場所のファイルは検出する)
        val allowedPath = primitiveAllow.getValue("name-legacy").first()
        val allowed = root.resolve(allowedPath).also { it.parentFile.mkdirs(); it.writeText("interface OsCrypto { fun hmacSha256(k: String, m: ByteArray): ByteArray }\n") }
        if (primitiveViolations(root, listOf(allowed)).isNotEmpty()) failures += "例外リストのファイルが検出された"
        allowed.writeText("import javax.crypto.Mac\n")
        if (primitiveViolations(root, listOf(allowed)).isEmpty()) failures += "例外リストのファイルでも、ほかの規則の違反は検出すること"
        // 対象の絞り込み: shared/crypto は対象外、それ以外の shared/* は対象
        root.resolve("shared/crypto/src/commonMain/kotlin").also { it.mkdirs() }.resolve("Inside.kt").writeText("import com.sun.jna.Native\n")
        val targets = primitiveCheckTargets(root).files.map { it.relativeTo(root).invariantSeparatorsPath }
        if (targets.any { it.startsWith("shared/crypto/") }) failures += "shared/crypto が検査対象に入っている"
        if ("shared/x/src/commonMain/kotlin/Jna.kt" !in targets) failures += "shared/x のソースが検査対象に入っていない"
        root.deleteRecursively()
        if (failures.isNotEmpty()) throw GradleException("checkNoPrimitivesSelfTest: NG\n" + failures.joinToString("\n"))
        println("checkNoPrimitivesSelfTest: OK (負例 ${bad.size} 件を検出、正例 ${good.size} 件を誤検出なし)")
    }
}
tasks.matching { it.name == "allTests" || it.name == "check" }.configureEach {
    dependsOn(checkNoPrimitivesOutsideCrypto, checkNoPrimitivesSelfTest)
}
