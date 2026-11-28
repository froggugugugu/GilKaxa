@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package gkx.crypto

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import libsodium.crypto_sign_detached
import libsodium.crypto_sign_seed_keypair
import libsodium.sodium_init

/** ByteArray を固定してポインタを渡す。空配列は 1 バイトのダミー領域を渡す(addressOf(0) の範囲外を避ける)。 */
private inline fun <R> ByteArray.ptr(block: (CPointer<UByteVar>) -> R): R =
    if (isEmpty()) memScoped { block(allocArray<UByteVar>(1)) }
    else usePinned { block(it.addressOf(0).reinterpret()) }

actual object Sodium {
    private val ready by lazy { check(sodium_init() >= 0) { "sodium_init 失敗" } }

    actual fun init() {
        ready
    }

    actual fun ed25519SignWithSeed(seed: ByteArray, message: ByteArray): Pair<ByteArray, ByteArray> {
        ready
        require(seed.size == 32) { "seed は 32 バイト" }
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        val sig = ByteArray(64)
        seed.ptr { s ->
            pk.ptr { p -> sk.ptr { k -> check(crypto_sign_seed_keypair(p, k, s) == 0) } }
        }
        message.ptr { m ->
            sig.ptr { g -> sk.ptr { k -> check(crypto_sign_detached(g, null, m, message.size.convert(), k) == 0) } }
        }
        sk.fill(0)
        return pk to sig
    }
}
