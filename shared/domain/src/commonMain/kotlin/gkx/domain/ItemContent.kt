package gkx.domain

/** アイテムの種類(平文 JSON の `type`)。 */
enum class ItemType(val wire: String) {
    LOGIN("login"),
    SECURE_NOTE("secure_note"),
    CREDIT_CARD("credit_card"),
    PASSKEY("passkey"),
}

/**
 * アイテムの平文(暗号化の入力 / 復号の出力)。保存値そのもの。表示用の加工は [ItemDisplay] が別の値として作る(保存値は変えない)。
 * `toString` は中身を一切出さない(アイテム名も伏せる。ログ混入の防止。ARCH §12.2)。
 */
sealed interface ItemContent {
    val type: ItemType
    val name: String

    /**
     * 衝突の写しの印(FR-024。ADR-008): このアイテムが「別の端末の編集とぶつかった、手元の編集の写し」なら、元のアイテムの ID。
     * ふつうのアイテムは null。暗号文の中にだけ置く(サーバーには見えない)。利用者がどちらを残すか選ぶと、写しは消えるか、印が外れる。
     */
    val conflictOf: String?
}

/** 衝突の印だけを替えた写し(ほかの保存値は変えない)。 */
fun ItemContent.withConflictOf(itemId: String?): ItemContent = when (this) {
    is LoginItem -> copy(conflictOf = itemId)
    is SecureNoteItem -> copy(conflictOf = itemId)
    is CreditCardItem -> copy(conflictOf = itemId)
    is PasskeyItem -> PasskeyItem(name, relyingParty, username, displayName, userHandle, credentialId, privateKey, createdAt, itemId)
}

data class LoginItem(
    override val name: String,
    val username: String,
    val password: String,
    val url: String? = null,
    val notes: String? = null,
    /** ワンタイムコードの設定(`otpauth://totp/...` の URI。[TotpUri] で読む)。無ければ null。 */
    val totp: String? = null,
    override val conflictOf: String? = null,
) : ItemContent {
    override val type: ItemType get() = ItemType.LOGIN
    override fun toString(): String = "LoginItem(<redacted>)"
}

data class SecureNoteItem(
    override val name: String,
    val body: String,
    override val conflictOf: String? = null,
) : ItemContent {
    override val type: ItemType get() = ItemType.SECURE_NOTE
    override fun toString(): String = "SecureNoteItem(<redacted>)"
}

/**
 * クレジットカード。[number] は数字だけの保存値([CardNumber.normalize])。区切り・伏せ字は表示のたびに作る([CardNumber])。
 * [expiry] は `YYYY-MM`。
 */
data class CreditCardItem(
    override val name: String,
    val number: String,
    val expiry: String? = null,
    val holder: String? = null,
    /** セキュリティコード(数字 3〜4 桁)。 */
    val code: String? = null,
    val notes: String? = null,
    override val conflictOf: String? = null,
) : ItemContent {
    override val type: ItemType get() = ItemType.CREDIT_CARD
    override fun toString(): String = "CreditCardItem(<redacted>)"
}

/** 復号結果。失敗は例外にせず理由で返す(入れ替え・改ざんを呼び出し側が警告に使う)。 */
sealed interface ItemOpenResult {
    data class Opened(val content: ItemContent) : ItemOpenResult
    data class Failed(val reason: OpenFailure) : ItemOpenResult
}

enum class OpenFailure {
    /** AEAD の検証に失敗(鍵違い・AD 不一致 = 入れ替え・改ざん・不正なパディング)。 */
    AUTHENTICATION_FAILED,

    /** `schema_ver` がこのアプリの知らない版(アプリの更新が必要)。 */
    UNSUPPORTED_SCHEMA,

    /** 復号できたが本文がスキーマに合わない。 */
    INVALID_CONTENT,
}

/**
 * アイテム平文のスキーマ(`schema_ver` = [CURRENT])。
 *
 * ```
 * login:       {"type":"login","name":S,"username":S,"password":S,"url":S?,"notes":S?,"totp":S?}
 * secure_note: {"type":"secure_note","name":S,"body":S}
 * passkey:     {"type":"passkey","name":S,"rp_id":S,"username":S,"display_name":S?,"user_handle":B64,"credential_id":B64,
 *               "private_key":B64(PKCS#8 の DER。ADR-019),"created_at":N?}
 * credit_card: {"type":"credit_card","name":S,"number":S(数字のみ),"expiry":"YYYY-MM"?,"holder":S?,"code":S?,"notes":S?}
 * ```
 * どの種類にも任意の `"conflict_of":UUID`(衝突の写しの印。元のアイテムの ID。FR-024)が最後に付く。
 * 未知のキーは読み飛ばす(前方互換。再保存すると落ちる【仮定】)。直列化は決定論的(上記のキー順、null の任意項目は出さない)。
 */
object ItemSchema {
    const val CURRENT: Int = 1

    const val MAX_NAME = 256
    const val MAX_FIELD = 4096
    const val MAX_TEXT = 100_000

    private val SUPPORTED = setOf(CURRENT)
    private val CARD_CODE = Regex("""^[0-9]{3,4}$""")

