package gkx.domain

/** 保管庫での役割(サーバーの `role` と同じ語。`protocol/vectors/version_sequence.json` の `actor_role`)。 */
enum class VaultRole(val wire: String) {
    EDITOR("editor"),
    VIEWER("viewer"),
    ;

    companion object {
        fun fromWire(s: String): VaultRole? = entries.firstOrNull { it.wire == s }
    }
}

/** 家族内での立場(管理操作の可否)。 */
enum class MemberRole { ADMIN, MEMBER }

enum class VaultAction { READ, WRITE, DELETE }

/** 権限表(Q-04: 見るだけは書き込み・削除できない)。サーバーも同じ規則で 403 にする。 */
object Permissions {
    fun allows(role: VaultRole, action: VaultAction): Boolean = when (action) {
        VaultAction.READ -> true
        VaultAction.WRITE, VaultAction.DELETE -> role == VaultRole.EDITOR
    }

    /** 家族・端末の管理は管理者のみ(FR-011)。 */
    fun canManageFamily(role: MemberRole): Boolean = role == MemberRole.ADMIN
}
