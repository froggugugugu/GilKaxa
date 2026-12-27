package gkx.app.vault

import gkx.domain.LoginItem

/** パスワード変更を促す一覧の 1 件。パスワード自体は含めない。 */
class ReviewLogin(val itemId: String, val name: String, val username: String, val url: String?)

/**
 * 「パスワード変更を促す一覧」(FR-011)。端末が紛失・無効化されたメンバー本人の端末で、**自分の個人保管庫**のログイン項目を出す
 * (M1 の対象は個人保管庫のログインのみ)。復号は本人のセッションでしかできないため、管理者の端末では作れない
 * (管理者側の案内は admin 側の `DeviceAdmin.revoke` が返す)。
 */
object PasswordChangeReview {
    /** 画面の名前。管理者の案内(admin 側の `RevocationNotices.passwordChangePrompt`)もこの名前で指す(wiring のテストで照合する)。 */
    const val TITLE: String = "パスワード変更を促す一覧"

    fun forPersonalVault(repo: ItemRepository): List<ReviewLogin> =
        repo.list(repo.personalVaultId()).mapNotNull { v ->
            (v.content as? LoginItem)?.let { ReviewLogin(v.itemId, it.name, it.username, it.url) }
        }.sortedBy { it.name }
}

/**
 * 共有の保管庫の「パスワード変更を促す一覧」の 1 件(FR-022 の 3 つ目)。パスワードもパスキーの秘密鍵も含めない。
 * [site] はログインの URL(無ければ null)か、パスキーのサイトの識別子。パスキーは変更できないので、画面は
 * 「サイトで登録し直してください」と案内する([isPasskey])。
 */
class VaultReviewItem(val vaultId: String, val itemId: String, val isPasskey: Boolean, val name: String, val username: String, val site: String?)

/**
 * 共有の保管庫 1 つぶんの「パスワード変更を促す一覧」(FR-022 の 3 つ目。ADR-020 判断 5)。外れた人は、外れる前の内容を
 * 控えているかもしれないので、そのとき保管庫にあったログインとパスキーを出す。[items] は名前の順。
 *
 * - [rotationPending]: メンバーが外れたが、まだ鍵を作り直していない(持ち主の端末が次の同期で作り直す)。このあいだは、
 *   いま保管庫にあるログインとパスキーをすべて出す
 * - [canEdit]: 自分がこの保管庫を書けるか(見るだけの人には「編集できる人に頼んでください」と案内する)
 * - [items] が空なら、変更が済んでいる
 */
class VaultPasswordReview(val vaultId: String, val vaultName: String?, val rotationPending: Boolean, val canEdit: Boolean, val items: List<VaultReviewItem>)
