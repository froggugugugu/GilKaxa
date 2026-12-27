package gkx.app.onboarding

import gkx.app.common.Percent
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.SecretKeyCodec
import gkx.crypto.Wipe
import gkx.domain.isCanonicalUuid
import gkx.platform.NonCryptoRandomSource
import gkx.platform.RandomSource
import gkx.app.common.b64
import gkx.app.common.unb64

/**
 * 接続情報 QR(`gkx://connect?...`)の中身。新端末登録・復旧の入口(A.4)。
 * [adminSignPk] は管理者の署名公開鍵(信頼の起点 `ak`。A.5): 導入時に招待 QR から得た値(初代管理者は自分の公開鍵)。
 * 新端末登録・復旧では、これ以外に信頼の起点を得る手段が無い。
 */
class KitConnectInfo(val serverUrl: String, val fingerprint: String, val serverId: String, val memberId: String, val adminSignPk: ByteArray) {
    init {
        require(adminSignPk.size == 32) { "adminSignPk は 32 バイト" }
    }

    fun copy(
        serverUrl: String = this.serverUrl,
        fingerprint: String = this.fingerprint,
        serverId: String = this.serverId,
        memberId: String = this.memberId,
        adminSignPk: ByteArray = this.adminSignPk,
    ) = KitConnectInfo(serverUrl, fingerprint, serverId, memberId, adminSignPk)

    override fun equals(other: Any?): Boolean = other is KitConnectInfo && serverUrl == other.serverUrl && fingerprint == other.fingerprint &&
        serverId == other.serverId && memberId == other.memberId && adminSignPk.contentEquals(other.adminSignPk)

    override fun hashCode(): Int = listOf(serverUrl, fingerprint, serverId, memberId).hashCode() * 31 + adminSignPk.contentHashCode()

    override fun toString(): String = "KitConnectInfo(serverUrl=$serverUrl, serverId=$serverId, memberId=$memberId)"
}

/**
 * リカバリーキットの内容(A.4 手順 6 / FR-009): サーバー URL、SPKI 指紋、アカウント ID、管理者の署名公開鍵 `ak`、SK と復旧コード RC の表示形式。
 * SK / RC は表示形式(`SecretKeyCodec` / `RecoveryCodeCodec`。形式は同じ)の文字列としてここにだけ持ち、サーバーへは送らない
 * (サーバーへ行くのは RC から導いた `recovery_wrap` と `recovery_auth_pk` だけ)。RC は端末にも保存しない(キットにだけ印字する)。
 * [adminSignPk] は信頼の起点(A.5)。秘密ではないが、すり替えられると偽の管理者を信頼させられるので、キットと一緒に守る。
 * [unrecoverableIfBothLost] は常に true: 「キットとマスターパスワードの両方をなくすと復旧できない」旨を UI に必ず出すための印。
 * キットを手にした者はパスワードなしで復旧できる(T-13)ので、印字面に厳重保管の注意を載せる。
 */
class RecoveryKit(
    val serverUrl: String,
    val spkiFingerprint: String,
    val serverId: String,
    val accountId: String,
    val secretKeyDisplay: String,
    val recoveryCodeDisplay: String,
    /** 管理者の署名公開鍵(32 バイト)。メンバーは招待 QR の `ak`、管理者は自分の公開鍵。 */
    val adminSignPk: ByteArray,
) {
    init {
        require(adminSignPk.size == 32) { "adminSignPk は 32 バイト" }
    }

    val unrecoverableIfBothLost: Boolean = true

    /**
     * 接続 QR の文字列: `gkx://connect?v=1&u=&fp=&sid=&m=&ak=`。SK・RC は含めない(QR は撮影・共有されうる。別の欄に印字する)。
     * `ak` は必須(`ak` の無い古い形式は読めない)。
     */
    fun connectQrPayload(): String =
        "gkx://connect?v=1&u=${Percent.encode(serverUrl)}&fp=${Percent.encode(spkiFingerprint)}&sid=${Percent.encode(serverId)}" +
            "&m=${Percent.encode(accountId)}&ak=${Percent.encode(b64(adminSignPk))}"

    /** 印刷・保存用の文面。 */
    fun printableText(): String = buildString {
        appendLine("GilKaxa リカバリーキット")
        appendLine("サーバー: $serverUrl")
        appendLine("証明書の指紋(SPKI SHA-256): $spkiFingerprint")
        appendLine("アカウント ID: $accountId")
        appendLine("管理者の署名公開鍵: ${b64(adminSignPk)}")
        appendLine("シークレットキー: $secretKeyDisplay")
        appendLine("復旧コード: $recoveryCodeDisplay")
        appendLine("※ このキット(シークレットキーと復旧コード)とマスターパスワードの両方をなくすと、データは復旧できません。")
        appendLine("※ このキットがあれば、マスターパスワードがなくても復旧できます。金庫など安全な場所に保管し、写真やクラウドには保存しないでください。")
    }

    override fun toString(): String = "RecoveryKit(serverUrl=$serverUrl, accountId=$accountId, secretKey=<redacted>, recoveryCode=<redacted>)"

    companion object {
        /** `gkx://connect?...` を解析する。不正(版・URL・指紋・ID・`ak`)は null。`ak` の無い古い形式も null。 */
        fun parseConnectQr(text: String): KitConnectInfo? {
            val t = text.trim()
            val prefix = "gkx://connect?"
            if (!t.startsWith(prefix)) return null
            val p = parseQuery(t.substring(prefix.length)) ?: return null
            if (p["v"] != "1") return null
            val url = p["u"]?.takeIf { isHttpsUrl(it) } ?: return null
            val fp = p["fp"]?.takeIf { isFingerprint(it) } ?: return null
            val sid = p["sid"]?.takeIf { it.isNotEmpty() } ?: return null
            val m = p["m"]?.takeIf { isCanonicalUuid(it) } ?: return null
            val ak = p["ak"]?.let { unb64(it) }?.takeIf { it.size == 32 } ?: return null
            return KitConnectInfo(url, fp, sid, m, ak)
        }
    }
}

