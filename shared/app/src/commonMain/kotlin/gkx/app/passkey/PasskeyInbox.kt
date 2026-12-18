package gkx.app.passkey

import gkx.app.common.b64
import gkx.app.common.unb64
import gkx.domain.ItemOpenResult
import gkx.domain.KeyHierarchy
import gkx.domain.PasskeyItem
import gkx.domain.VaultKey
import gkx.domain.isCanonicalUuid
import gkx.sync.Json
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str

/**
 * 受け渡し領域のファイルの口(1 つのディレクトリの中の、名前で指す小さなテキストファイル)。
 * 実体は組み立て側が渡す(iOS は App Group のコンテナ)。[write] は途中で落ちても壊れたファイルを残さないこと。
 */
interface PasskeyInboxFiles {
    /** ディレクトリの中のファイル名。ディレクトリが無ければ空。 */
    fun list(): List<String>

    /** 無い・読めないは null。 */
    fun read(name: String): String?

    /** 一時ファイルに書いてから置き換える。ディレクトリが無ければ作る。書けなければ例外。 */
    fun write(name: String, text: String)

    /** 無くてもよい。 */
    fun delete(name: String)
}

/** 受け渡し領域の 1 件(まだ開いていない暗号文)。秘密も、サイト名などの平文も持たない。 */
class PasskeyInboxEntry internal constructor(
    val vaultId: String,
    val itemId: String,
    internal val schemaVer: Int,
    internal val blob: ByteArray,
    /** 拡張が書いた時刻(Unix 秒)。 */
    val createdAt: Long,
) {
    override fun toString(): String = "PasskeyInboxEntry($vaultId/$itemId)"
}

/** 受け渡し領域を見た結果。[unreadable] は形が違って読めなかったファイルの数(消さずに残す)。 */
class PasskeyInboxScan(val entries: List<PasskeyInboxEntry>, val unreadable: Int)

/**
 * 拡張で作ったパスキーの受け渡し領域(ADR-018 (f))。拡張は端末の DB に書かないので、作ったパスキーをここに暗号文で置き、
 * 本体が次に解錠したときに保管庫のアイテムにする。
 *
 * - 1 件 = 1 ファイル(`<item_id>.json`)。中身は `{"v":1,"vault_id","item_id","version":1,"schema_ver","blob_b64","created_at"}`
 * - `blob_b64` はアイテムの版 1 と同じ暗号文(保管庫の鍵の AEAD。AD = vault_id ‖ item_id ‖ version ‖ schema_ver)。新しい暗号の形は足さない。
 *   サイト・ユーザー名・ユーザーハンドル・クレデンシャル ID・秘密鍵は暗号文の中だけにある
 * - ファイル名や中の ID を差し替えると AD が合わず、開けない
 */
class PasskeyInbox(private val files: PasskeyInboxFiles, private val keys: KeyHierarchy = KeyHierarchy()) {
    /** [item] を [vk] で封じて置く。書き終えたら戻る(書けなければ例外。何も残らない)。 */
    fun put(vk: VaultKey, vaultId: String, itemId: String, item: PasskeyItem, createdAt: Long) {
        require(isCanonicalUuid(vaultId) && isCanonicalUuid(itemId)) { "ID は正規形の UUID" }
        val sealed = keys.sealItem(vk, vaultId, itemId, ITEM_VERSION, item)
        val text = buildString {
            append("{\"v\":").append(FORMAT_VERSION)
            append(",\"vault_id\":").append(Json.quote(vaultId))
            append(",\"item_id\":").append(Json.quote(itemId))
            append(",\"version\":").append(ITEM_VERSION)
            append(",\"schema_ver\":").append(sealed.schemaVer)
            append(",\"blob_b64\":").append(Json.quote(b64(sealed.blob)))
            append(",\"created_at\":").append(createdAt)
            append('}')
        }
        files.write(fileName(itemId), text)
    }

    /** 置いてあるものの一覧(アイテム ID 順)。一時ファイルなど `.json` でない名前は数えない。 */
    fun scan(): PasskeyInboxScan {
        val entries = ArrayList<PasskeyInboxEntry>()
        var unreadable = 0
        for (name in files.list().sorted()) {
            if (!name.endsWith(SUFFIX)) continue
            val entry = parse(name)
            if (entry == null) unreadable++ else entries += entry
        }
        return PasskeyInboxScan(entries, unreadable)
    }

    /** [vk] で開く。鍵が違う・改ざん・中身がパスキーでないは null。戻り値の秘密鍵は呼び出し側がゼロ化する。 */
    fun open(vk: VaultKey, entry: PasskeyInboxEntry): PasskeyItem? {
        val opened = keys.openItem(vk, entry.vaultId, entry.itemId, ITEM_VERSION, entry.schemaVer, entry.blob)
        return (opened as? ItemOpenResult.Opened)?.content as? PasskeyItem
    }

    /** 取り込みが済んだ 1 件を消す。 */
    fun remove(itemId: String) {
        if (isCanonicalUuid(itemId)) files.delete(fileName(itemId))
    }

    private fun parse(name: String): PasskeyInboxEntry? = try {
        val o = Json.parse(files.read(name) ?: throw IllegalArgumentException("読めない")).obj("passkey")
        val vaultId = o.str("vault_id")
        val itemId = o.str("item_id")
        val schemaVer = o.long("schema_ver")
        val blob = unb64(o.str("blob_b64"))
        val createdAt = o.long("created_at")
        if (o.long("v") != FORMAT_VERSION || o.long("version") != ITEM_VERSION || !isCanonicalUuid(vaultId) || !isCanonicalUuid(itemId) ||
            name != fileName(itemId) || schemaVer !in 1..Int.MAX_VALUE || blob == null || blob.isEmpty() || blob.size > MAX_BLOB || createdAt < 0
        ) {
            null
        } else {
            PasskeyInboxEntry(vaultId, itemId, schemaVer.toInt(), blob, createdAt)
        }
    } catch (e: Exception) {
        null // JSON でない・キーが無い・型が違う
    }

    companion object {
        /** 置き場のディレクトリ名(端末のデータのディレクトリの下)。 */
        const val DIRECTORY_NAME: String = "passkey-inbox"

        private const val SUFFIX = ".json"
        private const val FORMAT_VERSION = 1L

        /** 取り込むと新しいアイテムの版 1 になる。 */
        private const val ITEM_VERSION = 1L

        /** パスキー 1 件の暗号文としてありえない大きさは読まない。 */
        private const val MAX_BLOB = 64 * 1024

        private fun fileName(itemId: String) = itemId + SUFFIX
    }
}
