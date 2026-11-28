package gkx.platform

/** SPKI 固定の不一致を表す印。JVM では証明書例外がこれを実装する(原因連鎖から [PinnedTls.isPinFailure] が見つける)。 */
interface PinMismatch

/**
 * SHA-256 の差し込み口。ハッシュは `shared/crypto` の責務で platform は暗号プリミティブを持たない
 * (`checkNoPrimitivesOutsideCrypto`)ので、app 層が crypto の実装を渡す。
 */
fun interface Sha256 {
    fun digest(data: ByteArray): ByteArray
}

/**
 * SPKI 固定の TLS(ARCH §12.3)。システム CA を使わず、サーバー証明書の SubjectPublicKeyInfo(DER)の
 * SHA-256 を Base64 にした値が [expectedFingerprint] と一致する接続だけ受け入れる。
 * 指紋の定義は `spikes/s6-tailscale/hello/main.go` と同じ(SPKI DER の SHA-256、標準 Base64)。
 * 鍵に固定するので、証明書の期限・ホスト名・発行者は見ない(自己署名・tailnet のホスト名変更に耐える)。
 */
class PinnedTls(val expectedFingerprint: String, sha256: Sha256) {
    private var mismatchFlag = false

    /** [createHttpClient] の [HttpEngineOptions.tlsHook] に渡す。 */
    val hook: TlsHook = createPinnedHook(expectedFingerprint, sha256) { mismatchFlag = true }

    /**
     * 例外が指紋の不一致によるものか。JVM は原因連鎖の [PinMismatch]、iOS は検証を拒否した記録で判定する
     * (Darwin は一般的なエラーに丸めるため)。true を返したら記録は消える。
     */
    fun isPinFailure(t: Throwable): Boolean {
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 16) {
            if (c is PinMismatch) {
                mismatchFlag = false
                return true
            }
            c = c.cause
        }
        val was = mismatchFlag
        mismatchFlag = false
        return was
    }
}

internal expect fun createPinnedHook(expectedFingerprint: String, sha256: Sha256, onMismatch: () -> Unit): TlsHook
