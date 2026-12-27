@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package gkx.crypto

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import libsodium.crypto_aead_xchacha20poly1305_ietf_decrypt
import libsodium.crypto_aead_xchacha20poly1305_ietf_encrypt
import libsodium.crypto_box_easy
import libsodium.crypto_box_keypair
import libsodium.crypto_box_open_easy
import libsodium.crypto_box_seal
import libsodium.crypto_box_seal_open
import libsodium.crypto_box_seed_keypair
import libsodium.crypto_generichash
import libsodium.crypto_hash_sha256
import libsodium.crypto_kdf_derive_from_key
import libsodium.crypto_pwhash
import libsodium.crypto_pwhash_alg_argon2id13
import libsodium.crypto_pwhash_str_verify
import libsodium.crypto_scalarmult
import libsodium.crypto_scalarmult_base
import libsodium.crypto_sign
import libsodium.crypto_sign_detached
import libsodium.crypto_sign_open
import libsodium.crypto_sign_seed_keypair
import libsodium.crypto_sign_verify_detached
import libsodium.randombytes_buf
import libsodium.sodium_init
import libsodium.sodium_memzero
import libsodium.sodium_pad
import libsodium.sodium_unpad
import libsodium.sodium_version_string
import kotlinx.cinterop.toKString

/** ByteArray を固定してポインタを渡す。空配列は 1 バイトのダミー領域を渡す(addressOf(0) の範囲外を避ける)。 */
private inline fun <R> ByteArray.ptr(block: (CPointer<UByteVar>) -> R): R =
    if (isEmpty()) memScoped { block(allocArray<UByteVar>(1)) }
    else usePinned { block(it.addressOf(0).reinterpret()) }

private fun ByteArray.u(): ULong = size.toULong()

