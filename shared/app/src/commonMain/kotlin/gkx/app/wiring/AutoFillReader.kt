package gkx.app.wiring

import gkx.app.passkey.PasskeyAuthenticator
import gkx.app.vault.ItemRepository
import gkx.app.vault.NoPersonalVaultException
import gkx.app.vault.PasskeyHandoff
import gkx.app.vault.SessionLockedException
import gkx.app.vault.UnlockedSession
import gkx.app.vault.VaultPermissionException
import gkx.crypto.Hashes
import gkx.crypto.SealedBox
import gkx.crypto.Wipe
import gkx.domain.LoginItem
import gkx.domain.PasskeyItem
import gkx.domain.PersonalKeys
import gkx.domain.TotpUri
import gkx.domain.UrlMatch
import gkx.domain.isCanonicalUuid
import gkx.platform.Clock
import gkx.platform.SystemClock
import gkx.storage.LocalDb
import gkx.storage.createSqlDriver

/** 拡張が候補を出せない理由。どれも「GilKaxa を開いて解錠してください」の案内になる。 */
enum class AutoFillUnavailable {
    /** まだ導入していない(接続情報が無い)。 */
    NOT_ENROLLED,

    /** 端末の DB を開けない(まだ無い・版が違う = 本体を開けば移行される・壊れている)。 */
    STORAGE_NOT_READY,

    /** 暗号ライブラリを初期化できない。 */
    CRYPTO_NOT_READY,
}

sealed interface AutoFillOpenResult {
    class Ready(val reader: AutoFillReader) : AutoFillOpenResult
    class Unavailable(val reason: AutoFillUnavailable) : AutoFillOpenResult
}

/**
 * OS の候補ストアに載せる 1 件(サイトとユーザー名。パスワードは含まない)。QuickType バーの候補になる(FR-019。Q-M2-3)。
 * [recordId] は拡張へ戻ってくる識別子で、[AutoFillSession.credential] に渡す。
 * [hasOneTimeCode] はワンタイムコードの設定があるか(コードの欄の候補にも載せる。FR-016)。設定の中身は含まない。
 */
class AutoFillIdentity(val recordId: String, val site: String, val username: String, val hasOneTimeCode: Boolean) {
    override fun toString(): String = "AutoFillIdentity($recordId)"

    companion object {
        private const val SEPARATOR = "/"

        fun recordId(vaultId: String, itemId: String): String = vaultId + SEPARATOR + itemId

        /** [recordId] を (保管庫, アイテム) に戻す。形が違えば null(どちらも正規形の UUID)。 */
        internal fun parse(recordId: String): Pair<String, String>? {
            val parts = recordId.split(SEPARATOR)
            if (parts.size != 2 || !isCanonicalUuid(parts[0]) || !isCanonicalUuid(parts[1])) return null
            return parts[0] to parts[1]
        }
    }
}

/**
 * OS の候補ストアに載せるパスキーの 1 件(サイト・ユーザー名・クレデンシャル ID・ユーザーハンドル。秘密鍵は含まない)。
 * [recordId] は拡張へ戻ってくる識別子([AutoFillIdentity.recordId] と同じ形)。
 */
class PasskeyIdentity(val recordId: String, val relyingParty: String, val username: String, credentialId: ByteArray, userHandle: ByteArray) {
    val credentialId: ByteArray = credentialId.copyOf()
    val userHandle: ByteArray = userHandle.copyOf()

    override fun toString(): String = "PasskeyIdentity($recordId)"
}

/** 候補の 1 件(秘密は含まない)。[matchesSite] は開いているサイトの候補か。[hasOneTimeCode] はワンタイムコードの設定があるか。 */
class AutoFillCandidate(
    val vaultId: String,
    val itemId: String,
    val name: String,
    val username: String,
    val url: String,
    val matchesSite: Boolean,
    val hasOneTimeCode: Boolean,
) {
    override fun toString(): String = "AutoFillCandidate($vaultId/$itemId, matchesSite=$matchesSite)"
}

