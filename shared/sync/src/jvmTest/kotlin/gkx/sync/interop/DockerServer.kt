package gkx.sync.interop

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit
import gkx.crypto.Hashes
import gkx.crypto.SystemRandom
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Docker の実サーバー(gilkaxad)を一時ポート・一時ボリュームで起動する(T39)。tailscale は使わない。 */
@OptIn(ExperimentalEncodingApi::class)
class DockerServer private constructor(private val image: String) : AutoCloseable {
    private val suffix = UUID.randomUUID().toString().take(8)
    private val container = "gkx-interop-$suffix"
    private val volume = "gkx-interop-$suffix"
    val port: Int = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
    val url: String get() = "https://127.0.0.1:$port/"

    /** 起動時に標準出力へ出る SPKI 指紋(標準 Base64)。 */
    lateinit var fingerprint: String
        private set

    /** 起動時に標準出力へ出るサーバー ID(16 進 32 文字)。 */
    lateinit var serverId: String
        private set

    /** このテストが決めた初代管理者の招待トークン(下の [start] を参照)。 */
    val inviteToken: String = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(SystemRandom.nextBytes(32))

    /**
     * 起動して、初代管理者の招待トークンを「このテストが知っている値」に差し替える。
     * gilkaxad は平文のトークンを QR(画像相当の文字)にしか出さず、テスト用の取り出し口(環境変数・引数)を持たない。
     * そこで 1 回目の起動で SQLite を作らせ、停止して `invite.token_hash`(= SHA-256(トークン))を書き換え、再起動する
     * (未使用の admin 招待が残っているので、再起動で新しい招待は発行されない)。
     */
    fun start() {
        sh(30, "docker", "volume", "create", volume)
        sh(
            60, "docker", "run", "-d", "--name", container, "-p", "127.0.0.1:$port:8443",
            "-e", "GILKAXA_LISTEN_ADDR=:8443", "-e", "GILKAXA_PUBLIC_HOST=127.0.0.1", "-v", "$volume:/data", image,
        )
        val logs = waitForLogs { it.contains("SPKI 指紋") && it.contains("サーバー ID") && it.contains("初回接続 QR") }
        fingerprint = Regex("SPKI 指紋\\s*:\\s*(\\S+)").find(logs)!!.groupValues[1]
        serverId = Regex("サーバー ID\\s*:\\s*([0-9a-f]{32})").find(logs)!!.groupValues[1]
        sh(60, "docker", "stop", "-t", "20", container)
        val hash = Hashes.sha256Hex(inviteToken.toByteArray(StandardCharsets.UTF_8))
        sh(
            60, "docker", "run", "--rm", "--user", "65532:65532", "-v", "$volume:/data", PY_IMAGE, "python", "-c",
            "import sqlite3,sys;c=sqlite3.connect('/data/gilkaxa.db');" +
                "n=c.execute(\"UPDATE invite SET token_hash=? WHERE role='admin' AND used_at IS NULL\",(bytes.fromhex(sys.argv[1]),)).rowcount;" +
                "c.commit();sys.exit(0 if n==1 else 3)",
            hash,
        )
        sh(60, "docker", "start", container)
        check(waitUntil(60) { tcpOpen() }) { "サーバーに接続できない" }
    }

    /** コンテナとボリュームを片付ける(失敗しても例外にしない)。 */
    override fun close() {
        runCatching { sh(60, "docker", "rm", "-f", container) }
        runCatching { sh(60, "docker", "volume", "rm", "-f", volume) }
    }

    private fun tcpOpen(): Boolean = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500); true } }.getOrDefault(false)

    private fun waitForLogs(cond: (String) -> Boolean): String {
        var last = ""
        check(waitUntil(60) { last = sh(20, "docker", "logs", container); cond(last) }) { "起動ログが期待どおりにならない:\n${last.take(2000)}" }
        return last
    }

    private fun waitUntil(seconds: Int, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < end) {
            if (cond()) return true
            Thread.sleep(300)
        }
        return false
    }

    companion object {
        private const val PY_IMAGE = "python:3.13.1-slim-bookworm"

        /** Docker とイメージが使えるなら null、使えないなら Skip の理由。 */
        fun unavailableReason(): String? {
            val image = System.getenv("GKX_INTEROP_IMAGE")
            if (image.isNullOrEmpty()) return "GKX_INTEROP_IMAGE が無い(make interop-test がサーバーのイメージを作って渡す)"
            val info = runCatching { exec(20, "docker", "info", "--format", "{{.ServerVersion}}") }.getOrNull()
                ?: return "docker コマンドが無い・実行できない"
            if (info.first != 0) return "Docker デーモンに接続できない(docker info が失敗)"
            val img = exec(20, "docker", "image", "inspect", image)
            if (img.first != 0) return "イメージ $image が無い"
            val py = exec(20, "docker", "image", "inspect", PY_IMAGE)
            if (py.first != 0) return "イメージ $PY_IMAGE が無い(招待トークンの差し替えに使う。make vectors-gen で入る)"
            return null
        }

        fun create(): DockerServer = DockerServer(checkNotNull(System.getenv("GKX_INTEROP_IMAGE")))

        private fun exec(seconds: Long, vararg cmd: String): Pair<Int, String> {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val out = p.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            check(p.waitFor(seconds, TimeUnit.SECONDS)) { "タイムアウト: ${cmd.joinToString(" ")}" }
            return p.exitValue() to out
        }

        private fun sh(seconds: Long, vararg cmd: String): String {
            val (code, out) = exec(seconds, *cmd)
            check(code == 0) { "失敗($code): ${cmd.take(3).joinToString(" ")}\n${out.take(2000)}" }
            return out
        }
    }
}
