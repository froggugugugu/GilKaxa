package gkx.platform

import kotlin.concurrent.Volatile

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
    /**
     * 直近の証明書検証が不一致だったか(iOS 用)。フックが検証のたびに上書きする(一致 = false、不一致 = true)。
     * 読み書きは単純な代入だけ(読んで消す、のような複合操作をしない)なので、並行リクエストで取り違えても
     * 「不一致を見落とす」側には倒れない: 不一致のあと、次に一致するまでは通信の失敗をすべて不一致として扱う。
     */
    @Volatile
    private var lastVerificationMismatched = false

    /** [createHttpClient] の [HttpEngineOptions.tlsHook] に渡す。 */
    val hook: TlsHook = createPinnedHook(expectedFingerprint, sha256) { matched -> lastVerificationMismatched = !matched }

    /**
     * 例外が指紋の不一致によるものか。
     * - JVM: 原因連鎖の [PinMismatch] だけで判定する(リクエスト単位で正確)。
     * - iOS: Darwin は一般的なエラーに丸めるので、直近の検証結果で判定する。不一致を検出したあと、同じサーバーへの
     *   検証が一致するまでは true を返し続ける(並行リクエストでも不一致を見落とさない。安全側)。
     */
    fun isPinFailure(t: Throwable): Boolean {
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 16) {
            if (c is PinMismatch) return true
            c = c.cause
        }
        return lastVerificationMismatched
    }
}

/**
 * [onVerified] は証明書を検証するたびに結果(一致 = true)を受け取る。原因連鎖で不一致を判別できる
 * プラットフォーム(JVM)は呼ばなくてよい。
 */
internal expect fun createPinnedHook(expectedFingerprint: String, sha256: Sha256, onVerified: (matched: Boolean) -> Unit): TlsHook
