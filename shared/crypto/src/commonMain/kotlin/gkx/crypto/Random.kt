package gkx.crypto

/**
 * 乱数の注入口(NFR-010: 決定論テスト)。本番は [SystemRandom]、テストは固定バイト列を返す実装を渡す。
 * ノンス・鍵・ソルトなど「ランダムであるべき値」はすべてここから取る。
 */
fun interface RandomSource {
    fun nextBytes(size: Int): ByteArray
}

/** libsodium の `randombytes_buf`(OS の CSPRNG)。 */
object SystemRandom : RandomSource {
    override fun nextBytes(size: Int): ByteArray {
        require(size >= 0) { "size は 0 以上" }
        return Sodium.randomBytes(size)
    }
}
