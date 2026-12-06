package gkx.app.wiring

import gkx.domain.DisplayField
import gkx.domain.ItemContent
import gkx.domain.ItemDisplay
import gkx.domain.ItemSchema
import gkx.domain.LoginItem
import gkx.domain.SecureNoteItem

/** [ItemForm] の種類(`ItemContent` の [LoginItem] / [SecureNoteItem])。 */
enum class ItemFormKind { LOGIN, SECURE_NOTE }

/**
 * 検証の違反 1 件。[field] は項目名(`name` / `username` / `password` / `url` / `notes` / `body`)、
 * [detail] は項目名を除いた説明(例: `が空`、`が長すぎる(最大 4096)`)。[message] は `ItemSchema.validate` の文字列そのもの。
 * 画面は項目名を自分の言葉に置き換え、[detail] をつなげて出す(規則は Kotlin だけが持つ)。
 */
class ItemFormIssue(val field: String, val detail: String, val message: String) {
    override fun equals(other: Any?): Boolean = other is ItemFormIssue && other.message == message
    override fun hashCode(): Int = message.hashCode()
    override fun toString(): String = "ItemFormIssue($message)"
}

/** 表示用の 1 項目(`ItemDisplay.fields` の写し)。[text] は表示値(秘密は伏せ字)。コピーには [ItemForm] の保存値を使う。 */
class ItemFormField(val field: String, val text: String, val isSecret: Boolean) {
    override fun toString(): String = "ItemFormField($field, secret=$isSecret)"
}

/**
 * アイテムの平坦な形(Swift 向け)。低層の `ItemContent`(`LoginItem` / `SecureNoteItem`)は XCFramework に出さない(ARCH §3)ので、
 * 画面とのやり取りはこの型で行う。値は保存値そのもの(伏せ字などの表示用の加工は [displayFields] が別の値として作る)。
 *
 * 種類に無い項目は使わない(ログインの [body]、セキュアメモの [username] など)。任意の項目([url] / [notes] / [totp])の空文字は「無し」と同じで、
 * `ItemContent` へは null として写す(往復すると `url = ""` と `url = null` の区別は消える)。
 * `toString` は中身を出さない(ログ混入の防止。ARCH §12.2)。
 */
class ItemForm(
    val kind: ItemFormKind,
    val name: String,
    val username: String,
    val password: String,
    val url: String,
    val notes: String,
    val body: String,
    /** ログインのワンタイムコードの設定(`otpauth://totp/...`)。空文字は「無し」。 */
    val totp: String,
) {
    /** ワンタイムコードの設定を持たない形(Kotlin/Native は既定引数を Swift に出さないので別に置く)。 */
    constructor(kind: ItemFormKind, name: String, username: String, password: String, url: String, notes: String, body: String) :
        this(kind, name, username, password, url, notes, body, "")

    /** `ItemContent` へ写す(検証はしない)。 */
    internal fun toContent(): ItemContent = when (kind) {
        ItemFormKind.LOGIN -> LoginItem(name, username, password, url.ifEmpty { null }, notes.ifEmpty { null }, totp.ifEmpty { null })
        ItemFormKind.SECURE_NOTE -> SecureNoteItem(name, body)
    }

    /** `ItemSchema.validate` の結果(空なら有効)。 */
    fun validate(): List<String> = ItemSchema.validate(toContent())

    /** [validate] を項目ごとに分けたもの。 */
    fun issues(): List<ItemFormIssue> = validate().map(::issueOf)

    val isValid: Boolean get() = validate().isEmpty()

    /** 表示用の項目(`ItemDisplay.fields`。先頭は `name`)。[revealSecrets] が false なら秘密は固定長の伏せ字。 */
    fun displayFields(revealSecrets: Boolean): List<ItemFormField> =
        ItemDisplay.fields(toContent(), revealSecrets).map { f: DisplayField -> ItemFormField(f.label, f.text, f.isSecret) }

    override fun equals(other: Any?): Boolean =
        other is ItemForm && kind == other.kind && name == other.name && username == other.username && password == other.password &&
            url == other.url && notes == other.notes && body == other.body && totp == other.totp

    override fun hashCode(): Int = listOf(kind, name, username, password, url, notes, body, totp).hashCode()

    override fun toString(): String = "ItemForm($kind, <redacted>)"

    companion object {
        /** 上限(`ItemSchema` の値。画面の入力欄の上限表示などに使う)。 */
        const val MAX_NAME: Int = ItemSchema.MAX_NAME
        const val MAX_FIELD: Int = ItemSchema.MAX_FIELD
        const val MAX_TEXT: Int = ItemSchema.MAX_TEXT

        /** 伏せ字(`ItemDisplay.MASK`)。 */
        const val MASK: String = ItemDisplay.MASK

        fun login(name: String, username: String, password: String, url: String, notes: String): ItemForm =
            login(name, username, password, url, notes, "")

        fun login(name: String, username: String, password: String, url: String, notes: String, totp: String): ItemForm =
            ItemForm(ItemFormKind.LOGIN, name, username, password, url, notes, "", totp)

        fun secureNote(name: String, body: String): ItemForm = ItemForm(ItemFormKind.SECURE_NOTE, name, "", "", "", "", body)

        internal fun of(content: ItemContent): ItemForm = when (content) {
            is LoginItem -> login(content.name, content.username, content.password, content.url ?: "", content.notes ?: "", content.totp ?: "")
            is SecureNoteItem -> secureNote(content.name, content.body)
        }

        /** `ItemSchema.validate` の文字列は「項目名 + 半角空白 + 説明」の形(`gkx.domain.ItemSchema`)。 */
        private fun issueOf(message: String): ItemFormIssue {
            val sp = message.indexOf(' ')
            return if (sp <= 0) ItemFormIssue("", message, message) else ItemFormIssue(message.substring(0, sp), message.substring(sp + 1), message)
        }
    }
}
