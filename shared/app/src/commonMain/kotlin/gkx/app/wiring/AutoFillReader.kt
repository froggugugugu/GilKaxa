package gkx.app.wiring

import gkx.app.vault.ItemRepository
import gkx.app.vault.SessionLockedException
import gkx.app.vault.UnlockedSession
import gkx.crypto.Hashes
import gkx.crypto.SealedBox
import gkx.domain.LoginItem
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

/**
 * 自動入力拡張用の読み取り専用の入口(ADR-018)。
 *
 * - 端末の DB をすでにある状態のまま開く(作成・移行・書き込みをしない。同期もしない)
 * - 解錠は、生体の口から読んだ個人秘密鍵だけ(パスワードの KDF は回さない)
 * - 鍵と復号した内容は [AutoFillSession] の中だけに置き、[AutoFillSession.close] でゼロ化する
 */
class AutoFillReader private constructor(
    private val db: LocalDb,
    private val record: AccountRecord,
    private val clock: Clock,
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
        val session = UnlockedSession(record.memberId, PersonalKeys(pk, personalSecretKey), clock, SESSION_MILLIS)
        return AutoFillSession(session, ItemRepository(db, session, clock), clock)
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
            return AutoFillOpenResult.Ready(AutoFillReader(db, record, clock))
        }
    }
}

/** 生体で開いたあとの読み取り。候補の一覧と、選ばれた 1 件の値。書き込みの口は無い。 */
class AutoFillSession internal constructor(
    private val session: UnlockedSession,
    private val items: ItemRepository,
    private val clock: Clock,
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

    /** 鍵をゼロ化する。何度呼んでもよい。 */
    fun close() = session.lock()
}

/** ワンタイムコードの設定があり、読めるか。 */
internal fun LoginItem.hasOneTimeCode(): Boolean = totp?.let(TotpUri::parse) != null
