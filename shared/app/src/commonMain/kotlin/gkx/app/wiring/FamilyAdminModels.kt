package gkx.app.wiring

import gkx.app.admin.AdminMember

/** 家族の削除ができない理由。 */
enum class FamilyRemovalBlock {
    /** 管理者は削除できない。 */
    ADMIN,

    /** すでに家族から削除されている。 */
    ALREADY_REMOVED,
}

/**
 * 家族の削除の確認に出す内容(管理者の画面。FR-022 / FR-023)。削除は**取り消せない**。
 *
 * - [canRemove] が false なら削除のボタンを出さない([blocked] が理由)
 * - [activeDeviceCount]: 使えなくなる端末の数
 * - [knownSharedVaultCount] / [knownOwnedVaultCount]: **この端末(管理者)が入っている**共有の保管庫のうち、その人が入っている数と、
 *   その人が持ち主の数。管理者には、自分が入っていない保管庫の中身もメンバーも見えないので、全体の数ではない(画面は
 *   「少なくとも」として出すか、数を出さずに「入っていた共有の保管庫から外れます」と書く)。持ち主が居なくなった保管庫は、
 *   削除の後に [UnlockedVault.ownerlessVaults] で分かる
 */
class FamilyRemovalPreview(
    val memberId: String,
    val displayName: String,
    val canRemove: Boolean,
    val blocked: FamilyRemovalBlock?,
    val activeDeviceCount: Int,
    val knownSharedVaultCount: Int,
    val knownOwnedVaultCount: Int,
)

/** 持ち主に指名できる人([OwnerlessVaultView.candidates])。 */
class VaultOwnerCandidate(val memberId: String, val displayName: String, val isSelf: Boolean)

/**
 * 持ち主の居ない共有の保管庫(持ち主が家族から削除された)。管理者が [UnlockedVault.appointVaultOwner] で持ち主を指名するまで、
 * メンバーの追加・鍵の作り直しができない。[name] は保管庫の名前(管理者が入っていない保管庫は開けないので null。そのときは
 * メンバーの名前で見分けてもらう)。[candidates] は指名できる人(その保管庫のメンバーで、家族として有効な人。名前の順)。
 * 空なら指名できる人が居ない。
 */
class OwnerlessVaultView(val vaultId: String, val name: String?, val candidates: List<VaultOwnerCandidate>)

/**
 * 家族の削除の結果。[member] は削除された人(状態は無効)。[ownerlessVaults] は、いま持ち主の居ない保管庫(続けて指名を促す。
 * 読めなかったときは空で、[ownerlessUnknown] が true。画面は後で [UnlockedVault.ownerlessVaults] を読み直す)。
 */
class FamilyRemovalDone(val member: AdminMember, val ownerlessVaults: List<OwnerlessVaultView>, val ownerlessUnknown: Boolean)

/**
 * 家族のだれかの、進行中の家族リカバリー(同期の応答の `recovery_pending`)。画面は「(名前)の復旧が進んでいます」を出し、
 * 心当たりを本人に確かめてもらう。
 *
 * - [memberDisplayName]: 名簿の表示名(名簿に居なければ null)
 * - [requestedAt] / [availableAt]: 始まった時刻と、待機(48 時間)が明ける時刻(Unix 秒。サーバーの時計)
 * - [secondsUntilAvailable]: 待機が明けるまでの残り秒数。同期の応答にはサーバーの今の時刻が無いので、**端末の時計**で数えた目安
 *   (0 以上・待機の長さ以下に抑える)。0 は「待機が明けている(新しい端末が保管庫を開ける)」。秒まで正しい値が要る画面
 *   (本人・承認者・管理者)は `AppRuntime.familyRecoveryStatus` を使う
 */
class FamilyRecoveryInProgress(
    val memberId: String,
    val memberDisplayName: String?,
    val isSelf: Boolean,
    val requestedAt: Long,
    val availableAt: Long,
    val secondsUntilAvailable: Long,
)