/** 入力する値。[totpCode] はワンタイムコードの設定があるときだけ(渡した時刻のコード)。`toString` は中身を出さない。 */
class AutoFillCredential(val username: String, val password: String, val totpCode: String?) {
    override fun toString(): String = "AutoFillCredential(<redacted>)"
}

/** パスキーの候補の 1 件(秘密は含まない)。[recordId] を [AutoFillSession.passkeyAssertion] に渡す。 */
class PasskeyCandidate(val recordId: String, val name: String, val username: String, val relyingParty: String) {
    override fun toString(): String = "PasskeyCandidate($recordId)"
}

/** 認証応答(サイトへ返すもの)と、OS に一緒に渡す識別子。秘密鍵は含まない。 */
class PasskeyAssertionResult(val userHandle: ByteArray, val credentialId: ByteArray, val authenticatorData: ByteArray, val signature: ByteArray) {
    override fun toString(): String = "PasskeyAssertionResult(<redacted>)"
}

/** 登録応答(サイトへ返すもの)と、作ったパスキーの識別子。秘密鍵は含まない(受け渡し領域の暗号文の中だけにある)。 */
class PasskeyRegistrationResult(val recordId: String, val credentialId: ByteArray, val attestationObject: ByteArray) {
    override fun toString(): String = "PasskeyRegistrationResult($recordId)"
}

sealed interface PasskeyRegistrationOutcome {
    class Registered(val result: PasskeyRegistrationResult) : PasskeyRegistrationOutcome

    /** サイトが「すでに登録済みなら作らない」と指定したパスキー(除外の一覧)を、この保管庫が持っている。作っていない。 */
    data object Excluded : PasskeyRegistrationOutcome

    /** 拡張だけでは保存できない(個人保管庫がまだ無い・鍵が開けない・閉じた後)。本体を開いてもらう。作っていない。 */
    data object Unavailable : PasskeyRegistrationOutcome

    /** 入力が規則に合わない・受け渡し領域に書けない。作っていない(サイトへは何も返さない)。 */
    data object Failed : PasskeyRegistrationOutcome
}

/**
 * 自動入力拡張用の入口(ADR-018)。端末の DB は読むだけで、書くのはパスキーの受け渡し領域のファイルだけ((f))。
 *
 * - 端末の DB をすでにある状態のまま開く(作成・移行・書き込みをしない。同期もしない)
 * - 解錠は、生体の口から読んだ個人秘密鍵だけ(パスワードの KDF は回さない)
 * - 鍵と復号した内容は [AutoFillSession] の中だけに置き、[AutoFillSession.close] でゼロ化する
 */
