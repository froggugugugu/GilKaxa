package gkx.crypto

/** `sodium_memzero`。配列をその場でゼロ化する(パスワード・鍵の使用後)。 */
object Wipe {
    /**
     * JVM では JNA 経由のため best-effort(GC が複製した旧領域は消せない)。iOS は元の配列そのものをゼロ化する(S-1b 落とし穴 5)。
     */
    fun wipe(buf: ByteArray) {
        Sodium.memzero(buf)
    }
}

/** `sodium_pad` / `sodium_unpad`(ISO/IEC 7816-4)。アイテム本文のパディング(ブロック 32 バイト、付録 A.1)。 */
object Padding {
    const val ITEM_BLOCK_SIZE: Int = 32

    /** 常に 1 バイト以上のパディングを足し、結果は [blockSize] の倍数。 */
    fun pad(data: ByteArray, blockSize: Int = ITEM_BLOCK_SIZE): ByteArray {
        require(blockSize > 0) { "blockSize は正" }
        return Sodium.pad(data, blockSize)
    }

    /** 不正なパディングは null。 */
    fun unpad(padded: ByteArray, blockSize: Int = ITEM_BLOCK_SIZE): ByteArray? {
        require(blockSize > 0) { "blockSize は正" }
        return Sodium.unpad(padded, blockSize)
    }
}