/** SK の保存方法(申告用。アプリは保存先を検証できない)。 */
enum class KitSaveMethod { PRINTED, FILE, PASSWORD_MANAGER, OTHER }

/**
 * 保存確認で再入力してもらう範囲(人間の決定 2026-12-05)。
 * - 印刷・ファイル・パスワード管理は写し間違いが起きにくいので、キットが手元にあることだけを確かめる([Groups])
 * - 書き写し([KitSaveMethod.OTHER])は写し間違いを見つけるため、全文を確かめる([Full])
 */
sealed interface KitCheck {
    /** SK と RC の全文。 */
    data object Full : KitCheck

    /**
     * SK と RC から 5 文字の区切りを 1 つずつ(番号は 1 始まり。1〜[KitSaveFlow.CHECK_GROUPS])。
     * チェック記号を含む最後の短い区切りは選ばない。全文を入れても確認できる。
     */
    data class Groups(val secretKeyGroup: Int, val recoveryCodeGroup: Int) : KitCheck
}

/**
 * 保存確認の状態(FR-009)。[canProceed] が true になるのは [Confirmed] だけ。
 * すべての状態が [unrecoverableIfBothLost] を持つ(両方なくすと復旧できない旨の表示を、どの段階でも出せる)。
 */
sealed interface KitSaveState {
    val kit: RecoveryKit
    val canProceed: Boolean get() = false
    val unrecoverableIfBothLost: Boolean get() = kit.unrecoverableIfBothLost

    /** キットを表示中。まだ保存していない。 */
    data class Presented(override val kit: RecoveryKit) : KitSaveState

    /**
     * 保存したと申告済み。SK と RC の再入力による確認待ち。再入力の範囲は [check]。
     * [mismatch] は直前の再入力のどちらかが違った印(どちらかは各フラグ)。
     */
    data class SavedClaimed(
        override val kit: RecoveryKit,
        val method: KitSaveMethod,
        val check: KitCheck = KitCheck.Full,
        val secretKeyMismatch: Boolean = false,
        val recoveryCodeMismatch: Boolean = false,
    ) : KitSaveState {
        val mismatch: Boolean get() = secretKeyMismatch || recoveryCodeMismatch
    }

    /** SK と RC の両方を再入力して一致した。次へ進める。 */
    data class Confirmed(override val kit: RecoveryKit, val method: KitSaveMethod, val check: KitCheck = KitCheck.Full) : KitSaveState {
        override val canProceed: Boolean get() = true
    }

    /** 次へ進んだ(終端)。 */
    data class Completed(override val kit: RecoveryKit) : KitSaveState
}

/**
 * リカバリーキットの保存確認の状態機械。
 *
 * ```
 * Presented --markSaved--> SavedClaimed --confirm(SK と RC が一致)--> Confirmed --proceed--> Completed
 *     ^                        |  ^  (不一致なら SavedClaimed のまま mismatch=true)
 *     +------- back -----------+  +------- back(確認を取り消す) ------ Confirmed
 * restart(): Completed 以外の任意の状態 → Presented
 * ```
 * 不正な順序のイベントは何もしない(状態を壊さない)。[proceed] は Confirmed でだけ true を返す。
 */
