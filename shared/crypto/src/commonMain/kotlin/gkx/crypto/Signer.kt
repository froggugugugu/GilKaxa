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

    // ---- 家族リカバリー(ADR-004 改訂。ベクタ `family_recovery_complete`)。ID は正規形の UUID だけ(区切りの LF を混ぜさせない) ----

    /**
     * `PUT /v1/recovery/config` の `current_auth_sig` の対象: `"GKX-FRCONFIG-v1"`・member_id・端末 ID・版(10 進)・approver_member_id・
     * `sha256hex(share_srv ‖ LF ‖ approver_share ‖ LF ‖ family_wrap ‖ LF ‖ family_auth_pk)` を LF でつなぐ(4 つは本文に入れた Base64 の文字列のまま)。
     */
    fun familyRecoveryConfig(
        memberId: String,
        deviceId: String,
        version: Long,
        approverMemberId: String,
        shareSrvB64: String,
        approverShareB64: String,
        familyWrapB64: String,
        familyAuthPkB64: String,
    ): ByteArray {
        requireUuids(memberId, deviceId, approverMemberId)
        require(version >= 1) { "設定の版は 1 以上" }
        val content = Hashes.sha256Hex("$shareSrvB64\n$approverShareB64\n$familyWrapB64\n$familyAuthPkB64".encodeToByteArray())
        return "GKX-FRCONFIG-v1\n$memberId\n$deviceId\n$version\n$approverMemberId\n$content".encodeToByteArray()
    }

    /**
     * 完了(`complete`)の署名対象: `"GKX-FRCOMPLETE-v1"`・member_id・request_id・device_id・device_sign_pk の Base64・
     * sha256hex(資格情報の canonical)・sha256hex(復旧コードの canonical)を LF でつなぐ。署名鍵は `K_fr_auth`([FamilyRecovery.deriveKeys])。
     */
    fun familyRecoveryComplete(
        memberId: String,
        requestId: String,
        deviceId: String,
        deviceSignPkB64: String,
        credentialsCanonical: String,
        recoveryCanonical: String,
    ): ByteArray {
        requireUuids(memberId, requestId, deviceId)
        return ("GKX-FRCOMPLETE-v1\n$memberId\n$requestId\n$deviceId\n$deviceSignPkB64\n" +
            Hashes.sha256Hex(credentialsCanonical.encodeToByteArray()) + "\n" +
            Hashes.sha256Hex(recoveryCanonical.encodeToByteArray())).encodeToByteArray()
    }

    /** 取り消し(`undo`)の `old_auth_sig` の対象: `"GKX-FRUNDO-v1"`・member_id・request_id・端末 ID を LF でつなぐ。署名鍵は復旧の前の account_auth 鍵。 */
    fun familyRecoveryUndo(memberId: String, requestId: String, deviceId: String): ByteArray {
        requireUuids(memberId, requestId, deviceId)
        return "GKX-FRUNDO-v1\n$memberId\n$requestId\n$deviceId".encodeToByteArray()
    }

    /**
     * 照合の文字列のもと: `SHA-256("GKX-FRVERIFY-v1\n" ‖ server_id ‖ "\n" ‖ member_id ‖ "\n" ‖ request_id ‖ "\n" ‖ 一時公開鍵(32 バイトの生値))`。
     * 先頭 10 バイトを 256 語の表で引くのは呼び出し側(語の表は公開鍵の指紋と同じ)。
     */
    fun familyRecoveryVerifyDigest(serverId: String, memberId: String, requestId: String, ephemeralPk: ByteArray): ByteArray {
        require(RestoreIds.isCanonical(serverId)) { "server_id が正規形でない" }
        requireUuids(memberId, requestId)
        require(ephemeralPk.size == 32) { "一時公開鍵は 32 バイト" }
        return Hashes.sha256("GKX-FRVERIFY-v1\n$serverId\n$memberId\n$requestId\n".encodeToByteArray() + ephemeralPk)
    }

    private fun requireUuids(vararg ids: String) {
        for (id in ids) require(Uuid.isCanonical(id)) { "ID が正規形の UUID でない" }
    }

    /**
     * 復元の宣言の署名対象(ARCH 付録 B.3a。ベクタ `restore_declaration`):
     * `"GKX-RESTORE-v1\n" ‖ server_id ‖ "\n" ‖ restore_id ‖ "\n" ‖ base_restore_id ‖ "\n" ‖ head_seq ‖ "\n" ‖ declared_at`
     * (UTF-8、ID は 16 進 32 文字のまま、整数は 10 進、末尾改行なし)。ID が正規形でない・整数が負なら [IllegalArgumentException]
     * (区切りの LF を ID に混ぜて別の対象に化けさせない)。
     */
    fun restoreDeclaration(serverId: String, restoreId: String, baseRestoreId: String, headSeq: Long, declaredAt: Long): ByteArray {
        requireRestoreFields(serverId, restoreId, baseRestoreId, headSeq)
        require(declaredAt >= 0) { "declared_at は 0 以上" }
        return "GKX-RESTORE-v1\n$serverId\n$restoreId\n$baseRestoreId\n$headSeq\n$declaredAt".encodeToByteArray()
    }

    /**
     * 復元の確認コード(サーバーの `gilkaxad restore` と管理者の端末が同じ値を出す):
     * `SHA-256("GKX-RESTORE-CODE-v1\n" ‖ server_id ‖ "\n" ‖ restore_id ‖ "\n" ‖ base_restore_id ‖ "\n" ‖ head_seq)` の先頭 10 バイトを
     * Crockford Base32(大文字 16 文字)にし、4 文字ごとにハイフンで区切る(例 `ANDB-B1MD-50M1-4AYP`)。declared_at は含めない。
     */
    fun restoreConfirmCode(serverId: String, restoreId: String, baseRestoreId: String, headSeq: Long): String {
        requireRestoreFields(serverId, restoreId, baseRestoreId, headSeq)
        val digest = Hashes.sha256("GKX-RESTORE-CODE-v1\n$serverId\n$restoreId\n$baseRestoreId\n$headSeq".encodeToByteArray())
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val sb = StringBuilder(19)
        var buffer = 0
        var bits = 0
        var count = 0
        for (i in 0 until 10) {
            buffer = (buffer shl 8) or (digest[i].toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                if (count > 0 && count % 4 == 0) sb.append('-')
                sb.append(alphabet[(buffer ushr (bits - 5)) and 31])
                bits -= 5
                count++
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        return sb.toString()
    }

    /**
     * メンバーの名簿の署名対象(ADR-020 判断 3。ベクタ `member_roster`)。UTF-8 の行を LF でつなぐ(末尾改行なし):
     * `GKX-ROSTER-v1`、`server_id`、`version`(10 進)、人数(10 進)、続けてメンバーごとに `member_id`、`personal_pk`(標準 Base64)、
     * `status`、表示名の UTF-8 の Base64 の 4 行。メンバーは `member_id` の昇順に並べ直す。
     * `server_id` が正規形でない・版が 1 未満・メンバーが空・ID が正規形でない・ID の重複・公開鍵が 32 バイトでない・
     * 状態が `active` / `disabled` 以外なら [IllegalArgumentException](区切りの LF を値に混ぜて別の対象に化けさせない)。
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    fun memberRoster(serverId: String, version: Long, members: List<RosterEntry>): ByteArray {
        require(RestoreIds.isCanonical(serverId)) { "server_id は小文字 16 進 32 文字" }
        require(version >= 1) { "名簿の版は 1 以上" }
        require(members.isNotEmpty()) { "名簿が空" }
        val sorted = members.sortedBy { it.memberId }
        val sb = StringBuilder("GKX-ROSTER-v1\n").append(serverId).append('\n').append(version).append('\n').append(sorted.size)
        var prev: String? = null
        for (m in sorted) {
            require(Uuid.isCanonical(m.memberId)) { "member_id が正規形の UUID でない" }
            require(m.memberId != prev) { "member_id が重複している" }
            require(m.personalPk.size == 32) { "personal_pk は 32 バイト" }
            require(m.status == ROSTER_ACTIVE || m.status == ROSTER_DISABLED) { "名簿の状態は active / disabled" }
            prev = m.memberId
            sb.append('\n').append(m.memberId)
                .append('\n').append(kotlin.io.encoding.Base64.encode(m.personalPk))
                .append('\n').append(m.status)
                .append('\n').append(kotlin.io.encoding.Base64.encode(m.displayName.encodeToByteArray()))
        }
        return sb.toString().encodeToByteArray()
    }

    const val ROSTER_ACTIVE = "active"
    const val ROSTER_DISABLED = "disabled"

    private fun requireRestoreFields(serverId: String, restoreId: String, baseRestoreId: String, headSeq: Long) {
        require(RestoreIds.isCanonical(serverId)) { "server_id は小文字 16 進 32 文字" }
        require(RestoreIds.isCanonical(restoreId)) { "restore_id は小文字 16 進 32 文字" }
        require(RestoreIds.isCanonical(baseRestoreId)) { "base_restore_id は小文字 16 進 32 文字" }
        require(headSeq >= 0) { "head_seq は 0 以上" }
    }
}

/** 名簿の 1 人([SignedMessages.memberRoster] の入力)。[status] は `active` / `disabled`。 */
class RosterEntry(val memberId: String, val personalPk: ByteArray, val displayName: String, val status: String)

/**
 * 復元の系統の識別子 `restore_id`(16 バイト乱数の小文字 16 進 32 文字。UUID ではない)と `server_id`(同形式)の正規形の検査。
 * 小文字の ASCII 16 進だけを受ける(大文字・全角・長さ違いは別の ID として扱わず拒否)。
 */
object RestoreIds {
    const val LENGTH = 32

    fun isCanonical(id: String): Boolean {
        if (id.length != LENGTH) return false
        for (c in id) if (c !in '0'..'9' && c !in 'a'..'f') return false
        return true
    }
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