class AutoFillReader private constructor(
    private val db: LocalDb,
    private val record: AccountRecord,
    private val clock: Clock,
    private val dataDirectory: String,
) {
    /**
     * 本体が最後に同期できた時刻(Unix ミリ秒)。まだ同期していなければ null。
     * 拡張は同期しないので、候補がいつの時点のものかを画面に出すのに使う(FR-019)。
     */
    val lastSyncedAtMillis: Long? get() = try {
        db.syncState().lastSyncedAt
    } catch (t: Throwable) {
        null
    }

    /** 生体の口の項目を引くためのメンバー ID。 */
    val memberId: String get() = record.memberId

    /**
     * 生体の口から読んだ個人秘密鍵で開く。この端末の個人公開鍵と合わない鍵は null(鍵は呼び出し側のものをそのまま使い、ここでは複製しない)。
     * 成功したら、[personalSecretKey] の持ち主は [AutoFillSession] に移る(閉じるとゼロ化される)。
     */
    fun unlock(personalSecretKey: ByteArray): AutoFillSession? {
        val pk = try {
            SealedBox.publicKeyOf(personalSecretKey)
        } catch (t: Throwable) {
            return null // 長さが違うなど、鍵として読めない
        }
        if (!pk.contentEquals(record.personalPublicKey)) return null
        val session = UnlockedSession(record.memberId, PersonalKeys(pk, personalSecretKey), clock, SESSION_MILLIS, recordWrapAcceptance = false)
        val items = ItemRepository(db, session, clock)
        return AutoFillSession(session, items, clock, PasskeyHandoff(db, session, items, passkeyInboxAt(dataDirectory), clock))
    }

    fun close() {
        runCatching { db.close() }
    }

    companion object {
        /** 拡張は呼ばれるたびに生体を求めるので、開いたままにする時間は短くてよい。 */
        const val SESSION_MILLIS: Long = 120_000

        fun open(dataDirectory: String): AutoFillOpenResult = open(dataDirectory, SystemClock)

        internal fun open(dataDirectory: String, clock: Clock): AutoFillOpenResult {
            try {
                Hashes.sha256(ByteArray(0)) // 暗号ライブラリの初期化と版の確認
            } catch (t: Throwable) {
                return AutoFillOpenResult.Unavailable(AutoFillUnavailable.CRYPTO_NOT_READY)
            }
            val record = try {
                readAppFile("$dataDirectory/${AccountRecord.FILE_NAME}")?.let { AccountRecord.parse(it) }
            } catch (t: Throwable) {
                null
            } ?: return AutoFillOpenResult.Unavailable(AutoFillUnavailable.NOT_ENROLLED)
            val driver = try {
                createSqlDriver(dataDirectory, AppFactory.DB_FILE_NAME)
            } catch (t: Throwable) {
                return AutoFillOpenResult.Unavailable(AutoFillUnavailable.STORAGE_NOT_READY)
            }
            val db = try {
                LocalDb.openExisting(driver)
            } catch (t: Throwable) {
                runCatching { driver.close() }
                return AutoFillOpenResult.Unavailable(AutoFillUnavailable.STORAGE_NOT_READY)
            }
            return AutoFillOpenResult.Ready(AutoFillReader(db, record, clock, dataDirectory))
        }
    }
}

/**
 * 生体で開いたあとの口。候補の一覧と、選ばれた 1 件の値、パスキーの利用と登録。
 * 端末の DB への書き込みの口は無い(パスキーの登録は受け渡し領域に置くだけで、保管庫に入れるのは本体)。
 */
