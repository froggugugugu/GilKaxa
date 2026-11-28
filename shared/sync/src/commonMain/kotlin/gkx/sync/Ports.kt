package gkx.sync

import gkx.domain.ItemVersion

/**
 * リクエスト署名の差し込み口(付録 B.1)。同期は crypto を直接使わない(依存方向)ので、
 * 実体(`SignedMessages.requestCanonical` で canonical を作り `Signer.sign`)は app 層が与える。
 * [sign] は 64 バイトの署名(Ed25519 detached)を返す。canonical の正は `protocol/vectors/request_signature.json`。
 */
interface RequestSigner {
    val deviceId: String
    fun sign(method: String, pathAndQuery: String, body: ByteArray, tsSeconds: Long, nonceB64: String, proto: Int): ByteArray
}

/** `X-GK-Nonce` の値(16 バイトの乱数の標準 Base64、24 文字)。暗号用乱数なので app 層が `SystemRandom` で作る。 */
fun interface NonceSource {
    fun newNonceB64(): String
}

/** [PayloadRebaser.rebase] の結果。 */
sealed interface RebaseResult {
    /** 版 `newVersion` 用に暗号化し直した blob。 */
    class Rebased(val payload: ByteArray) : RebaseResult

    /** 今は作り直せない(ロック中で鍵が無い)。一時的: 変更はキューに残し、解除後の同期で送る(ARCH §6.3)。 */
    data object Locked : RebaseResult

    /** 作り直せない(保管庫の鍵が無い・自分の暗号文を開けない)。恒久的: 変更は「送れなかった変更」に回す。[reason] に平文を入れない。 */
    class Failed(val reason: String) : RebaseResult
}

/**
 * 409 で最新を取り込んだあと、未送信の変更を新しい版番号で作り直す差し込み口。
 * アイテムの AEAD の AD には版番号が入る(付録 A.3)ので、版が変わると暗号文を作り直す必要がある。
 * 同期は復号しないため、復号 → 再暗号化は app 層(ItemPayloadRebaser)が行う。例外は投げず [RebaseResult] で返す。
 */
fun interface PayloadRebaser {
    /** [change] の内容を版 [newVersion] 用に暗号化し直す。 */
    fun rebase(change: PendingChange, newVersion: Long): RebaseResult
}

/** [SyncStore.putItemVersion] の結果。 */
sealed interface PutVersionResult {
    data object Stored : PutVersionResult

    /** seq が衝突した。[existing] は「アイテム ID v版番号」(平文は入らない)。 */
    class SeqCollision(val existing: String) : PutVersionResult
}

enum class PendingKind { PUT, DELETE }

/** 未送信の変更(OutboxEntry の写し)。[payload] は暗号文(DELETE は空)。 */
class PendingChange(
    val id: Long,
    val kind: PendingKind,
    val vaultId: String,
    val itemId: String,
    val baseVersion: Long,
    val payload: ByteArray,
    val attempts: Long = 0,
)

class VaultInfo(val id: String, val kind: String, val metaBlob: ByteArray, val createdAt: Long)
class MembershipInfo(val vaultId: String, val memberId: String, val role: String, val keyGeneration: Long)
class KeyWrapInfo(val vaultId: String, val memberId: String, val keyGeneration: Long, val wrappedVk: ByteArray)
class MemberInfo(
    val id: String,
    val displayName: String,
    val role: String,
    val personalPk: String,
    val accountAuthPk: String,
    val approvalSig: String?,
    val status: String,
    val createdAt: Long,
)

/**
 * 同期が使うローカル保存の口(実体は app 層が `shared/storage` の `LocalDb` / `OutboxQueue` に繋ぐ)。
 * 暗号文のまま扱い、復号しない。単一ライター前提。
 */
interface SyncStore {
    fun cursor(): Long

    /** 送信順(古い順)の未送信の変更。恒久的に拒否された([markFailed])変更は含めない。 */
    fun pendingChanges(): List<PendingChange>
    fun ack(id: Long)

    /** 恒久的に拒否された変更として退避する(再送しない。利用者が再送か破棄を選ぶ)。[reason] に平文を入れない。 */
    fun markFailed(id: Long, reason: String)

    /** 恒久的に拒否されてキューに残っている変更の数。 */
    fun rejectedCount(): Int

    /** サーバーで確定済みの版(seq あり)だけを版の昇順で返す。未送信のローカル版は含めない。 */
    fun itemHistory(vaultId: String, itemId: String): List<ItemVersion>

    /**
     * サーバーから受け取った確定版を保存する。同じ版番号の未送信ローカル版があれば置き換える。
     * その seq を別の (アイテム, 版) がすでに使っていたら保存せず [PutVersionResult.SeqCollision] を返す(巻き戻し・すり替えの疑い)。
     */
    fun putItemVersion(vaultId: String, itemId: String, version: ItemVersion): PutVersionResult

    /** 送信が通った版の seq を確定する。 */
    fun confirmLocalVersion(vaultId: String, itemId: String, version: Long, seq: Long, createdAt: Long)

    /**
     * 未送信の変更の土台と中身を作り直す(409 の再投稿)。実装は Outbox の `base_version` / payload と、
     * 対応する未送信ローカル版の版番号([newBaseVersion] + 1)を同時に更新する。
     * 版番号が変わる場合は、旧版番号の未送信ローカル版を残さない(孤児が最新として見え続けないように)。
     */
    fun rebasePending(id: Long, newBaseVersion: Long, newPayload: ByteArray)

    fun putVault(v: VaultInfo)
    fun putMembership(m: MembershipInfo)
    fun putKeyWrap(w: KeyWrapInfo)
    fun putMembers(members: List<MemberInfo>)
    fun setCursor(cursor: Long, syncedAtMillis: Long)

    /** 1 ページの適用などをまとめる。 */
    fun <T> transaction(body: () -> T): T
}
