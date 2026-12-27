package gkx.app.recovery

import gkx.app.admin.PublicKeyFingerprint
import gkx.crypto.SignedMessages

/**
 * 家族リカバリーの照合の文字列(ADR-004 改訂 判断 5。ベクタ `family_recovery_complete` の `verification_words`)。
 * 新しい端末と承認者の端末が、復旧の QR の内容(本人・要求 ID・一時公開鍵)と接続先の `server_id` から同じ 10 語を出し、2 台で見比べる。
 * 語の表は公開鍵の指紋([PublicKeyFingerprint.WORDS])と同じ。
 */
object VerificationWords {
    const val WORD_COUNT = 10

    /** ID が正規形でない・一時公開鍵が 32 バイトでないときは [IllegalArgumentException]。 */
    fun words(serverId: String, memberId: String, requestId: String, ephemeralPk: ByteArray): List<String> {
        val digest = SignedMessages.familyRecoveryVerifyDigest(serverId, memberId, requestId, ephemeralPk)
        return (0 until WORD_COUNT).map { PublicKeyFingerprint.WORDS[digest[it].toInt() and 0xff] }
    }

    /** 表示用(半角スペース区切り)。 */
    fun display(serverId: String, memberId: String, requestId: String, ephemeralPk: ByteArray): String =
        words(serverId, memberId, requestId, ephemeralPk).joinToString(" ")
}