class AutoFillSession internal constructor(
    private val session: UnlockedSession,
    private val items: ItemRepository,
    private val clock: Clock,
    private val passkeyHandoff: PasskeyHandoff,
) {
    /**
     * ログインの候補(端末が鍵を持つすべての保管庫から)。開いているサイト([serviceIdentifiers]。URL かドメイン)に合うものを先に、
     * その中は名前順。開けないアイテム・ログイン以外は入れない。閉じた後は空。
     */
    fun candidates(serviceIdentifiers: List<String>): List<AutoFillCandidate> {
        val views = try {
            items.list()
        } catch (e: SessionLockedException) {
            return emptyList()
        }
        val out = ArrayList<AutoFillCandidate>()
        for (v in views) {
            val login = v.content as? LoginItem ?: continue
            val url = login.url ?: ""
            val matches = url.isNotEmpty() && serviceIdentifiers.any { UrlMatch.matches(url, it) }
            out += AutoFillCandidate(v.vaultId, v.itemId, login.name, login.username, url, matches, login.hasOneTimeCode())
        }
        return out.sortedWith(compareByDescending<AutoFillCandidate> { it.matchesSite }.thenBy { it.name }.thenBy { it.username }.thenBy { it.itemId })
    }

    /** 選ばれた 1 件の値。無い・削除済み・開けない・ログインでない・閉じた後は null。 */
    fun credential(vaultId: String, itemId: String): AutoFillCredential? {
        val view = try {
            items.get(vaultId, itemId)
        } catch (e: SessionLockedException) {
            return null
        }
        val login = view?.content as? LoginItem ?: return null
        val code = login.totp?.let(TotpUri::parse)?.code(clock.nowEpochMillis() / 1000)
        return AutoFillCredential(login.username, login.password, code)
    }

    /** OS の候補から選ばれた 1 件([AutoFillIdentity.recordId])の値。形が違う識別子は null。 */
    fun credential(recordId: String): AutoFillCredential? =
        AutoFillIdentity.parse(recordId)?.let { (vaultId, itemId) -> credential(vaultId, itemId) }

    /**
     * 選ばれた 1 件の、いまのワンタイムコード(コードの欄への入力。FR-016)。パスワードは取り出さない。
     * 無い・削除済み・開けない・ログインでない・コードの設定が無い(読めない)・閉じた後は null。
     */
    fun oneTimeCode(vaultId: String, itemId: String): String? {
        val view = try {
            items.get(vaultId, itemId)
        } catch (e: SessionLockedException) {
            return null
        }
        val login = view?.content as? LoginItem ?: return null
        return login.totp?.let(TotpUri::parse)?.code(clock.nowEpochMillis() / 1000)
    }

    /** OS の候補から選ばれた 1 件([AutoFillIdentity.recordId])のワンタイムコード。形が違う識別子は null。 */
    fun oneTimeCode(recordId: String): String? =
        AutoFillIdentity.parse(recordId)?.let { (vaultId, itemId) -> oneTimeCode(vaultId, itemId) }

    // ---- パスキー(FR-017。ADR-019) ----

    /**
     * [rpId] のパスキーの候補(保管庫のアイテムと、受け渡し領域にあってまだ取り込まれていないもの)。名前・ユーザー名順。
     * サイトの照合は RP ID の文字列の完全一致だけ(下位ドメインも別のサイト。URL の照合は使わない)。
     * [allowedCredentialIds] が空でなければ、そのクレデンシャル ID のものだけ。閉じた後・DB や置き場が読めないときは空。例外は投げない。
     */
    fun passkeyCandidates(rpId: String, allowedCredentialIds: List<ByteArray>): List<PasskeyCandidate> = withPasskeys(emptyList()) { all ->
        all.filter { p ->
            p.item.relyingParty == rpId && (allowedCredentialIds.isEmpty() || allowedCredentialIds.any { it.contentEquals(p.item.credentialId) })
        }.map { PasskeyCandidate(it.recordId, it.item.name, it.item.username, it.item.relyingParty) }
            .sortedWith(compareBy<PasskeyCandidate> { it.name }.thenBy { it.username }.thenBy { it.recordId })
    }

    /**
     * 選ばれたパスキーで署名して、認証応答を作る。**生体で本人確認した直後にだけ呼ぶ**(応答は本人確認済みを申告する)。
     * [rpId] は OS が渡した値をそのまま渡す。パスキーのサイトと完全一致しなければ署名しない。
     * 無い・サイトが違う・[clientDataHash] が 32 バイトでない・鍵として使えない・閉じた後・DB が読めないは null。例外は投げない。
     */
    fun passkeyAssertion(recordId: String, rpId: String, clientDataHash: ByteArray): PasskeyAssertionResult? = withPasskeys(null) { all ->
        val p = all.firstOrNull { it.recordId == recordId && it.item.relyingParty == rpId } ?: return@withPasskeys null
        try {
            val a = PasskeyAuthenticator.assertion(rpId, p.item.privateKey, clientDataHash)
            PasskeyAssertionResult(p.item.userHandle.copyOf(), p.item.credentialId.copyOf(), a.authenticatorData, a.signature)
        } catch (e: Exception) {
            null // 入力の形が違う・鍵として使えない・OS の署名が失敗した。Swift の境界へ例外を出さない(拡張が落ちる)
        }
    }

    /**
     * 新しいパスキーを作って受け渡し領域に置き、登録応答を返す。**生体で本人確認し、利用者が保存を承認した直後にだけ呼ぶ**。
     * 保存先は個人保管庫(本体が次に解錠したときにアイテムになる)。名前は [rpId]。[rpId]・[userName]・[userHandle] は OS が渡した値をそのまま渡す。
     * [excludedCredentialIds] のどれかを [rpId] のパスキーとしてすでに持っていれば作らない。受け渡し領域に書き終えてから戻るので、
     * [PasskeyRegistrationOutcome.Registered] 以外のときはサイトへ何も返さないこと。秘密鍵は戻り値に入らない。例外は投げない。
     *
     * 【未解決】無効化された端末・承認待ちの端末でも登録できる。その状態は同期のメモリの中にしか無く、拡張は端末の DB から読めないため
     * (T119 の Q9)。無効化された端末で作ったパスキーは、その端末の受け渡し領域と保管庫にだけ残り、サーバーへは送られない。
     * 塞ぐには無効化を端末に書き残す仕組みが要る(自動入力の候補を出すかどうかにも関わるので、別タスク)。
     */
    fun registerPasskey(rpId: String, userName: String, userHandle: ByteArray, excludedCredentialIds: List<ByteArray>): PasskeyRegistrationOutcome {
        val excluded = withPasskeys<Boolean?>(null) { all ->
            all.any { p -> p.item.relyingParty == rpId && excludedCredentialIds.any { it.contentEquals(p.item.credentialId) } }
        } ?: return PasskeyRegistrationOutcome.Unavailable
        if (excluded) return PasskeyRegistrationOutcome.Excluded
        val created = try {
            PasskeyAuthenticator.create(rpId)
        } catch (e: Exception) {
            return PasskeyRegistrationOutcome.Failed // サイトの名前が規則に合わない・OS が鍵を作れなかった
        }
        val item = PasskeyItem(rpId, rpId, userName, null, userHandle, created.credentialId, created.privateKey, clock.nowEpochMillis() / 1000)
        try {
            val (vaultId, itemId) = passkeyHandoff.stage(item)
            return PasskeyRegistrationOutcome.Registered(
                PasskeyRegistrationResult(AutoFillIdentity.recordId(vaultId, itemId), created.credentialId.copyOf(), created.response.attestationObject),
            )
        } catch (e: SessionLockedException) {
            return PasskeyRegistrationOutcome.Unavailable
        } catch (e: NoPersonalVaultException) {
            return PasskeyRegistrationOutcome.Unavailable
        } catch (e: VaultPermissionException) {
            return PasskeyRegistrationOutcome.Unavailable
        } catch (e: Exception) {
            return PasskeyRegistrationOutcome.Failed // 規則に合わない(長すぎる名前など)・書けない
        } finally {
            created.wipe()
            Wipe.wipe(item.privateKey)
        }
    }

    private class StoredPasskey(val recordId: String, val item: PasskeyItem)

    /**
     * 保管庫のパスキーと、受け渡し領域にあってまだ取り込まれていないパスキーを集めて [block] に渡し、終わったら秘密鍵の写しをゼロ化する。
     * 同じアイテム ID が両方にあれば保管庫の側だけ([PasskeyHandoff.pending] が除く)。閉じた後は [fallback]。
     */
    private inline fun <T> withPasskeys(fallback: T, block: (List<StoredPasskey>) -> T): T {
        val all = ArrayList<StoredPasskey>()
        try {
            for (v in items.list()) {
                val passkey = v.content as? PasskeyItem ?: continue
                all += StoredPasskey(AutoFillIdentity.recordId(v.vaultId, v.itemId), passkey)
            }
            for (p in passkeyHandoff.pending()) all += StoredPasskey(AutoFillIdentity.recordId(p.vaultId, p.itemId), p.item)
            return block(all)
        } catch (e: Exception) {
            // 閉じた後・DB が読めない・置き場が読めない。どれも「無い」として返す(Kotlin/Native では、外へ出た例外で拡張が落ちる)
            return fallback
        } finally {
            for (p in all) Wipe.wipe(p.item.privateKey)
        }
    }

    /** 鍵をゼロ化する。何度呼んでもよい。 */
    fun close() = session.lock()
}

/** ワンタイムコードの設定があり、読めるか。 */
internal fun LoginItem.hasOneTimeCode(): Boolean = totp?.let(TotpUri::parse) != null
