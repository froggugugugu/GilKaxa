package gkx.crypto

import com.sun.jna.Library
import com.sun.jna.Native

/**
 * libsodium の C 関数を JNA で直接呼ぶ(interface mapping)。
 * 注意: `unsigned long long` と `size_t` はどちらも 64 ビット(macOS arm64 / Linux x86_64・arm64)なので Kotlin の Long で受ける。
 * ByteArray は JNA が呼び出し中だけ固定してポインタとして渡す(空配列も可、戻りでコピーバックされる)。
 */
private interface LibSodium : Library {
    fun sodium_init(): Int
    fun sodium_version_string(): String
    fun crypto_pwhash(out: ByteArray, outlen: Long, passwd: ByteArray, passwdlen: Long, salt: ByteArray, opslimit: Long, memlimit: Long, alg: Int): Int
    fun crypto_pwhash_str_verify(str: String, passwd: ByteArray, passwdlen: Long): Int
    fun crypto_pwhash_alg_argon2id13(): Int
    fun crypto_kdf_derive_from_key(subkey: ByteArray, subkeyLen: Long, subkeyId: Long, ctx: ByteArray, key: ByteArray): Int
    fun crypto_generichash(out: ByteArray, outlen: Long, `in`: ByteArray, inlen: Long, key: ByteArray?, keylen: Long): Int
    fun crypto_aead_xchacha20poly1305_ietf_encrypt(c: ByteArray, clenP: LongArray?, m: ByteArray, mlen: Long, ad: ByteArray, adlen: Long, nsec: ByteArray?, npub: ByteArray, k: ByteArray): Int
    fun crypto_aead_xchacha20poly1305_ietf_decrypt(m: ByteArray, mlenP: LongArray?, nsec: ByteArray?, c: ByteArray, clen: Long, ad: ByteArray, adlen: Long, npub: ByteArray, k: ByteArray): Int
    fun crypto_box_keypair(pk: ByteArray, sk: ByteArray): Int
    fun crypto_box_seed_keypair(pk: ByteArray, sk: ByteArray, seed: ByteArray): Int
    fun crypto_box_seal(c: ByteArray, m: ByteArray, mlen: Long, pk: ByteArray): Int
    fun crypto_box_seal_open(m: ByteArray, c: ByteArray, clen: Long, pk: ByteArray, sk: ByteArray): Int
    fun crypto_box_easy(c: ByteArray, m: ByteArray, mlen: Long, n: ByteArray, pk: ByteArray, sk: ByteArray): Int
    fun crypto_box_open_easy(m: ByteArray, c: ByteArray, clen: Long, n: ByteArray, pk: ByteArray, sk: ByteArray): Int
    fun crypto_scalarmult(q: ByteArray, n: ByteArray, p: ByteArray): Int
    fun crypto_scalarmult_base(q: ByteArray, n: ByteArray): Int
    fun crypto_sign_seed_keypair(pk: ByteArray, sk: ByteArray, seed: ByteArray): Int
    fun crypto_sign_detached(sig: ByteArray, siglenP: LongArray?, m: ByteArray, mlen: Long, sk: ByteArray): Int
    fun crypto_sign_verify_detached(sig: ByteArray, m: ByteArray, mlen: Long, pk: ByteArray): Int
    fun crypto_sign(sm: ByteArray, smlenP: LongArray?, m: ByteArray, mlen: Long, sk: ByteArray): Int
    fun crypto_sign_open(m: ByteArray, mlenP: LongArray?, sm: ByteArray, smlen: Long, pk: ByteArray): Int
    fun crypto_hash_sha256(out: ByteArray, `in`: ByteArray, inlen: Long): Int
    fun randombytes_buf(buf: ByteArray, size: Long)
    fun sodium_memzero(pnt: ByteArray, len: Long)
    fun sodium_pad(paddedLenP: LongArray, buf: ByteArray, unpaddedLen: Long, blockSize: Long, maxLen: Long): Int
    fun sodium_unpad(unpaddedLenP: LongArray, buf: ByteArray, paddedLen: Long, blockSize: Long): Int
}

/**
 * 読み込んだ libsodium の版の検査。明示のパス指定([explicitPath])が無いときはシステムの検索パスから読むので、
 * 自前ビルドの版([EXPECTED_SODIUM_VERSION])と違うライブラリ(古い版・差し替えられたもの)なら失敗にする。
 * 明示のパス指定があるときは、指定した側の責任として版の違いを許す。
 */
