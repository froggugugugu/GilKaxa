package gkx.crypto

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec

internal actual object OsP256 {
    private const val CURVE = "secp256r1"
    private const val KEY_ALGORITHM = "EC"

    // JCA の署名は既定で DER(r || s の形は別名)
    private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    private const val FIELD_SIZE = 32

    private val params: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance(KEY_ALGORITHM).apply { init(ECGenParameterSpec(CURVE)) }.getParameterSpec(ECParameterSpec::class.java)
    }

    actual fun generate(): ByteArray {
        val pair = KeyPairGenerator.getInstance(KEY_ALGORITHM).apply { initialize(ECGenParameterSpec(CURVE)) }.generateKeyPair()
        val w = (pair.public as ECPublicKey).w
        val out = ByteArray(1 + 3 * FIELD_SIZE)
        out[0] = 0x04
        putFixed(w.affineX, out, 1)
        putFixed(w.affineY, out, 1 + FIELD_SIZE)
        putFixed((pair.private as ECPrivateKey).s, out, 1 + 2 * FIELD_SIZE)
        return out
    }

    /**
     * JCA は秘密の値を BigInteger で持つので、JVM の中の写しは消せない(best-effort。development-patterns §8 の memzero と同じ扱い)。
     * ここで作った配列だけゼロにする。公開鍵の部分(先頭 65 バイト)は JCA では使わない(対かどうかは [P256.sign] が署名の後に確かめる)。
     * 鍵を読めない・署名できないは null。例外は原因ごと捨てる(文言や原因に鍵の値が入らないようにする)。
     */
    actual fun sign(x963PrivateKey: ByteArray, message: ByteArray): ByteArray? {
        val k = x963PrivateKey.copyOfRange(1 + 2 * FIELD_SIZE, 1 + 3 * FIELD_SIZE)
        return try {
            val key = KeyFactory.getInstance(KEY_ALGORITHM).generatePrivate(ECPrivateKeySpec(BigInteger(1, k), params))
            Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initSign(key)
                update(message)
                sign()
            }
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: RuntimeException) {
            // ProviderException など(秘密の値が範囲の外のときに出る実装がある)
            null
        } finally {
            k.fill(0)
        }
    }

    actual fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        val point = ECPoint(
            BigInteger(1, publicKey.copyOfRange(1, 1 + FIELD_SIZE)),
            BigInteger(1, publicKey.copyOfRange(1 + FIELD_SIZE, 1 + 2 * FIELD_SIZE)),
        )
        val key = KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(ECPublicKeySpec(point, params))
        Signature.getInstance(SIGNATURE_ALGORITHM).run {
            initVerify(key)
            update(message)
            verify(signature)
        }
    } catch (e: GeneralSecurityException) {
        false
    } catch (e: RuntimeException) {
        false
    }

    /** 正の整数を 32 バイトのビッグエンディアンで [out] の [offset] から書く(先頭の 0 を補う・符号の 0 を落とす)。 */
    private fun putFixed(value: BigInteger, out: ByteArray, offset: Int) {
        val bytes = value.toByteArray()
        try {
            val skip = if (bytes.size > FIELD_SIZE) bytes.size - FIELD_SIZE else 0
            val len = bytes.size - skip
            bytes.copyInto(out, offset + FIELD_SIZE - len, skip, bytes.size)
        } finally {
            bytes.fill(0)
        }
    }
}
