package gkx.platform

import kotlin.random.Random

/**
 * 非暗号用途の乱数の抽象(再試行のジッタ、テストの決定論的な差し替え、表示順の並べ替えなど)。
 * 暗号用の乱数(鍵・ノンス・ソルト・トークン)には使ってはならない。暗号用の乱数は `gkx.crypto.SystemRandom`。
 * checkNoPrimitivesOutsideCrypto により、platform には CSPRNG を置かない。
 */
interface RandomSource {
    fun nextBytes(size: Int): ByteArray
    fun nextLong(): Long
}

/**
 * 実行ごとに異なる非暗号の乱数(kotlin.random の既定。CSPRNG ではない)。
 * 暗号用途(鍵・ノンス・ソルト・トークン)に使ってはならない。暗号用の乱数は `gkx.crypto.SystemRandom`。
 */
object NonCryptoRandomSource : RandomSource {
    override fun nextBytes(size: Int): ByteArray = Random.Default.nextBytes(size)
    override fun nextLong(): Long = Random.Default.nextLong()
}

/** シード固定の決定論的な乱数(テスト用)。同じシードなら JVM / iOS で同じ列になる。 */
class SeededRandomSource(seed: Long) : RandomSource {
    private val random = Random(seed)
    override fun nextBytes(size: Int): ByteArray = random.nextBytes(size)
    override fun nextLong(): Long = random.nextLong()
}
