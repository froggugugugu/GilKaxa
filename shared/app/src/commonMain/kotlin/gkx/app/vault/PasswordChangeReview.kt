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
