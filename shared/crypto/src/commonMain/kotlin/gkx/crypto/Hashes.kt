package gkx.crypto

/** 公開のハッシュ API。実体は libsodium の `crypto_hash_sha256`(自前実装はしない)。 */
object Hashes {
    /** SHA-256(FIPS 180-4)。戻り値は 32 バイト。 */
    fun sha256(data: ByteArray): ByteArray {
        Sodium.init()
        return Sodium.sha256(data)
    }

    /** SHA-256 の小文字 16 進(署名対象に入れるハッシュ)。 */
    fun sha256Hex(data: ByteArray): String = sha256(data).toHexLower()
}