class KitSaveFlow internal constructor(kit: RecoveryKit, private val random: RandomSource) {
    /** Swift からはこちら(乱数の型を Swift に見せない。テストは internal の方で乱数を固定する)。 */
    constructor(kit: RecoveryKit) : this(kit, NonCryptoRandomSource)

    companion object {
        /** 選べる区切りの数(27 文字 = 5 文字 × 5 + 2 文字。最後の 2 文字の区切りは選ばない)。 */
        const val CHECK_GROUPS = 5
    }

    var state: KitSaveState = KitSaveState.Presented(kit)
        private set

    fun markSaved(method: KitSaveMethod) {
        val s = state
        if (s is KitSaveState.Presented) state = KitSaveState.SavedClaimed(s.kit, method, checkFor(method))
    }

    /**
     * ユーザーが再入力した SK と RC の**両方**が一致したときだけ確認済みになる(表記ゆれ・ハイフン・大文字小文字は吸収)。
     * 片方だけの確認にしない: RC の写し間違いは復旧の失敗(FR-009)に直結する。
     * [KitCheck.Groups] では指定した区切りか全文のどちらかが合えばよい。[KitCheck.Full] では全文だけ。
     */
    fun confirm(enteredSecretKey: String, enteredRecoveryCode: String) {
        val s = state as? KitSaveState.SavedClaimed ?: return
        val skOk = matchesFull(SecretKeyCodec.decode(s.kit.secretKeyDisplay), SecretKeyCodec.decode(enteredSecretKey)) ||
            (s.check is KitCheck.Groups && groupMatches(s.kit.secretKeyDisplay, s.check.secretKeyGroup, enteredSecretKey))
        val rcOk = matchesFull(RecoveryCodeCodec.decode(s.kit.recoveryCodeDisplay), RecoveryCodeCodec.decode(enteredRecoveryCode)) ||
            (s.check is KitCheck.Groups && groupMatches(s.kit.recoveryCodeDisplay, s.check.recoveryCodeGroup, enteredRecoveryCode))
        state = if (skOk && rcOk) KitSaveState.Confirmed(s.kit, s.method, s.check) else s.copy(secretKeyMismatch = !skOk, recoveryCodeMismatch = !rcOk)
    }

    private fun checkFor(method: KitSaveMethod): KitCheck = when (method) {
        KitSaveMethod.OTHER -> KitCheck.Full
        KitSaveMethod.PRINTED, KitSaveMethod.FILE, KitSaveMethod.PASSWORD_MANAGER -> KitCheck.Groups(pickGroup(), pickGroup())
    }

    /** 1〜[CHECK_GROUPS] の一様な番号(非暗号の乱数で足りる: 区切りを推測されても、キットが無ければ答えられない)。 */
    private fun pickGroup(): Int = ((random.nextLong() ushr 1) % CHECK_GROUPS).toInt() + 1

    /** 表示形式(`XXXXX-XXXXX-...`)の [group] 番目の区切りと、入力が一致するか(Crockford の読み替え: I / L は 1、O は 0)。 */
    private fun groupMatches(display: String, group: Int, entered: String): Boolean {
        val expected = display.split('-').getOrNull(group - 1) ?: return false
        val got = entered.filter { it != '-' && !it.isWhitespace() }.uppercase().map {
            when (it) {
                'I', 'L' -> '1'
                'O' -> '0'
                else -> it
            }
        }.joinToString("")
        return expected.length == 5 && got == expected
    }

    /** 比較したら、復号した SK / RC のバイト列をゼロ化する(一致・不一致・例外のどれでも)。 */
    private fun matchesFull(expected: ByteArray?, got: ByteArray?): Boolean = try {
        expected != null && got != null && expected.contentEquals(got)
    } finally {
        expected?.let { Wipe.wipe(it) }
        got?.let { Wipe.wipe(it) }
    }

    fun back() {
        state = when (val s = state) {
            is KitSaveState.SavedClaimed -> KitSaveState.Presented(s.kit)
            is KitSaveState.Confirmed -> KitSaveState.SavedClaimed(s.kit, s.method, s.check)
            else -> s
        }
    }

    fun restart() {
        val s = state
        if (s !is KitSaveState.Completed) state = KitSaveState.Presented(s.kit)
    }

    /** 保存確認の後でだけ true。確認前は状態を変えず false。 */
    fun proceed(): Boolean {
        val s = state as? KitSaveState.Confirmed ?: return false
        state = KitSaveState.Completed(s.kit)
        return true
    }
}
