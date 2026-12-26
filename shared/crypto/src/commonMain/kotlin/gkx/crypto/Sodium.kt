package gkx.crypto

/**
 * libsodium の薄い共通 API(S-1b → T30)。公開 API は Kdf / Aead / SealedBox / Signer 等で、これは内部の呼び出し口。入出力はすべて ByteArray(ゼロ化できる形)。
 * 実装は JVM = JNA(`libsodium.dylib` / `.so`)、iOS = cinterop(`libsodium.a` を静的リンク)。暗号処理は libsodium の呼び出しのみ。
 * 失敗の扱い: 検証・復号系は null / false、それ以外の想定外エラーは IllegalStateException。
 */
/** 自前ビルドして同梱する libsodium の版(`native/build-libsodium.sh` の VERSION と同じ)。 */
internal const val EXPECTED_SODIUM_VERSION = "1.0.22"

internal class SodiumKeyPair(val publicKey: ByteArray, val secretKey: ByteArray)

internal expect object Sodium {
    /** sodium_init。複数回呼んでよい。 */
    fun init()

    /** sodium_version_string(読み込んだ libsodium の版)。 */
    fun versionString(): String

    // crypto_pwhash(Argon2id 1.3)。出力 outLen は 16 以上、salt は 16B。
    fun pwhashArgon2id(password: ByteArray, salt: ByteArray, opsLimit: ULong, memLimit: Long, outLen: Int): ByteArray?
    /** crypto_pwhash_str_verify。hash は `$argon2id$...` の C 文字列。 */
    fun pwhashStrVerify(hash: String, password: ByteArray): Boolean

    /** crypto_kdf_derive_from_key。context は 8 バイト、master は 32B。 */
    fun kdfDeriveFromKey(subkeyLen: Int, subkeyId: ULong, context: ByteArray, master: ByteArray): ByteArray

    /** crypto_generichash(BLAKE2b)。key は null か 16〜64B。 */
    fun genericHash(input: ByteArray, outLen: Int, key: ByteArray? = null): ByteArray

    // crypto_aead_xchacha20poly1305_ietf(戻り値は暗号文 + 16B タグ。復号失敗は null)
    fun xchachaEncrypt(message: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray
    fun xchachaDecrypt(cipher: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray?

    // crypto_box(X25519)+ seal
    fun boxKeypair(): SodiumKeyPair
    fun boxSeedKeypair(seed: ByteArray): SodiumKeyPair
    fun boxSeal(message: ByteArray, publicKey: ByteArray): ByteArray
    fun boxSealOpen(sealed: ByteArray, publicKey: ByteArray, secretKey: ByteArray): ByteArray?

    // crypto_box_easy / crypto_box_open_easy(送り主つき。戻り値は MAC(16) ‖ 暗号文。nonce は 24B。開けなければ null)
    fun boxEasy(message: ByteArray, nonce: ByteArray, recipientPublicKey: ByteArray, senderSecretKey: ByteArray): ByteArray
    fun boxOpenEasy(cipher: ByteArray, nonce: ByteArray, senderPublicKey: ByteArray, recipientSecretKey: ByteArray): ByteArray?

    // crypto_scalarmult(X25519)
    fun scalarmult(n: ByteArray, p: ByteArray): ByteArray
    fun scalarmultBase(n: ByteArray): ByteArray

    // crypto_sign(Ed25519)
    fun signSeedKeypair(seed: ByteArray): SodiumKeyPair
    fun signDetached(message: ByteArray, secretKey: ByteArray): ByteArray
    fun signVerifyDetached(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean
    fun sign(message: ByteArray, secretKey: ByteArray): ByteArray
    fun signOpen(signed: ByteArray, publicKey: ByteArray): ByteArray?

    /** crypto_hash_sha256。 */
    fun sha256(input: ByteArray): ByteArray

    /** randombytes_buf(OS の CSPRNG)。 */
    fun randomBytes(size: Int): ByteArray

    // 周辺
    /** sodium_memzero(配列をその場でゼロ化)。 */
    fun memzero(buf: ByteArray)
    /** sodium_pad(ISO/IEC 7816-4 方式)。戻り値は blockSize の倍数長。 */
    fun pad(data: ByteArray, blockSize: Int): ByteArray
    fun unpad(padded: ByteArray, blockSize: Int): ByteArray?
}
