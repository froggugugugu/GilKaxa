package gkx.app.onboarding

import gkx.crypto.SecretKeyCodec

/** 接続情報 QR(`gkx://connect?...`)の中身。新端末登録・パスワード再設定の入口(A.4)。 */
data class KitConnectInfo(val serverUrl: String, val fingerprint: String, val serverId: String, val memberId: String)

/**
 * リカバリーキットの内容(A.4 手順 6 / FR-009): サーバー URL、SPKI 指紋、アカウント ID、SK の表示形式。
 * SK は表示形式(`SecretKeyCodec`)の文字列としてここにだけ持ち、サーバーへは送らない。
 * [unrecoverableIfBothLost] は常に true: 「SK とマスターパスワードの両方をなくすと復旧できない」旨を UI に必ず出すための印。
 */
class RecoveryKit(
    val serverUrl: String,
    val spkiFingerprint: String,
    val serverId: String,
    val accountId: String,
    val secretKeyDisplay: String,
) {
    val unrecoverableIfBothLost: Boolean = true

    /** 接続 QR の文字列。SK は含めない(QR は撮影・共有されうる。SK は別の欄に印字する)。 */
    fun connectQrPayload(): String =
        "gkx://connect?v=1&u=${Percent.encode(serverUrl)}&fp=${Percent.encode(spkiFingerprint)}&sid=${Percent.encode(serverId)}&m=${Percent.encode(accountId)}"

    /** 印刷・保存用の文面。 */
    fun printableText(): String = buildString {
        appendLine("GilKaxa リカバリーキット")
        appendLine("サーバー: $serverUrl")
        appendLine("証明書の指紋(SPKI SHA-256): $spkiFingerprint")
        appendLine("アカウント ID: $accountId")
        appendLine("シークレットキー: $secretKeyDisplay")
        appendLine("※ シークレットキーとマスターパスワードの両方をなくすと、データは復旧できません。")
    }

    override fun toString(): String = "RecoveryKit(serverUrl=$serverUrl, accountId=$accountId, secretKey=<redacted>)"

    companion object {
        /** `gkx://connect?...` を解析する。不正(版・URL・指紋・ID)は null。 */
        fun parseConnectQr(text: String): KitConnectInfo? {
            val t = text.trim()
            val prefix = "gkx://connect?"
            if (!t.startsWith(prefix)) return null
            val p = parseQuery(t.substring(prefix.length)) ?: return null
            if (p["v"] != "1") return null
            val url = p["u"]?.takeIf { isHttpsUrl(it) } ?: return null
            val fp = p["fp"]?.takeIf { isFingerprint(it) } ?: return null
            val sid = p["sid"]?.takeIf { it.isNotEmpty() } ?: return null
            val m = p["m"]?.takeIf { it.length == 36 } ?: return null
            return KitConnectInfo(url, fp, sid, m)
        }
    }
}

/** SK の保存方法(申告用。アプリは保存先を検証できない)。 */
enum class KitSaveMethod { PRINTED, FILE, PASSWORD_MANAGER, OTHER }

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

    /** 保存したと申告済み。SK の再入力による確認待ち。[mismatch] は直前の再入力が違った印。 */
    data class SavedClaimed(override val kit: RecoveryKit, val method: KitSaveMethod, val mismatch: Boolean = false) : KitSaveState

    /** SK を再入力して一致した。次へ進める。 */
    data class Confirmed(override val kit: RecoveryKit, val method: KitSaveMethod) : KitSaveState {
        override val canProceed: Boolean get() = true
    }

    /** 次へ進んだ(終端)。 */
    data class Completed(override val kit: RecoveryKit) : KitSaveState
}

/**
 * リカバリーキットの保存確認の状態機械。
 *
 * ```
 * Presented --markSaved--> SavedClaimed --confirm(SK 一致)--> Confirmed --proceed--> Completed
 *     ^                        |  ^  (不一致なら SavedClaimed のまま mismatch=true)
 *     +------- back -----------+  +------- back(確認を取り消す) ------ Confirmed
 * restart(): Completed 以外の任意の状態 → Presented
 * ```
 * 不正な順序のイベントは何もしない(状態を壊さない)。[proceed] は Confirmed でだけ true を返す。
 */
class KitSaveFlow(kit: RecoveryKit) {
    var state: KitSaveState = KitSaveState.Presented(kit)
        private set

    fun markSaved(method: KitSaveMethod) {
        val s = state
        if (s is KitSaveState.Presented) state = KitSaveState.SavedClaimed(s.kit, method)
    }

    /** [entered] はユーザーが再入力した SK(表記ゆれ・ハイフン・大文字小文字は [SecretKeyCodec.decode] が吸収)。 */
    fun confirm(entered: String) {
        val s = state as? KitSaveState.SavedClaimed ?: return
        val expected = SecretKeyCodec.decode(s.kit.secretKeyDisplay)
        val got = SecretKeyCodec.decode(entered)
        state = if (expected != null && got != null && expected.contentEquals(got)) {
            KitSaveState.Confirmed(s.kit, s.method)
        } else {
            s.copy(mismatch = true)
        }
    }

    fun back() {
        state = when (val s = state) {
            is KitSaveState.SavedClaimed -> KitSaveState.Presented(s.kit)
            is KitSaveState.Confirmed -> KitSaveState.SavedClaimed(s.kit, s.method)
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
