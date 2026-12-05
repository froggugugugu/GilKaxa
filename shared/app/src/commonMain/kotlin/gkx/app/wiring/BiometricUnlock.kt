package gkx.app.wiring

import gkx.crypto.Wipe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 生体の口が返す鍵。受け取った側へ所有が移る(使わなければ [wipe])。 */
class BiometricSecrets(val personalSecretKey: ByteArray, val adminSignSeed: ByteArray?) {
    fun wipe() {
        Wipe.wipe(personalSecretKey)
        adminSignSeed?.let { Wipe.wipe(it) }
    }

    override fun toString(): String = "BiometricSecrets(<redacted>)"
}

/**
 * 生体認証で個人鍵を開ける口(**インターフェースだけ**)。実体(Face ID + Secure Enclave で包んだ鍵。付録 A.6)は T52 / T32 で入れる。
 * 既定は [NoBiometricUnlock](使えない)。パスワードで解錠したときに `enableBiometrics = true` なら [save] で預ける。
 */
interface BiometricUnlock {
    /** この端末で生体の解錠が使え、[memberId] の鍵を預かっているか。 */
    fun isAvailable(memberId: String): Boolean

    /** 解錠した鍵を生体で守って預ける(呼び出し側の配列はこの後ゼロ化されるので、写してから保存する)。 */
    fun save(memberId: String, personalSecretKey: ByteArray, adminSignSeed: ByteArray?)

    /** 生体認証して鍵を返す。取り消し・失敗・生体登録の変更(鍵の無効化)は null。 */
    suspend fun load(memberId: String): BiometricSecrets?

    fun remove(memberId: String)
}

/** 生体の解錠を使わない(M1 の既定。T52 で差し替える)。 */
object NoBiometricUnlock : BiometricUnlock {
    override fun isAvailable(memberId: String): Boolean = false
    override fun save(memberId: String, personalSecretKey: ByteArray, adminSignSeed: ByteArray?) = Unit
    override suspend fun load(memberId: String): BiometricSecrets? = null
    override fun remove(memberId: String) = Unit
}

/**
 * `StateFlow` の購読の取り消し口。Swift から [cancel] する(画面が消えるとき)。
 * Swift の画面は `watchState` / `watchSyncStatus` にコールバックを渡す。iOS ではメインスレッドで呼ばれ、最初に現在の値が 1 回届く。
 */
class Watch internal constructor(private val job: Job) {
    fun cancel() = job.cancel()

    val isActive: Boolean get() = job.isActive
}

internal fun <T> StateFlow<T>.watch(dispatcher: CoroutineDispatcher, onChange: (T) -> Unit): Watch =
    Watch(CoroutineScope(dispatcher).launch { collect { onChange(it) } })
