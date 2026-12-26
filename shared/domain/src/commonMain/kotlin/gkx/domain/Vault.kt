package gkx.domain

/** 保管庫のメタ情報(平文で扱える部分)。個人保管庫も共有保管庫と同じ経路(VK を所有者の公開鍵で包む)。 */
data class Vault(
    val id: String,
    val name: String,
    val ownerMemberId: String?,
    val isPersonal: Boolean,
    val keyGeneration: Int,
) {
    init {
        require(keyGeneration >= 1) { "keyGeneration は 1 以上" }
    }
}

/** `vault_key_wrap`: 保管庫の鍵 VK をメンバーの personal_pk で封印した封筒。 */
class VaultKeyWrap(
    val vaultId: String,
    val memberId: String,
    val keyGeneration: Int,
    val sealed: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is VaultKeyWrap && vaultId == other.vaultId && memberId == other.memberId &&
            keyGeneration == other.keyGeneration && sealed.contentEquals(other.sealed)

    override fun hashCode(): Int =
        ((vaultId.hashCode() * 31 + memberId.hashCode()) * 31 + keyGeneration) * 31 + sealed.contentHashCode()

    override fun toString(): String = "VaultKeyWrap(vault=$vaultId, member=$memberId, gen=$keyGeneration)"
}