    fun isSupported(schemaVer: Int): Boolean = schemaVer in SUPPORTED

    /** 違反の一覧(空なら有効)。 */
    fun validate(content: ItemContent): List<String> {
        val errors = mutableListOf<String>()
        fun limit(label: String, v: String?, max: Int) {
            if (v != null && v.length > max) errors += "$label が長すぎる(最大 $max)"
            // 孤立サロゲートは UTF-8 にできない(置換されて別の平文になる)ので保存させない
            if (v != null && !isWellFormedUtf16(v)) errors += "$label に不正な文字(孤立サロゲート)"
        }
        if (content.name.isBlank()) errors += "name が空"
        limit("name", content.name, MAX_NAME)
        if (content.conflictOf?.let { isCanonicalUuid(it) } == false) errors += "conflict_of が UUID でない"
        when (content) {
            is LoginItem -> {
                limit("username", content.username, MAX_FIELD)
                limit("password", content.password, MAX_FIELD)
                limit("url", content.url, MAX_FIELD)
                limit("notes", content.notes, MAX_TEXT)
                limit("totp", content.totp, MAX_FIELD)
                if (content.totp != null && TotpUri.parse(content.totp) == null) errors += "totp が読めない"
            }
            is SecureNoteItem -> limit("body", content.body, MAX_TEXT)
            is CreditCardItem -> {
                if (!CardNumber.isStored(content.number)) errors += "number が数字 ${CardNumber.MIN_DIGITS}〜${CardNumber.MAX_DIGITS} 桁でない"
                if (content.expiry != null && !CardExpiry.isStored(content.expiry)) errors += "expiry が年月(YYYY-MM)でない"
                limit("holder", content.holder, MAX_FIELD)
                if (content.code != null && !CARD_CODE.matches(content.code)) errors += "code が数字 3〜4 桁でない"
                limit("notes", content.notes, MAX_TEXT)
            }
            is PasskeyItem -> {
                if (content.relyingParty.isBlank()) errors += "rp_id が空"
                limit("rp_id", content.relyingParty, MAX_FIELD)
                limit("username", content.username, MAX_FIELD)
                limit("display_name", content.displayName, MAX_FIELD)
                if (content.userHandle.isEmpty() || content.userHandle.size > PasskeyItem.MAX_USER_HANDLE) errors += "user_handle が 1〜${PasskeyItem.MAX_USER_HANDLE} バイトでない"
                if (content.credentialId.isEmpty() || content.credentialId.size > PasskeyItem.MAX_CREDENTIAL_ID) errors += "credential_id が 1〜${PasskeyItem.MAX_CREDENTIAL_ID} バイトでない"
                if (!Pkcs8P256.looksValid(content.privateKey)) errors += "private_key が P-256 の鍵として読めない"
                if (content.createdAt != null && content.createdAt < 0) errors += "created_at が負"
            }
        }
        return errors
    }

    /** 検証して UTF-8 の JSON にする。無効な内容は [IllegalArgumentException]。 */
    fun encode(content: ItemContent): ByteArray {
        val errors = validate(content)
        require(errors.isEmpty()) { "アイテムが無効: ${errors.joinToString()}" }
        val fields = LinkedHashMap<String, JsonValue>()
        fields["type"] = JsonString(content.type.wire)
        fields["name"] = JsonString(content.name)
        when (content) {
            is LoginItem -> {
                fields["username"] = JsonString(content.username)
                fields["password"] = JsonString(content.password)
                content.url?.let { fields["url"] = JsonString(it) }
                content.notes?.let { fields["notes"] = JsonString(it) }
                content.totp?.let { fields["totp"] = JsonString(it) }
            }
            is SecureNoteItem -> fields["body"] = JsonString(content.body)
            is CreditCardItem -> {
                fields["number"] = JsonString(content.number)
                content.expiry?.let { fields["expiry"] = JsonString(it) }
                content.holder?.let { fields["holder"] = JsonString(it) }
                content.code?.let { fields["code"] = JsonString(it) }
                content.notes?.let { fields["notes"] = JsonString(it) }
            }
            is PasskeyItem -> {
                fields["rp_id"] = JsonString(content.relyingParty)
                fields["username"] = JsonString(content.username)
                content.displayName?.let { fields["display_name"] = JsonString(it) }
                fields["user_handle"] = JsonString(ItemBytes.encode(content.userHandle))
                fields["credential_id"] = JsonString(ItemBytes.encode(content.credentialId))
                fields["private_key"] = JsonString(ItemBytes.encode(content.privateKey))
                content.createdAt?.let { fields["created_at"] = JsonNumber(it.toString()) }
            }
        }
        content.conflictOf?.let { fields["conflict_of"] = JsonString(it) }
        return Json.stringify(JsonObject(fields)).encodeToByteArray()
    }

    /** UTF-8 の JSON をスキーマ検証して読む。失敗は null(理由は [decodeResult])。 */
    fun decode(bytes: ByteArray, schemaVer: Int): ItemContent? =
        (decodeResult(bytes, schemaVer) as? ItemOpenResult.Opened)?.content

