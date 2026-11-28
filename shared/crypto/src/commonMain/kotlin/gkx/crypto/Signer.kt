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

    /**
     * credentials の canonical(`recover` と `PUT /v1/me/credentials` で共通。ベクタ `recover_signature`):
     * `kdf_salt_b64`・`alg:opslimit:memlimit`・`account_auth_pk_b64`・`e_wrap_b64`・`admin_sign_wrap_b64`(無ければ空)を LF で連結(末尾に LF は付けない)。
     */
    fun credentialsCanonical(
        kdfSaltB64: String,
        kdfParams: KdfParams,
        accountAuthPkB64: String,
        eWrapB64: String,
        adminSignWrapB64: String?,
    ): String = listOf(
        kdfSaltB64, "${KdfParams.WIRE_ALG}:${kdfParams.opsLimit}:${kdfParams.memLimitBytes}", accountAuthPkB64, eWrapB64, adminSignWrapB64 ?: "",
    ).joinToString("\n")

    /** `"GKX-RECOVER-v1\n" ‖ member_id ‖ "\n" ‖ challenge_b64 ‖ "\n" ‖ device_id ‖ "\n" ‖ device_sign_pk_b64 ‖ "\n" ‖ sha256hex(credentials の canonical)`。 */
    fun recover(memberId: String, challengeB64: String, deviceId: String, deviceSignPkB64: String, credentialsCanonical: String): ByteArray =
        ("GKX-RECOVER-v1\n$memberId\n$challengeB64\n$deviceId\n$deviceSignPkB64\n" +
            Hashes.sha256Hex(credentialsCanonical.encodeToByteArray())).encodeToByteArray()

    /** recovery の canonical: `recovery_wrap_b64 ‖ "\n" ‖ recovery_auth_pk_b64`(`PUT /v1/me/credentials` の `recovery`)。 */
    fun recoveryCanonical(recoveryWrapB64: String, recoveryAuthPkB64: String): String = "$recoveryWrapB64\n$recoveryAuthPkB64"

    /**
     * `PUT /v1/me/credentials` の `current_auth_sig` の対象(PJM 決定): `"GKX-CREDCHANGE-v1\n" ‖ member_id ‖ "\n" ‖ device_id ‖ "\n" ‖
     * sha256hex(credentials の canonical。無ければ空文字列) ‖ "\n" ‖ sha256hex(recovery の canonical。無ければ空文字列)`。
     * 【仮定】「無ければ空文字列」は、canonical を空文字列として SHA-256 を取る(ハッシュ自体を空にしない)と読む。ベクタ `credentials_change` で照合する。
     */
    fun credentialsChange(memberId: String, deviceId: String, credentialsCanonical: String?, recoveryCanonical: String?): ByteArray =
        ("GKX-CREDCHANGE-v1\n$memberId\n$deviceId\n" +
            Hashes.sha256Hex((credentialsCanonical ?: "").encodeToByteArray()) + "\n" +
            Hashes.sha256Hex((recoveryCanonical ?: "").encodeToByteArray())).encodeToByteArray()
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
