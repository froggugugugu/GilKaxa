package gkx.app.wiring

/**
 * 「この端末は管理者に無効化された」の印(ADR-018 (g))。端末のデータの置き場の `device-revoked` に、無効化された端末の ID を書く。
 *
 * 無効化(401 `device_revoked`)は同期の状態としてメモリにあるだけなので、DB を読むだけの自動入力拡張には届かない。
 * 本体が無効化を知ったときにここへ残し、[AutoFillReader.open] が見て、手元の写しから値を出さないようにする。
 *
 * - 印は端末の ID と結び付く。導入し直し・キットでの登録し直し・復旧の完了で端末の ID が変わると、古い印は効かなくなる
 *   (そのときに消してもいる)。家族リカバリーの取り消し(undo)は無効化を解かないので、消さない
 * - 秘密は入らない。消されると拡張はまた値を出せるが、置き場を書き換えられる相手は DB も読める(印は、無効化された端末を
 *   そのまま使い続ける利用者に向けた歯止めで、端末を奪った相手への防御ではない)
 * - 読めない印は「無効化されている」に倒す(値を出さない側)
 */
internal object DeviceRevokedMark {
    const val FILE_NAME = "device-revoked"

    private fun path(dataDirectory: String) = "$dataDirectory/$FILE_NAME"

    /** 印を残す(書けなくても例外にしない。次に無効化を知ったときにまた試す)。 */
    fun set(dataDirectory: String, deviceId: String) {
        runCatching {
            if (readAppFile(path(dataDirectory))?.trim() != deviceId) writeAppFileAtomically(path(dataDirectory), deviceId)
        }
    }

    /** 印を消す(無くてもよい)。 */
    fun clear(dataDirectory: String) {
        runCatching { deleteAppFile(path(dataDirectory)) }
    }

    /** 印のファイルが有るか(中身は読まない)。 */
    fun exists(dataDirectory: String): Boolean = runCatching { appFileSize(path(dataDirectory)) != null }.getOrDefault(false)

    /** [deviceId] の端末に印が有るか。別の端末の ID の印は、前の登録の残りなので数えない。 */
    fun isSet(dataDirectory: String, deviceId: String): Boolean = try {
        val text = readAppFile(path(dataDirectory))
        // 読めなかったとき(null)は、ファイルが在れば印として扱う: Apple の読み取りは、文字列として読めない中身(UTF-8 でない)や
        // 読み取りの失敗を、例外でなく null で返す。「無い」と区別するために、在るかどうかを別に確かめる
        if (text == null) exists(dataDirectory) else text.trim().let { it == deviceId || !gkx.domain.isCanonicalUuid(it) }
    } catch (t: Throwable) {
        true
    }
}