internal actual object Sodium {
    private val ready by lazy {
        // 静的リンクなので版は固定のはず。ビルド物の取り違えを検出する
        val v = sodium_version_string()?.toKString()
        check(v == EXPECTED_SODIUM_VERSION) { "libsodium の版が期待と違う(期待 $EXPECTED_SODIUM_VERSION、実際 $v)" }
        check(sodium_init() >= 0) { "sodium_init 失敗" }
    }

    actual fun init() { ready }

    actual fun versionString(): String = sodium_version_string()?.toKString() ?: ""

    actual fun pwhashArgon2id(password: ByteArray, salt: ByteArray, opsLimit: ULong, memLimit: Long, outLen: Int): ByteArray? {
        ready
        val out = ByteArray(outLen)
        val rc = out.ptr { o -> password.ptr { p -> salt.ptr { s ->
            crypto_pwhash(o, outLen.toULong(), p.reinterpret<ByteVar>(), password.u(), s, opsLimit, memLimit.convert(), crypto_pwhash_alg_argon2id13())
        } } }
        return if (rc == 0) out else null
    }

    actual fun pwhashStrVerify(hash: String, password: ByteArray): Boolean {
        ready
        return memScoped {
            val h = hash.cstr.getPointer(this) // String は 2 つのオーバーロードが曖昧になるため C 文字列ポインタで渡す
            password.ptr { p -> crypto_pwhash_str_verify(h, p.reinterpret<ByteVar>(), password.u()) } == 0
        }
    }

    actual fun kdfDeriveFromKey(subkeyLen: Int, subkeyId: ULong, context: ByteArray, master: ByteArray): ByteArray {
        ready
        require(context.size == 8 && master.size == 32)
        val out = ByteArray(subkeyLen)
        val rc = out.ptr { o -> context.ptr { c -> master.ptr { k ->
            crypto_kdf_derive_from_key(o, subkeyLen.convert(), subkeyId, c.reinterpret<ByteVar>(), k)
        } } }
        check(rc == 0) { "kdf 失敗" }
        return out
    }

    actual fun genericHash(input: ByteArray, outLen: Int, key: ByteArray?): ByteArray {
        ready
        val out = ByteArray(outLen)
        val rc = out.ptr { o -> input.ptr { i ->
            if (key == null) crypto_generichash(o, outLen.convert(), i, input.u(), null, 0.convert())
            else key.ptr { k -> crypto_generichash(o, outLen.convert(), i, input.u(), k, key.size.convert()) }
        } }
        check(rc == 0) { "generichash 失敗" }
        return out
    }

    actual fun xchachaEncrypt(message: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        ready
        val c = ByteArray(message.size + 16)
        val rc = c.ptr { cp -> message.ptr { m -> ad.ptr { a -> nonce.ptr { n -> key.ptr { k ->
            crypto_aead_xchacha20poly1305_ietf_encrypt(cp, null, m, message.u(), a, ad.u(), null, n, k)
        } } } } }
        check(rc == 0)
        return c
    }

    actual fun xchachaDecrypt(cipher: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray? {
        ready
        if (cipher.size < 16) return null
        val m = ByteArray(cipher.size - 16)
        val rc = m.ptr { mp -> cipher.ptr { c -> ad.ptr { a -> nonce.ptr { n -> key.ptr { k ->
            crypto_aead_xchacha20poly1305_ietf_decrypt(mp, null, null, c, cipher.u(), a, ad.u(), n, k)
        } } } } }
        if (rc == 0) return m
        memzero(m)
        return null
    }

    actual fun boxKeypair(): SodiumKeyPair {
        ready
        val pk = ByteArray(32); val sk = ByteArray(32)
        check(pk.ptr { p -> sk.ptr { s -> crypto_box_keypair(p, s) } } == 0)
        return SodiumKeyPair(pk, sk)
    }

    actual fun boxSeedKeypair(seed: ByteArray): SodiumKeyPair {
        ready
        val pk = ByteArray(32); val sk = ByteArray(32)
        check(pk.ptr { p -> sk.ptr { s -> seed.ptr { d -> crypto_box_seed_keypair(p, s, d) } } } == 0)
        return SodiumKeyPair(pk, sk)
    }

    actual fun boxSeal(message: ByteArray, publicKey: ByteArray): ByteArray {
        ready
        val c = ByteArray(message.size + 48)
        check(c.ptr { cp -> message.ptr { m -> publicKey.ptr { k -> crypto_box_seal(cp, m, message.u(), k) } } } == 0)
        return c
    }

    actual fun boxSealOpen(sealed: ByteArray, publicKey: ByteArray, secretKey: ByteArray): ByteArray? {
        ready
        if (sealed.size < 48) return null
        val m = ByteArray(sealed.size - 48)
        val rc = m.ptr { mp -> sealed.ptr { c -> publicKey.ptr { pk -> secretKey.ptr { sk ->
            crypto_box_seal_open(mp, c, sealed.u(), pk, sk)
        } } } }
        if (rc == 0) return m
        memzero(m)
        return null
    }

    actual fun boxEasy(message: ByteArray, nonce: ByteArray, recipientPublicKey: ByteArray, senderSecretKey: ByteArray): ByteArray {
        ready
        val c = ByteArray(message.size + 16)
        val rc = c.ptr { cp -> message.ptr { m -> nonce.ptr { n -> recipientPublicKey.ptr { pk -> senderSecretKey.ptr { sk ->
            crypto_box_easy(cp, m, message.u(), n, pk, sk)
        } } } } }
        check(rc == 0) { "crypto_box_easy 失敗(不正な公開鍵)" }
        return c
    }

    actual fun boxOpenEasy(cipher: ByteArray, nonce: ByteArray, senderPublicKey: ByteArray, recipientSecretKey: ByteArray): ByteArray? {
        ready
        if (cipher.size < 16) return null
        val m = ByteArray(cipher.size - 16)
        val rc = m.ptr { mp -> cipher.ptr { c -> nonce.ptr { n -> senderPublicKey.ptr { pk -> recipientSecretKey.ptr { sk ->
            crypto_box_open_easy(mp, c, cipher.u(), n, pk, sk)
        } } } } }
        if (rc == 0) return m
        memzero(m)
        return null
    }

    actual fun scalarmult(n: ByteArray, p: ByteArray): ByteArray {
        ready
        val q = ByteArray(32)
        check(q.ptr { qp -> n.ptr { np -> p.ptr { pp -> crypto_scalarmult(qp, np, pp) } } } == 0) { "scalarmult 失敗" }
        return q
    }

    actual fun scalarmultBase(n: ByteArray): ByteArray {
        ready
        val q = ByteArray(32)
        check(q.ptr { qp -> n.ptr { np -> crypto_scalarmult_base(qp, np) } } == 0)
        return q
    }

    actual fun signSeedKeypair(seed: ByteArray): SodiumKeyPair {
        ready
        val pk = ByteArray(32); val sk = ByteArray(64)
        check(pk.ptr { p -> sk.ptr { s -> seed.ptr { d -> crypto_sign_seed_keypair(p, s, d) } } } == 0)
        return SodiumKeyPair(pk, sk)
    }

    actual fun signDetached(message: ByteArray, secretKey: ByteArray): ByteArray {
        ready
        val sig = ByteArray(64)
        check(sig.ptr { sp -> message.ptr { m -> secretKey.ptr { k -> crypto_sign_detached(sp, null, m, message.u(), k) } } } == 0)
        return sig
    }

    actual fun signVerifyDetached(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean {
        ready
        if (signature.size != 64) return false
        return signature.ptr { sp -> message.ptr { m -> publicKey.ptr { k -> crypto_sign_verify_detached(sp, m, message.u(), k) } } } == 0
    }

    actual fun sign(message: ByteArray, secretKey: ByteArray): ByteArray {
        ready
        val sm = ByteArray(message.size + 64)
        check(sm.ptr { sp -> message.ptr { m -> secretKey.ptr { k -> crypto_sign(sp, null, m, message.u(), k) } } } == 0)
        return sm
    }

    actual fun signOpen(signed: ByteArray, publicKey: ByteArray): ByteArray? {
        ready
        if (signed.size < 64) return null
        val m = ByteArray(signed.size - 64)
        val rc = m.ptr { mp -> signed.ptr { sp -> publicKey.ptr { k -> crypto_sign_open(mp, null, sp, signed.u(), k) } } }
        return if (rc == 0) m else null
    }

    actual fun sha256(input: ByteArray): ByteArray {
        ready
        val out = ByteArray(32)
        check(out.ptr { o -> input.ptr { i -> crypto_hash_sha256(o, i, input.u()) } } == 0)
        return out
    }

    actual fun randomBytes(size: Int): ByteArray {
        ready
        val out = ByteArray(size)
        if (size > 0) out.ptr { o -> randombytes_buf(o, size.convert()) }
        return out
    }

    actual fun memzero(buf: ByteArray) {
        ready
        if (buf.isNotEmpty()) buf.ptr { p -> sodium_memzero(p, buf.size.convert()) }
    }

    actual fun pad(data: ByteArray, blockSize: Int): ByteArray {
        ready
        val max = data.size + blockSize
        val buf = data.copyOf(max) // 平文の複製。成功・失敗にかかわらずゼロ化する
        try {
            val len = memScoped {
                val l = alloc<ULongVar>()
                check(buf.ptr { b -> sodium_pad(l.ptr.reinterpret(), b, data.u(), blockSize.convert(), max.convert()) } == 0)
                l.value.toInt()
            }
            return buf.copyOf(len)
        } finally {
            memzero(buf)
        }
    }

    actual fun unpad(padded: ByteArray, blockSize: Int): ByteArray? {
        ready
        return memScoped {
            val l = alloc<ULongVar>()
            val rc = padded.ptr { b -> sodium_unpad(l.ptr.reinterpret(), b, padded.u(), blockSize.convert()) }
            if (rc == 0) padded.copyOf(l.value.toInt()) else null
        }
    }
}
