package gkx.crypto

/** Ed25519 の鍵ペア。[secretKey] は libsodium 形式の 64 バイト(種 ‖ 公開鍵)。使用後に [Wipe] する。 */
class SignKeyPair(val publicKey: ByteArray, val secretKey: ByteArray)

/** Ed25519(`crypto_sign_detached`)。署名は決定論。端末署名・account_auth・管理者署名で共通。 */
object Signer {
    const val SEED_BYTES = 32
    const val PUBLIC_KEY_BYTES = 32
    const val SIGNATURE_BYTES = 64

    fun keyPairFromSeed(seed: ByteArray): SignKeyPair {
        require(seed.size == SEED_BYTES) { "seed は 32 バイト" }
        val kp = Sodium.signSeedKeypair(seed)
        return SignKeyPair(kp.publicKey, kp.secretKey)
    }

    fun generate(random: RandomSource = SystemRandom): SignKeyPair {
        val seed = random.nextBytes(SEED_BYTES)
        try {
            return keyPairFromSeed(seed)
        } finally {
            Wipe.wipe(seed)
        }
    }

    fun sign(message: ByteArray, secretKey: ByteArray): ByteArray {
        require(secretKey.size == 64) { "secretKey は 64 バイト" }
        return Sodium.signDetached(message, secretKey)
    }

    /** 種から署名する(鍵ペアを一時的に作ってゼロ化する)。 */
    fun signWithSeed(message: ByteArray, seed: ByteArray): ByteArray {
        val kp = keyPairFromSeed(seed)
        try {
            return sign(message, kp.secretKey)
        } finally {
            Wipe.wipe(kp.secretKey)
        }
    }

    fun verify(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean =
        signature.size == SIGNATURE_BYTES && publicKey.size == PUBLIC_KEY_BYTES &&
            Sodium.signVerifyDetached(signature, message, publicKey)
}

/**
 * 署名対象バイト列の組み立て(正は `protocol/vectors/` の `request_signature` / `enroll_signature`)。
 */
object SignedMessages {
    /**
     * `method\npath_and_query\nsha256hex(body)\nts\nnonce_b64\nproto`(末尾改行なし)。
     * nonce_b64 はヘッダの Base64 文字列そのまま。
     */
    fun requestCanonical(method: String, pathAndQuery: String, body: ByteArray, ts: Long, nonceB64: String, proto: Int): ByteArray {
        val bodyHex = Sodium.sha256(body).toHexLower()
        return "$method\n$pathAndQuery\n$bodyHex\n$ts\n$nonceB64\n$proto".encodeToByteArray()
    }

    /** `"GKX-ENROLL-v1\n" ‖ member_id ‖ "\n" ‖ challenge_b64 ‖ "\n" ‖ device_id ‖ "\n" ‖ device_sign_pk_b64`(UTF-8)。 */
    fun enrollDevice(memberId: String, challengeB64: String, deviceId: String, deviceSignPkB64: String): ByteArray =
        "GKX-ENROLL-v1\n$memberId\n$challengeB64\n$deviceId\n$deviceSignPkB64".encodeToByteArray()
}

internal fun ByteArray.toHexLower(): String {
    val digits = "0123456789abcdef"
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xff
        sb.append(digits[v ushr 4]).append(digits[v and 15])
    }
    return sb.toString()
}