    fun decodeResult(bytes: ByteArray, schemaVer: Int): ItemOpenResult {
        if (!isSupported(schemaVer)) return ItemOpenResult.Failed(OpenFailure.UNSUPPORTED_SCHEMA)
        val bad = ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT)
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return bad
        }
        val obj = try {
            Json.parse(text) as? JsonObject
        } catch (_: JsonException) {
            null
        } ?: return bad

        fun str(key: String): String? = (obj.fields[key] as? JsonString)?.value

        // 任意項目: 無し / null は「無し」、文字列以外は不正(第 2 要素 false)
        fun optStr(key: String): Pair<String?, Boolean> = when (val v = obj.fields[key]) {
            null, JsonNull -> null to true
            is JsonString -> v.value to true
            else -> null to false
        }

        val name = str("name") ?: return bad
        val (conflictOf, conflictOk) = optStr("conflict_of")
        if (!conflictOk) return bad
        val content: ItemContent = when (str("type")) {
            ItemType.LOGIN.wire -> {
                val (url, urlOk) = optStr("url")
                val (notes, notesOk) = optStr("notes")
                val (totp, totpOk) = optStr("totp")
                if (!urlOk || !notesOk || !totpOk) return bad
                LoginItem(
                    name = name,
                    username = str("username") ?: return bad,
                    password = str("password") ?: return bad,
                    url = url,
                    notes = notes,
                    totp = totp,
                    conflictOf = conflictOf,
                )
            }
            ItemType.SECURE_NOTE.wire -> SecureNoteItem(name = name, body = str("body") ?: return bad, conflictOf = conflictOf)
            ItemType.CREDIT_CARD.wire -> {
                val (expiry, expiryOk) = optStr("expiry")
                val (holder, holderOk) = optStr("holder")
                val (code, codeOk) = optStr("code")
                val (notes, notesOk) = optStr("notes")
                if (!expiryOk || !holderOk || !codeOk || !notesOk) return bad
                CreditCardItem(name = name, number = str("number") ?: return bad, expiry = expiry, holder = holder, code = code, notes = notes, conflictOf = conflictOf)
            }
            ItemType.PASSKEY.wire -> {
                val (displayName, displayOk) = optStr("display_name")
                val createdAt = when (val v = obj.fields["created_at"]) {
                    null, JsonNull -> null
                    is JsonNumber -> v.raw.toLongOrNull() ?: return bad
                    else -> return bad
                }
                if (!displayOk) return bad
                PasskeyItem(
                    name = name,
                    relyingParty = str("rp_id") ?: return bad,
                    username = str("username") ?: return bad,
                    displayName = displayName,
                    userHandle = ItemBytes.decode(str("user_handle") ?: return bad) ?: return bad,
                    credentialId = ItemBytes.decode(str("credential_id") ?: return bad) ?: return bad,
                    privateKey = ItemBytes.decode(str("private_key") ?: return bad) ?: return bad,
                    createdAt = createdAt,
                    conflictOf = conflictOf,
                )
            }
            else -> return bad
        }
        return if (validate(content).isEmpty()) ItemOpenResult.Opened(content) else bad
    }
}

/** 表示用の 1 項目。[text] は表示値(秘密は伏せ字)。保存値とは別のオブジェクト。 */
data class DisplayField(val label: String, val text: String, val isSecret: Boolean)

/**
 * 保存値 → 表示値の整形(純粋関数)。入力の [ItemContent] は変更しない。
 * 伏せ字は長さを漏らさない固定長(肩越しの盗み見対策)。
 */
object ItemDisplay {
    const val MASK = "••••••••"

    fun fields(content: ItemContent, revealSecrets: Boolean): List<DisplayField> {
        fun secret(label: String, v: String) = DisplayField(label, if (revealSecrets) v else MASK, true)
        return when (content) {
            is LoginItem -> buildList {
                add(DisplayField("name", content.name, false))
                add(DisplayField("username", content.username, false))
                add(secret("password", content.password))
                content.url?.let { add(DisplayField("url", it, false)) }
                content.notes?.let { add(secret("notes", it)) }
                content.totp?.let { add(secret("totp", it)) }
            }
            is SecureNoteItem -> listOf(
                DisplayField("name", content.name, false),
                secret("body", content.body),
            )
            is CreditCardItem -> buildList {
                add(DisplayField("name", content.name, false))
                // 伏せているあいだも下 4 桁は見せる(どのカードかを見分けるため)。保存値は変えない
                add(DisplayField("number", if (revealSecrets) CardNumber.grouped(content.number) else CardNumber.masked(content.number), true))
                content.expiry?.let { add(DisplayField("expiry", CardExpiry.onCard(it), false)) }
                content.holder?.let { add(DisplayField("holder", it, false)) }
                content.code?.let { add(secret("code", it)) }
                content.notes?.let { add(secret("notes", it)) }
            }
            // 秘密鍵・ユーザーハンドル・クレデンシャル ID は出さない(ADR-019 (h))
            is PasskeyItem -> listOf(
                DisplayField("name", content.name, false),
                DisplayField("site", content.relyingParty, false),
                DisplayField("username", content.username, false),
            )
        }
    }
}