internal fun checkSodiumVersion(explicitPath: String?, actualVersion: String?) {
    if (explicitPath != null) return
    check(actualVersion == EXPECTED_SODIUM_VERSION) {
        "システムの libsodium の版が期待と違う(期待 $EXPECTED_SODIUM_VERSION、実際 $actualVersion)。" +
            "gkx.sodium.path か GKX_SODIUM_LIB で自前ビルドのライブラリを指定すること"
    }
}

internal actual object Sodium {
    /**
     * ライブラリの場所: システムプロパティ `gkx.sodium.path`(絶対パス)> 環境変数 GKX_SODIUM_LIB > JNA の検索パスの "sodium"。
     * 本実装では JAR 内に同梱して一時ディレクトリへ展開した絶対パスを渡す形にする想定(S-1b.md 参照)。
     * パス未指定でシステムのライブラリを読んだ場合は版を照合する([checkSodiumVersion])。
     */
    private val lib: LibSodium by lazy {
        val explicit = System.getProperty("gkx.sodium.path") ?: System.getenv("GKX_SODIUM_LIB")
        val l = Native.load(explicit ?: "sodium", LibSodium::class.java)
        checkSodiumVersion(explicit, l.sodium_version_string())
        check(l.sodium_init() >= 0) { "sodium_init 失敗" }
        l
    }
    private val ALG_ARGON2ID13 get() = lib.crypto_pwhash_alg_argon2id13()

    actual fun init() { lib }

    actual fun versionString(): String = lib.sodium_version_string()

    actual fun pwhashArgon2id(password: ByteArray, salt: ByteArray, opsLimit: ULong, memLimit: Long, outLen: Int): ByteArray? {
        val out = ByteArray(outLen)
        val rc = lib.crypto_pwhash(out, outLen.toLong(), password, password.size.toLong(), salt, opsLimit.toLong(), memLimit, ALG_ARGON2ID13)
        return if (rc == 0) out else null
    }

    actual fun pwhashStrVerify(hash: String, password: ByteArray): Boolean =
        lib.crypto_pwhash_str_verify(hash, password, password.size.toLong()) == 0

    actual fun kdfDeriveFromKey(subkeyLen: Int, subkeyId: ULong, context: ByteArray, master: ByteArray): ByteArray {
        require(context.size == 8 && master.size == 32)
        val out = ByteArray(subkeyLen)
        check(lib.crypto_kdf_derive_from_key(out, subkeyLen.toLong(), subkeyId.toLong(), context, master) == 0) { "kdf 失敗" }
        return out
    }

    actual fun genericHash(input: ByteArray, outLen: Int, key: ByteArray?): ByteArray {
        val out = ByteArray(outLen)
        check(lib.crypto_generichash(out, outLen.toLong(), input, input.size.toLong(), key, (key?.size ?: 0).toLong()) == 0) { "generichash 失敗" }
        return out
    }

    actual fun xchachaEncrypt(message: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        val c = ByteArray(message.size + 16)
        check(lib.crypto_aead_xchacha20poly1305_ietf_encrypt(c, null, message, message.size.toLong(), ad, ad.size.toLong(), null, nonce, key) == 0)
        return c
    }

    actual fun xchachaDecrypt(cipher: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray? {
        if (cipher.size < 16) return null
        val m = ByteArray(cipher.size - 16)
        val rc = lib.crypto_aead_xchacha20poly1305_ietf_decrypt(m, null, null, cipher, cipher.size.toLong(), ad, ad.size.toLong(), nonce, key)
        if (rc == 0) return m
        memzero(m)
        return null
    }

    actual fun boxKeypair(): SodiumKeyPair {
        val pk = ByteArray(32); val sk = ByteArray(32)
        check(lib.crypto_box_keypair(pk, sk) == 0)
        return SodiumKeyPair(pk, sk)
    }

    actual fun boxSeedKeypair(seed: ByteArray): SodiumKeyPair {
        val pk = ByteArray(32); val sk = ByteArray(32)
        check(lib.crypto_box_seed_keypair(pk, sk, seed) == 0)
        return SodiumKeyPair(pk, sk)
    }

    actual fun boxSeal(message: ByteArray, publicKey: ByteArray): ByteArray {
        val c = ByteArray(message.size + 48)
        check(lib.crypto_box_seal(c, message, message.size.toLong(), publicKey) == 0)
        return c
    }

    actual fun boxSealOpen(sealed: ByteArray, publicKey: ByteArray, secretKey: ByteArray): ByteArray? {
        if (sealed.size < 48) return null
        val m = ByteArray(sealed.size - 48)
        if (lib.crypto_box_seal_open(m, sealed, sealed.size.toLong(), publicKey, secretKey) == 0) return m
        memzero(m)
        return null
    }

    actual fun boxEasy(message: ByteArray, nonce: ByteArray, recipientPublicKey: ByteArray, senderSecretKey: ByteArray): ByteArray {
        val c = ByteArray(message.size + 16)
        check(lib.crypto_box_easy(c, message, message.size.toLong(), nonce, recipientPublicKey, senderSecretKey) == 0) { "crypto_box_easy 失敗(不正な公開鍵)" }
        return c
    }

    actual fun boxOpenEasy(cipher: ByteArray, nonce: ByteArray, senderPublicKey: ByteArray, recipientSecretKey: ByteArray): ByteArray? {
        if (cipher.size < 16) return null
        val m = ByteArray(cipher.size - 16)
        if (lib.crypto_box_open_easy(m, cipher, cipher.size.toLong(), nonce, senderPublicKey, recipientSecretKey) == 0) return m
        memzero(m)
        return null
    }

    actual fun scalarmult(n: ByteArray, p: ByteArray): ByteArray {
        val q = ByteArray(32)
        check(lib.crypto_scalarmult(q, n, p) == 0) { "scalarmult 失敗(低位数の点など)" }
        return q
    }

    actual fun scalarmultBase(n: ByteArray): ByteArray {
        val q = ByteArray(32)
        check(lib.crypto_scalarmult_base(q, n) == 0)
        return q
    }

    actual fun signSeedKeypair(seed: ByteArray): SodiumKeyPair {
        val pk = ByteArray(32); val sk = ByteArray(64)
        check(lib.crypto_sign_seed_keypair(pk, sk, seed) == 0)
        return SodiumKeyPair(pk, sk)
    }

    actual fun signDetached(message: ByteArray, secretKey: ByteArray): ByteArray {
        val sig = ByteArray(64)
        check(lib.crypto_sign_detached(sig, null, message, message.size.toLong(), secretKey) == 0)
        return sig
    }

    actual fun signVerifyDetached(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean =
        signature.size == 64 && lib.crypto_sign_verify_detached(signature, message, message.size.toLong(), publicKey) == 0

    actual fun sign(message: ByteArray, secretKey: ByteArray): ByteArray {
        val sm = ByteArray(message.size + 64)
        check(lib.crypto_sign(sm, null, message, message.size.toLong(), secretKey) == 0)
        return sm
    }

    actual fun signOpen(signed: ByteArray, publicKey: ByteArray): ByteArray? {
        if (signed.size < 64) return null
        val m = ByteArray(signed.size - 64)
        return if (lib.crypto_sign_open(m, null, signed, signed.size.toLong(), publicKey) == 0) m else null
    }

    actual fun sha256(input: ByteArray): ByteArray {
        val out = ByteArray(32)
        check(lib.crypto_hash_sha256(out, input, input.size.toLong()) == 0)
        return out
    }

    actual fun randomBytes(size: Int): ByteArray {
        val out = ByteArray(size)
        if (size > 0) lib.randombytes_buf(out, size.toLong())
        return out
    }

    actual fun memzero(buf: ByteArray) { lib.sodium_memzero(buf, buf.size.toLong()) }

    actual fun pad(data: ByteArray, blockSize: Int): ByteArray {
        val max = data.size + blockSize
        val buf = data.copyOf(max) // 平文の複製。成功・失敗にかかわらずゼロ化する
        try {
            val len = LongArray(1)
            check(lib.sodium_pad(len, buf, data.size.toLong(), blockSize.toLong(), max.toLong()) == 0)
            return buf.copyOf(len[0].toInt())
        } finally {
            memzero(buf)
        }
    }

    actual fun unpad(padded: ByteArray, blockSize: Int): ByteArray? {
        val len = LongArray(1)
        return if (lib.sodium_unpad(len, padded, padded.size.toLong(), blockSize.toLong()) == 0) padded.copyOf(len[0].toInt()) else null
    }
}
