package gkx.app.wiring

import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.PasswordNormalizer
import gkx.crypto.Wipe
import kotlin.time.TimeSource

/**
 * スパイク S-3(Argon2id の実機ベンチ)の計測口。実機の単体テスト(`apps/ios/Tests/Spikes/S3Argon2BenchmarkTests.swift`)から
 * 呼び、所要時間を記録するためだけに使う。本番の経路からは呼ばない。
 *
 * 入力は固定のダミー(パスワード・ソルトとも秘密ではない)。導出結果はすぐにゼロ化する。
 * 方針上の範囲([KdfParams.isAcceptable])の外の値は計らない([IllegalArgumentException])。
 */
object KdfBenchmark {
    /** 1 回分の結果。[millis] は Argon2id(`Kdf.stretch`)1 回の経過時間。 */
    class Sample(val opsLimit: Int, val memLimitMiB: Int, val round: Int, val millis: Long)

    /** [opsLimit] / [memLimitMiB] の Argon2id を [rounds] 回実行し、1 回ずつの経過時間を返す。 */
    fun measure(opsLimit: Int, memLimitMiB: Int, rounds: Int): List<Sample> {
        require(rounds in 1..10) { "rounds は 1〜10" }
        val params = KdfParams(opsLimit.toULong(), memLimitMiB.toLong() * 1024 * 1024)
        require(params.isAcceptable()) { "方針上の範囲の外" }
        val salt = ByteArray(Kdf.SALT_BYTES) { it.toByte() }
        return (1..rounds).map { round ->
            val password = PasswordNormalizer.toKeyBytes("gkx-s3-benchmark")
            val mark = TimeSource.Monotonic.markNow()
            val k1 = Kdf.stretch(password, salt, params)
            val millis = mark.elapsedNow().inWholeMilliseconds
            Wipe.wipe(k1)
            Wipe.wipe(password)
            Sample(opsLimit, memLimitMiB, round, millis)
        }
    }
}
