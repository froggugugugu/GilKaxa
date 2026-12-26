package gkx.app.admin

import gkx.crypto.Hashes
import gkx.crypto.Signer

/**
 * メンバーの公開鍵(`personal_pk`)の指紋を、対面で読み合わせられる短い単語列にする(A.5 / A.4 手順 7)。
 * ARCH に方式の指定が無いため【仮定】で次のとおり決める(単語表と語数は後から変える余地がある)。
 *
 * - 指紋 = SHA-256(`"GKX-FP-v1\n" ‖ member_id ‖ "\n" ‖ personal_pk`)(ハッシュは libsodium。自前実装なし)
 * - 先頭 [WORD_COUNT] バイトを 1 バイト = 1 語で単語表(256 語)に引く。10 語 = 80 ビット。
 * - 単語表は「子音 1 文字 + 母音で始まる 2 文字」の組(16 × 16)。発音しやすく、読み間違えにくい綴りだけを選んだ。
 *
 * メンバー本人の端末は自分の `member_id` / `personal_pk` から同じ関数で表示し、管理者の端末はサーバーが返した値から表示する。
 */
object PublicKeyFingerprint {
    const val WORD_COUNT = 10
    private const val DOMAIN = "GKX-FP-v1"

    private val ONSETS = listOf("b", "d", "f", "g", "h", "k", "l", "m", "n", "p", "r", "s", "t", "v", "w", "z")
    private val RIMES = listOf("an", "el", "in", "ob", "um", "ar", "ek", "il", "or", "us", "ay", "ow", "ep", "ib", "ot", "ak")

    /** 256 語の単語表(添字 = バイト値)。 */
    val WORDS: List<String> = ONSETS.flatMap { o -> RIMES.map { r -> o + r } }

    fun words(memberId: String, personalPk: ByteArray): List<String> {
        require(personalPk.size == Signer.PUBLIC_KEY_BYTES) { "personal_pk は 32 バイト" }
        val digest = Hashes.sha256("$DOMAIN\n$memberId\n".encodeToByteArray() + personalPk)
        return (0 until WORD_COUNT).map { WORDS[digest[it].toInt() and 0xff] }
    }

    /** 表示用(半角スペース区切り)。 */
    fun display(memberId: String, personalPk: ByteArray): String = words(memberId, personalPk).joinToString(" ")

    /** 読み合わせた(または入力した)単語列が一致するか。大文字小文字・空白の違いは無視する。 */
    fun matches(memberId: String, personalPk: ByteArray, spoken: String): Boolean {
        val given = spoken.trim().lowercase().split(Regex("\\s+"))
        return given == words(memberId, personalPk)
    }
}

/**
 * 承認の署名対象(`protocol/openapi.yaml` の approve):
 * `"GKX-APPROVE-v1" ‖ "\n" ‖ member_id ‖ "\n" ‖ personal_pk(32 バイトの生値)`。ベクタは無く、契約の記述が唯一の正【仮定】。
 */
object ApprovalMessage {
    const val PREFIX = "GKX-APPROVE-v1"

    fun build(memberId: String, personalPk: ByteArray): ByteArray {
        require(personalPk.size == Signer.PUBLIC_KEY_BYTES) { "personal_pk は 32 バイト" }
        return "$PREFIX\n$memberId\n".encodeToByteArray() + personalPk
    }

    /** 端末が共有時に行う検証(信頼の起点 = 招待 QR の `ak`。A.5)。 */
    fun verify(approvalSig: ByteArray, memberId: String, personalPk: ByteArray, adminSignPk: ByteArray): Boolean =
        personalPk.size == Signer.PUBLIC_KEY_BYTES && Signer.verify(approvalSig, build(memberId, personalPk), adminSignPk)
}
