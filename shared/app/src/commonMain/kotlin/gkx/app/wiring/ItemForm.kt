package gkx.app.wiring

import gkx.app.importer.ImportPlan
import gkx.domain.CardExpiry
import gkx.domain.CardNumber
import gkx.domain.CreditCardItem
import gkx.domain.DisplayField
import gkx.domain.ItemContent
import gkx.domain.ItemDisplay
import gkx.domain.ItemSchema
import gkx.domain.TagPath
import gkx.domain.withTags
import gkx.domain.LoginItem
import gkx.domain.PasskeyItem
import gkx.domain.SecureNoteItem
import gkx.domain.TotpUri

/** [ItemForm] の種類(`ItemContent` の [LoginItem] / [SecureNoteItem])。 */
enum class ItemFormKind {
    LOGIN,
    SECURE_NOTE,
    CREDIT_CARD,

    /**
     * パスキー(読み取り専用)。この形は名前・サイト([ItemForm.url] に RP ID)・ユーザー名だけを持ち、秘密鍵などは持たない(ADR-019 (h))。
     * そのため、この形からは保存できない([ItemForm.validate] が違反を返す)。
     */
    PASSKEY,
}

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

/** ある時点のワンタイムコード。[secondsRemaining] 秒後に切り替わる(1〜[periodSeconds])。`toString` はコードを出さない。 */
class TotpCode(val code: String, val secondsRemaining: Int, val periodSeconds: Int) {
    override fun toString(): String = "TotpCode(<redacted>)"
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
class ItemForm private constructor(
    val kind: ItemFormKind,
    val name: String,
    val username: String,
    val password: String,
    val url: String,
    val notes: String,
    val body: String,
    /** ログインのワンタイムコードの設定(`otpauth://totp/...`)。空文字は「無し」。 */
    val totp: String,
    /** カード番号。保存値は数字だけ(空白・ハイフン区切りの入力は [toContent] でそろえる)。 */
    val cardNumber: String,
    /** カードの有効期限(`YYYY-MM`)。空文字は「無し」。 */
    val cardExpiry: String,
    val cardHolder: String,
    /** カードのセキュリティコード。空文字は「無し」。 */
    val cardCode: String,
    /** 階層タグ(FR-026。例 `銀行/メイン`)。保存のとき `TagPath` の正規形・重複なし・昇順にそろう。 */
    val tags: List<String>,
    /**
     * タグを指定していない形(タグの引数が無い初期化子で作った)。この形での更新は、保存済みのタグを変えない
     * (タグを運ばない画面から編集しても消えない)。新規作成ではタグなし。
     */
    internal val tagsUnspecified: Boolean,
) {
    /** すべての項目とタグを持つ形。 */
    constructor(
        kind: ItemFormKind, name: String, username: String, password: String, url: String, notes: String, body: String, totp: String,
        cardNumber: String, cardExpiry: String, cardHolder: String, cardCode: String, tags: List<String>,
    ) : this(kind, name, username, password, url, notes, body, totp, cardNumber, cardExpiry, cardHolder, cardCode, tags, false)

    /** タグを指定しない形(更新では保存済みのタグを保つ)。 */
    constructor(
        kind: ItemFormKind, name: String, username: String, password: String, url: String, notes: String, body: String, totp: String,
        cardNumber: String, cardExpiry: String, cardHolder: String, cardCode: String,
    ) : this(kind, name, username, password, url, notes, body, totp, cardNumber, cardExpiry, cardHolder, cardCode, emptyList(), true)

    /** タグだけを替えた写し(タグを指定した形になる)。 */
    fun withTags(tags: List<String>): ItemForm =
        ItemForm(kind, name, username, password, url, notes, body, totp, cardNumber, cardExpiry, cardHolder, cardCode, tags, false)

    /** 入力されたタグのうち、保存できないもの(長すぎる・制御文字)。空なら問題なし。空白だけ・`/` だけの入力は黙って捨てる。 */
    fun invalidTags(): List<String> = tags.filter { t -> TagPath.normalize(t)?.let { !TagPath.isStored(it) } ?: false }

    /** ワンタイムコードの設定を持たない形(Kotlin/Native は既定引数を Swift に出さないので別に置く)。 */
    constructor(kind: ItemFormKind, name: String, username: String, password: String, url: String, notes: String, body: String) :
        this(kind, name, username, password, url, notes, body, "")

    /** カードの項目を持たない形(ログイン・セキュアメモ)。 */
    constructor(kind: ItemFormKind, name: String, username: String, password: String, url: String, notes: String, body: String, totp: String) :
        this(kind, name, username, password, url, notes, body, totp, "", "", "", "")

    /** `ItemContent` へ写す(検証はしない)。 */
    internal fun toContent(): ItemContent = untagged().withTags(tags)

    private fun untagged(): ItemContent = when (kind) {
        // ワンタイムコードの設定は URI にそろえる(秘密のキーだけの入力も受ける)。読めない入力はそのまま渡し、検証で違反にする
        ItemFormKind.LOGIN -> LoginItem(
            name, username, password, url.ifEmpty { null }, notes.ifEmpty { null },
            totp.ifBlank { null }?.let { TotpUri.normalize(it) ?: it },
        )
        ItemFormKind.SECURE_NOTE -> SecureNoteItem(name, body)
        ItemFormKind.PASSKEY -> throw IllegalArgumentException(PASSKEY_READ_ONLY) // 秘密鍵を持たないので作れない(validate が先に止める)
        // 区切りを除けない入力(数字以外が混じる・桁数が範囲外)はそのまま渡し、検証で違反にする
        ItemFormKind.CREDIT_CARD -> CreditCardItem(
            name, CardNumber.normalize(cardNumber) ?: cardNumber, cardExpiry.ifBlank { null }?.let { CardExpiry.normalize(it) ?: it },
            cardHolder.ifEmpty { null },
            cardCode.ifEmpty { null }, notes.ifEmpty { null },
        )
    }

    /** カード番号が Luhn の検査に合わない(入力の誤りの疑い)。警告に使い、保存は拒まない。カード以外・番号の形が違うときは false。 */
    val cardNumberLooksMistyped: Boolean
        get() = kind == ItemFormKind.CREDIT_CARD && (CardNumber.normalize(cardNumber)?.let { !CardNumber.passesLuhn(it) } ?: false)

    /**
     * [unixSeconds] の時点のワンタイムコード。設定が無い・読めない・ログインでないときは null。時刻は呼び出し側が渡す。
     */
    fun totpCode(unixSeconds: Long): TotpCode? {
        if (kind != ItemFormKind.LOGIN || totp.isBlank() || unixSeconds < 0) return null
        val config = TotpUri.normalize(totp)?.let(TotpUri::parse) ?: return null
        return TotpCode(config.code(unixSeconds), config.secondsRemaining(unixSeconds), config.periodSeconds)
    }

    /** `ItemSchema.validate` の結果(空なら有効)。 */
    fun validate(): List<String> = if (kind == ItemFormKind.PASSKEY) listOf(PASSKEY_READ_ONLY) else ItemSchema.validate(toContent())

    /** [validate] を項目ごとに分けたもの。 */
    fun issues(): List<ItemFormIssue> = validate().map(::issueOf)

    val isValid: Boolean get() = validate().isEmpty()

    /** 表示用の項目(`ItemDisplay.fields`。先頭は `name`)。[revealSecrets] が false なら秘密は固定長の伏せ字。 */
    fun displayFields(revealSecrets: Boolean): List<ItemFormField> =
        if (kind == ItemFormKind.PASSKEY) {
            listOf(ItemFormField("name", name, false), ItemFormField("site", url, false), ItemFormField("username", username, false))
        } else ItemDisplay.fields(toContent(), revealSecrets).map { f: DisplayField -> ItemFormField(f.label, f.text, f.isSecret) }

    override fun equals(other: Any?): Boolean =
        other is ItemForm && kind == other.kind && name == other.name && username == other.username && password == other.password &&
            url == other.url && notes == other.notes && body == other.body && totp == other.totp &&
            cardNumber == other.cardNumber && cardExpiry == other.cardExpiry && cardHolder == other.cardHolder && cardCode == other.cardCode &&
            tags == other.tags

    override fun hashCode(): Int =
        listOf(kind, name, username, password, url, notes, body, totp, cardNumber, cardExpiry, cardHolder, cardCode, tags).hashCode()

    override fun toString(): String = "ItemForm($kind, <redacted>)"

    companion object {
        /** 上限(`ItemSchema` の値。画面の入力欄の上限表示などに使う)。 */
        const val MAX_NAME: Int = ItemSchema.MAX_NAME
        const val MAX_FIELD: Int = ItemSchema.MAX_FIELD
        const val MAX_TEXT: Int = ItemSchema.MAX_TEXT

        /** パスキーの形から保存しようとしたときの違反(項目名 `kind`)。 */
        const val PASSKEY_READ_ONLY: String = "kind がパスキー(この画面からは保存できない)"

        /** 伏せ字(`ItemDisplay.MASK`)。 */
        const val MASK: String = ItemDisplay.MASK

        fun login(name: String, username: String, password: String, url: String, notes: String): ItemForm =
            login(name, username, password, url, notes, "")

        fun login(name: String, username: String, password: String, url: String, notes: String, totp: String): ItemForm =
            ItemForm(ItemFormKind.LOGIN, name, username, password, url, notes, "", totp)

        fun secureNote(name: String, body: String): ItemForm = ItemForm(ItemFormKind.SECURE_NOTE, name, "", "", "", "", body)

        fun creditCard(name: String, number: String, expiry: String, holder: String, code: String, notes: String): ItemForm =
            ItemForm(ItemFormKind.CREDIT_CARD, name, "", "", "", notes, "", "", number, expiry, holder, code)

        /** 取り込みの計画が取り込むアイテム(計画の順)。確認画面で中身を見せるときに使う。 */
        fun ofPlan(plan: ImportPlan): List<ItemForm> = plan.items.map { of(it.content) }

        internal fun of(content: ItemContent): ItemForm = untaggedOf(content).withTags(content.tags)

        private fun untaggedOf(content: ItemContent): ItemForm = when (content) {
            is LoginItem -> login(content.name, content.username, content.password, content.url ?: "", content.notes ?: "", content.totp ?: "")
            is SecureNoteItem -> secureNote(content.name, content.body)
            is PasskeyItem -> ItemForm(ItemFormKind.PASSKEY, content.name, content.username, "", content.relyingParty, "", "")
            is CreditCardItem -> creditCard(content.name, content.number, content.expiry ?: "", content.holder ?: "", content.code ?: "", content.notes ?: "")
        }

        /** `ItemSchema.validate` の文字列は「項目名 + 半角空白 + 説明」の形(`gkx.domain.ItemSchema`)。 */
        private fun issueOf(message: String): ItemFormIssue {
            val sp = message.indexOf(' ')
            return if (sp <= 0) ItemFormIssue("", message, message) else ItemFormIssue(message.substring(0, sp), message.substring(sp + 1), message)
        }
    }
}
