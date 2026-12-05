package gkx.app.wiring

/**
 * この端末に置くシークレットキー(SK)の保管先。パスワードで解錠するとき、SK を毎回入力させないために使う(ARCH A.2 の
 * 「SK は端末に置き、パスワードと合わせて鍵を導く」前提。1Password と同じ考え方)。
 *
 * - 置くのは、正しいと確かめた SK(導入・新端末登録・復旧の完了時、パスワードでの解錠の成功時)だけ。
 * - SK だけでは解錠できない(マスターパスワードが要る。T-04)。復旧コード RC は置かない(A.2a)。
 * - 値はキットと同じ表示形(`SecretKeyCodec.encode`)。[memberId] ごとに 1 つ。
 *
 * iOS は Keychain の「この端末だけ・端末のロック解除中だけ」の項目([KeychainSecretKeyStore])、JVM・テストはメモリ。
 * 読み書きの失敗は呼び出し側が「保存なし」として扱う(SK を入力すれば解錠できる)。
 */
interface SecretKeyStore {
    fun save(memberId: String, secretKey: String)

    /** 無ければ null。 */
    fun load(memberId: String): String?

    fun remove(memberId: String)
}

/** メモリだけに置く(JVM の既定・テスト・DEBUG の Loopback)。プロセスが終わると消える。 */
class InMemorySecretKeyStore : SecretKeyStore {
    private val keys = HashMap<String, String>()

    override fun save(memberId: String, secretKey: String) {
        keys[memberId] = secretKey
    }

    override fun load(memberId: String): String? = keys[memberId]

    override fun remove(memberId: String) {
        keys.remove(memberId)
    }
}
