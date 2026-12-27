package gkx.platform

/**
 * OS 提供の暗号(端末鍵での ES256 署名・HMAC)のインターフェース。M1 は契約だけで、実体は M2。
 * 秘密鍵は OS 側(Keychain / Keystore)に留まり、呼び出し側には [keyAlias] で参照する。
 */
interface OsCrypto {
    /** ES256(ECDSA P-256 + SHA-256)で署名する。署名は r || s の 64 バイト。 */
    fun es256Sign(keyAlias: String, message: ByteArray): ByteArray

    /** ES256 の公開鍵(非圧縮点 65 バイト)。 */
    fun es256PublicKey(keyAlias: String): ByteArray

    /** HMAC-SHA256。 */
    fun hmacSha256(keyAlias: String, message: ByteArray): ByteArray
}

/** M1 の [OsCrypto]。呼ばれたら [UnsupportedOperationException] を投げる(実体は M2)。 */
expect fun platformOsCrypto(): OsCrypto

internal object UnsupportedOsCrypto : OsCrypto {
    private fun unsupported(): Nothing = throw UnsupportedOperationException("OsCrypto is not implemented in M1 (planned for M2)")
    override fun es256Sign(keyAlias: String, message: ByteArray): ByteArray = unsupported()
    override fun es256PublicKey(keyAlias: String): ByteArray = unsupported()
    override fun hmacSha256(keyAlias: String, message: ByteArray): ByteArray = unsupported()
}
