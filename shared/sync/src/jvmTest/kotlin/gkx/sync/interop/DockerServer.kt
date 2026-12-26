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
class DockerServer private constructor(
    private val image: String,
    /** どの起動にも渡す環境変数(テスト用ビルドの `GILKAXA_TEST_CLOCK=1` など)。 */
    private val baseEnv: Map<String, String> = emptyMap(),
) : AutoCloseable {
    private val suffix = UUID.randomUUID().toString().take(8)
    private val container = "gkx-interop-$suffix"
    private var volume = "gkx-interop-$suffix"

    /** 最初のボリューム(バックアップはここの `/data/backups` に出る。復元先は別のボリュームにする)。 */
    private val originalVolume = volume
    private val volumes = linkedSetOf(volume)
    private var keyVolume: String? = null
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
        runContainer(emptyMap())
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
        val servedBefore = servingCount(logs())
        sh(60, "docker", "start", container)
        waitUntilServing(servedBefore)
    }

    /** コンテナとボリュームを片付ける(失敗しても例外にしない)。 */
    override fun close() {
        runCatching { sh(60, "docker", "rm", "-f", container) }
        for (v in volumes + listOfNotNull(keyVolume)) runCatching { sh(60, "docker", "volume", "rm", "-f", v) }
    }

    // ---- T77: バックアップ・復元・DB の差し替え(復元後の再同期の結合検証)----

    /** `gilkaxad restore` / `mark-restored` の標準出力(管理者が控える 4 つの値)。 */
    class RestoreOutput(val restoreEpoch: Long, val restoreId: String, val headSeq: Long, val confirmCode: String, val raw: String)

    private fun runContainer(env: Map<String, String>) {
        val args = mutableListOf(
            "docker", "run", "-d", "--name", container, "-p", "127.0.0.1:$port:8443",
            "-e", "GILKAXA_LISTEN_ADDR=:8443", "-e", "GILKAXA_PUBLIC_HOST=127.0.0.1",
        )
        (baseEnv + env).forEach { (k, v) -> args += listOf("-e", "$k=$v") }
        args += listOf("-v", "$volume:/data", image)
        sh(60, *args.toTypedArray())
    }

    /** サーバーを止めてコンテナを消す(ボリュームは残る)。 */
    fun stopServer() {
        runCatching { sh(60, "docker", "stop", "-t", "20", container) }
        runCatching { sh(60, "docker", "rm", "-f", container) }
    }

    /** 現在のボリュームでサーバーを(再)起動し、ポートが開くまで待つ。起動ログを返す。 */
    fun startServer(env: Map<String, String> = emptyMap()): String {
        runContainer(env)
        return waitUntilServing(0)
    }

    fun logs(): String = sh(20, "docker", "logs", container)

    /** 起動ログの SPKI 指紋(出ていなければ null)。 */
    fun fingerprintInLogs(): String? = Regex("SPKI 指紋\\s*:\\s*(\\S+)").find(logs())?.groupValues?.get(1)

    /**
     * バックアップを今すぐ 1 つ作る。サーバーは「age 公開鍵が設定され、バックアップが 1 つも無いなら、起動の直後に作る」ので、
     * 公開鍵を渡して再起動し、完了のログを待つ(日次のジョブは待たない)。公開鍵は `meta` に残る。作成したファイル名を返す。
     */
    fun backupNow(ageRecipient: String): String {
        stopServer()
        startServer(mapOf("GILKAXA_AGE_RECIPIENT" to ageRecipient))
        waitForLogs { it.contains("バックアップを作成しました") }
        stopServer()
        val files = backupFiles()
        check(files.isNotEmpty()) { "バックアップが作られていない" }
        return files.last()
    }

    /** 最初のボリュームにある暗号化バックアップのファイル名(古い順)。 */
    fun backupFiles(): List<String> = sh(
        60, "docker", "run", "--rm", "-v", "$originalVolume:/d:ro", PY_IMAGE, "python", "-c",
        "import os;print('\\n'.join(sorted(f for f in os.listdir('/d/backups') if f.endswith('.tar.age'))))",
    ).lines().map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * 空の新しいボリュームへ `gilkaxad restore` する(= サーバーを失って作り直した)。サーバーは止まっている前提。
     * 復元先を現在のボリュームにする([startServer] はそこで起動する)。age の秘密鍵は一時ボリュームに置き、この呼び出しの間だけ読ませる。
     */
    fun restoreFromBackup(backupFile: String, ageIdentity: String): RestoreOutput {
        val key = keyVolume ?: "gkx-interop-$suffix-key".also { keyVolume = it; sh(30, "docker", "volume", "create", it) }
        sh(
            60, "docker", "run", "--rm", "-v", "$key:/k", PY_IMAGE, "python", "-c",
            "import sys;open('/k/id','w').write(sys.argv[1]+'\\n')", ageIdentity,
        )
        val dst = "gkx-interop-$suffix-v${volumes.size}"
        sh(30, "docker", "volume", "create", dst)
        volumes += dst
        val out = sh(
            120, "docker", "run", "--rm", "-v", "$originalVolume:/old:ro", "-v", "$key:/key:ro", "-v", "$dst:/data", image,
            "restore", "--identity", "/key/id", "--in", "/old/backups/$backupFile", "--data-dir", "/data",
        )
        volume = dst
        return parseRestoreOutput(out)
    }

    /** 動かさずにファイルを戻したあとの `gilkaxad mark-restored`(現在のボリューム。サーバーは止まっている前提)。 */
    fun markRestored(): RestoreOutput =
        parseRestoreOutput(sh(60, "docker", "run", "--rm", "-v", "$volume:/data", image, "mark-restored", "--data-dir", "/data"))

    /** 現在の DB の複製(SQLite の `VACUUM INTO`)を `/data/<name>` に作る。サーバーは止まっている前提。 */
    fun snapshotDb(name: String) = py(
        "import sqlite3;c=sqlite3.connect('/data/gilkaxa.db');c.execute(\"VACUUM INTO '/data/$name'\");c.close()",
    )

    /** DB を [snapshotDb] の複製に戻す(`mark-restored` はしない = 宣言のない巻き戻し)。サーバーは止まっている前提。 */
    fun swapDbWithSnapshot(name: String) = py(
        "import os,shutil;shutil.copyfile('/data/$name','/data/gilkaxa.db');" +
            "[os.remove('/data/gilkaxa.db'+s) for s in ('-wal','-shm') if os.path.exists('/data/gilkaxa.db'+s)]",
    )

    /**
     * 保存してある版をすべて [seconds] だけ古くして起動し直し、起動の直後に走る削除ジョブが済むまで待つ(30 日の削除の結合検証)。
     * 削除ジョブは「起動の直後と、以後 1 時間ごと」にしか走らず、テスト用の時計は起動のたびに戻るので、時計を進める代わりに
     * データの側を古くする(サーバーは変えない。招待トークンの差し替えと同じやり方)。ジョブはサーバーの本物の判定のまま走る。
     */
    fun restartWithAgedItemVersions(seconds: Long): String {
        stopServer()
        py("import sqlite3;c=sqlite3.connect('/data/gilkaxa.db');c.execute('UPDATE item_version SET created_at = created_at - $seconds');c.commit();c.close()")
        startServer()
        return waitForLogs { it.contains("削除ジョブを実行しました") }
    }

    private fun py(code: String) {
        sh(60, "docker", "run", "--rm", "--user", "65532:65532", "-v", "$volume:/data", PY_IMAGE, "python", "-c", code)
    }

    private fun parseRestoreOutput(out: String): RestoreOutput {
        fun field(re: String) = Regex(re).find(out)?.groupValues?.get(1) ?: error("restore の出力に $re が無い:\n${out.take(1000)}")
        return RestoreOutput(
            field("restore_epoch\\s*:\\s*(\\d+)").toLong(), field("restore_id\\s*:\\s*([0-9a-f]{32})"),
            field("head_seq\\s*:\\s*(\\d+)").toLong(), field("確認コード\\s*:\\s*([0-9A-Z-]{19})"), out,
        )
    }

    /**
     * サーバーが要求を受け始めるまで待ち、そのときのログを返す。
     * ポートが開いたかどうかでは待たない: 公開したポートは、コンテナができた時点で Docker が開く(中のサーバーが待ち受ける前。
     * そのあいだの接続は、つながってすぐ切られる)。サーバーが待ち受けを始めたときに出すログの行で待つ。
     * [servedBefore] は、起動の前にログに有った行の数(同じコンテナを `docker start` で起こし直すと、ログは前の起動の分も残る)。
     */
    private fun waitUntilServing(servedBefore: Int): String {
        var last = ""
        check(waitUntil(60) { last = logs(); servingCount(last) > servedBefore && tcpOpen() }) {
            "サーバーが待ち受けを始めない:\n${last.takeLast(2000)}"
        }
        return last
    }

    private fun servingCount(logs: String): Int = SERVING_LOG.toRegex(RegexOption.LITERAL).findAll(logs).count()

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

        /** サーバーが待ち受けを始めたときに出すログ(`server/cmd/gilkaxad/main.go`)。 */
        private const val SERVING_LOG = "待受を開始しました"

        /** Docker とイメージが使えるなら null、使えないなら Skip の理由。 */
        fun unavailableReason(imageEnv: String = "GKX_INTEROP_IMAGE"): String? {
            val image = System.getenv(imageEnv)
            if (image.isNullOrEmpty()) return "$imageEnv が無い(make の結合のターゲットがサーバーのイメージを作って渡す)"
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

        /** 時計を進める口のあるテスト用ビルド(ビルドタグ `gkxtest`)のイメージで起動する(T130。`make family-recovery-interop-test`)。 */
        const val TEST_CLOCK_IMAGE_ENV = "GKX_FR_INTEROP_IMAGE"

        fun createWithTestClock(): DockerServer =
            DockerServer(checkNotNull(System.getenv(TEST_CLOCK_IMAGE_ENV)), mapOf("GILKAXA_TEST_CLOCK" to "1"))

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
