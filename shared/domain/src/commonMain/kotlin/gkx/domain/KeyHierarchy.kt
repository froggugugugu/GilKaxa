package gkx.domain

import gkx.crypto.ItemCipher
import gkx.crypto.KeyEnvelope
import gkx.crypto.RandomSource
import gkx.crypto.SealedBox
import gkx.crypto.SystemRandom
import gkx.crypto.VaultKeyWrapV2
import gkx.crypto.Wipe

/** 個人の X25519 鍵(A.3: AK → wrapKey → E_wrap → 個人秘密鍵)。使い終わったら [wipe]。 */
class PersonalKeys(val publicKey: ByteArray, val secretKey: ByteArray) {
    fun wipe() = Wipe.wipe(secretKey)
}

/** 保管庫の鍵 VK(32 バイト)。メモリのみ。使い終わったら [wipe]。 */
class VaultKey(val bytes: ByteArray) {
    init {
        require(bytes.size == SealedBox.KEY_BYTES) { "VK は 32 バイト" }
    }

    fun wipe() = Wipe.wipe(bytes)

    override fun toString(): String = "VaultKey(<redacted>)"
}

/** 暗号化したアイテムの 1 版。[schemaVer] は AD に入っているので、暗号文と一緒に保存・送信する。 */
class SealedItem(val blob: ByteArray, val schemaVer: Int)

/**
 * 鍵階層(付録 A.3)。AK → 個人秘密鍵 → 保管庫の鍵 VK → アイテムの暗号文。
 * 暗号処理は `shared/crypto` の公開 API だけを呼ぶ。乱数は [random] から取る(テストで固定できる)。
 */
class KeyHierarchy(private val random: RandomSource = SystemRandom) {
    // ---- 個人鍵(AK 由来の wrapKey で包んでサーバーに預ける) ----

    /** 新しい個人鍵と、その E_wrap(72 バイト)を作る。導入時に 1 回。 */
    fun createPersonalKeys(wrapKey: ByteArray, accountId: String): Pair<PersonalKeys, ByteArray> {
        val kp = SealedBox.generate(random)
        val envelope = KeyEnvelope.wrapPersonalKey(wrapKey, accountId, kp.secretKey, random)
        return PersonalKeys(kp.publicKey, kp.secretKey) to envelope
    }

    /** E_wrap を開いて個人鍵を復元する。wrapKey / accountId 違い・改ざんは null。 */
    fun unlockPersonalKeys(wrapKey: ByteArray, accountId: String, eWrap: ByteArray): PersonalKeys? {
        val sk = KeyEnvelope.unwrapPersonalKey(wrapKey, accountId, eWrap) ?: return null
        return PersonalKeys(SealedBox.publicKeyOf(sk), sk)
    }

    // ---- 保管庫の鍵 ----

    fun newVaultKey(): VaultKey = VaultKey(random.nextBytes(SealedBox.KEY_BYTES))

    /** VK を宛先メンバーの公開鍵で封印する(vault_key_wrap)。 */
    fun wrapVaultKey(vk: VaultKey, recipientPublicKey: ByteArray): ByteArray =
        SealedBox.seal(vk.bytes, recipientPublicKey)

    /**
     * 自分宛ての封印を自分の個人鍵で開く。他メンバー宛ての封印は開けず null(FR-004)。
     * 開いた中身が 32 バイトでなければ null。
     */
    fun openVaultKey(wrap: ByteArray, personal: PersonalKeys): VaultKey? {
        val raw = SealedBox.open(wrap, personal.publicKey, personal.secretKey) ?: return null
        if (raw.size != SealedBox.KEY_BYTES) {
            Wipe.wipe(raw)
            return null
        }
        return VaultKey(raw)
    }

    /**
     * 共有の保管庫の鍵を、送り主つき・文脈つきで包む(ADR-020 判断 1。109 バイト)。[sender] は自分の個人鍵。
     * [recipientPublicKey] は、検証できた名簿で `active` の人の公開鍵に限る(呼び出し側が確かめる)。
     */
    fun wrapVaultKeyV2(vk: VaultKey, vaultId: String, keyGeneration: Long, recipientPublicKey: ByteArray, sender: PersonalKeys): ByteArray =
        VaultKeyWrapV2.wrap(vk.bytes, vaultId, keyGeneration, recipientPublicKey, sender.secretKey, random)

    /**
     * 送り主つきの包みを開く。[senderPublicKey] は、名簿で確かめた `wrapped_by` のメンバーの公開鍵。
     * 開いた後、中の保管庫 ID と世代が [vaultId] / [keyGeneration] と同じことまで確かめる。
     */
    fun openVaultKeyV2(wrap: ByteArray, vaultId: String, keyGeneration: Long, senderPublicKey: ByteArray, personal: PersonalKeys): VaultKeyV2Open =
        if (senderPublicKey.size != SealedBox.KEY_BYTES) VaultKeyV2Open.BoxOpenFailed
        else VaultKeyWrapV2.open(wrap, vaultId, keyGeneration, senderPublicKey, personal.secretKey).toDomain()

    // ---- アイテム ----

    /** スキーマ検証 → JSON → パディング → AEAD(AD = vault_id ‖ item_id ‖ version ‖ schema_ver)。 */
    fun sealItem(vk: VaultKey, vaultId: String, itemId: String, version: Long, content: ItemContent): SealedItem {
        val plain = ItemSchema.encode(content)
        try {
            return sealItemBytes(vk, vaultId, itemId, version, ItemSchema.CURRENT, plain)
        } finally {
            Wipe.wipe(plain)
        }
    }

    /** 本文の形を問わない低水準版(テストベクタ用)。通常は [sealItem]。 */
    fun sealItemBytes(vk: VaultKey, vaultId: String, itemId: String, version: Long, schemaVer: Int, plaintext: ByteArray): SealedItem =
        SealedItem(ItemCipher.encrypt(vk.bytes, vaultId, itemId, version, schemaVer, plaintext, random), schemaVer)

    /**
     * 復号してスキーマ検証する。AD(保管庫・アイテム・版・schema_ver)のどれかが違う暗号文は
     * [OpenFailure.AUTHENTICATION_FAILED](サーバーによる入れ替えの検出)。
     */
    fun openItem(vk: VaultKey, vaultId: String, itemId: String, version: Long, schemaVer: Int, blob: ByteArray): ItemOpenResult {
        val plain = ItemCipher.decrypt(vk.bytes, vaultId, itemId, version, schemaVer, blob)
            ?: return ItemOpenResult.Failed(OpenFailure.AUTHENTICATION_FAILED)
        try {
            return ItemSchema.decodeResult(plain, schemaVer)
        } finally {
            Wipe.wipe(plain)
        }
    }

    /** 本文の形を問わない低水準版。失敗は null。 */
    fun openItemBytes(vk: VaultKey, vaultId: String, itemId: String, version: Long, schemaVer: Int, blob: ByteArray): ByteArray? =
        ItemCipher.decrypt(vk.bytes, vaultId, itemId, version, schemaVer, blob)
}
