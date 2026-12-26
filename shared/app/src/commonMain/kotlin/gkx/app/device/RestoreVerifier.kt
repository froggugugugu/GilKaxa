package gkx.app.device

import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.sync.RestoreDeclaration
import gkx.sync.RestoreDeclarationVerifier
import gkx.sync.RestoreGuard

/**
 * 復元の宣言の署名検証の実体(付録 B.3a の 3)。署名対象を [SignedMessages.restoreDeclaration] で組み立て、
 * 端末が固定した管理者署名公開鍵 [adminSignPk](招待 QR / リカバリーキットの `ak`。A.5 の信頼の起点)で [Signer.verify] する。
 * 形式が不正な宣言(正規形でない ID・負の整数・長さの違う署名)は例外にせず false(偽の宣言と同じ扱い)。
 */
class AdminRestoreDeclarationVerifier(adminSignPk: ByteArray) : RestoreDeclarationVerifier {
    private val pk = adminSignPk.copyOf()

    init {
        require(pk.size == Signer.PUBLIC_KEY_BYTES) { "管理者署名公開鍵は 32 バイト" }
    }

    override fun verify(declaration: RestoreDeclaration): Boolean = try {
        val d = declaration
        Signer.verify(d.sig, SignedMessages.restoreDeclaration(d.serverId, d.restoreId, d.baseRestoreId, d.headSeq, d.declaredAt), pk)
    } catch (e: IllegalArgumentException) {
        false
    }
}

/**
 * 同期エンジンに渡す [RestoreGuard] を、端末が固定した `server_id` と管理者署名公開鍵から作る。
 * [serverId] は正規形(小文字 16 進 32 文字)であること(違えば [IllegalArgumentException])。
 */
fun restoreGuard(serverId: String, adminSignPk: ByteArray): RestoreGuard =
    RestoreGuard(serverId, AdminRestoreDeclarationVerifier(adminSignPk))
