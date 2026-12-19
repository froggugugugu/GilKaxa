/*
 * gkx.app.wiring: 組み立ての入口(コンポジションルート。ARCH §11.2)。L5(apps/ 配下)はここから L4 の型を受け取る。
 * ユースケース(onboarding / vault / admin)と共有の土台(device / common)を参照してよい唯一のパッケージで、
 * 逆向き(ユースケース・土台 → wiring)の参照は禁止(shared/app/build.gradle.kts の checkUseCaseImports が検査する)。
 */
package gkx.app.wiring

import gkx.app.device.DeviceKeyVault
import gkx.app.passkey.PasskeyInbox
import gkx.app.passkey.PasskeyInboxFiles
import kotlinx.coroutines.CoroutineDispatcher

/**
 * 既定の端末鍵の保管先。iOS は Keychain の仮実装([KeychainDeviceKeyVault]。Secure Enclave は T32)、JVM はメモリ実装
 * ([InMemoryDeviceKeyVault]。再起動で消える)。
 */
internal expect fun platformDeviceKeyVault(): DeviceKeyVault

/** 既定のシークレットキーの保管先。iOS は Keychain([KeychainSecretKeyStore])、JVM はメモリ([InMemorySecretKeyStore])。 */
internal expect fun platformSecretKeyStore(): SecretKeyStore

/** `StateFlow` の購読の口([Watch])がコールバックを呼ぶ先。iOS はメインスレッド、JVM は呼び出し元のスレッド。 */
internal expect val callbackDispatcher: CoroutineDispatcher

/**
 * 解錠中の自動同期([AutoSync])を走らせる先。1 本のスレッドで順に処理できる dispatcher が要る(端末の DB を複数のスレッドから触らない)。
 * iOS はメインスレッド。JVM(開発・テスト用)はメインスレッドが無いので null(自動同期しない。テストは仮想時間の dispatcher を渡す)。
 */
internal expect val autoSyncDispatcher: CoroutineDispatcher?

/** アプリのディレクトリ内の小さなテキストファイル(接続情報 [AccountRecord]、パスキーの受け渡し領域)を読む。無ければ null。 */
internal expect fun readAppFile(path: String): String?

/** 一時ファイルに書いてから置き換える(途中で落ちても古い内容か新しい内容のどちらかが残る)。 */
internal expect fun writeAppFileAtomically(path: String, text: String)

/** ファイルの大きさ(バイト)。無い・分からなければ null。中身は読まない。 */
internal expect fun appFileSize(path: String): Long?

/** ディレクトリの中のファイル名(下の階層は見ない)。ディレクトリが無ければ空。 */
internal expect fun listAppFiles(directory: String): List<String>

/** ファイルを消す。無くてもよい。 */
internal expect fun deleteAppFile(path: String)

/** ディレクトリを作る(あればそのまま)。 */
internal expect fun ensureAppDirectory(path: String)

/** 端末のデータのディレクトリの下の、パスキーの受け渡し領域(ADR-018 (f))。本体と拡張が同じ場所を見る。 */
internal fun passkeyInboxAt(dataDirectory: String): PasskeyInbox {
    val directory = "$dataDirectory/${PasskeyInbox.DIRECTORY_NAME}"
    return PasskeyInbox(object : PasskeyInboxFiles {
        override fun list(): List<String> = listAppFiles(directory)
        override fun read(name: String): String? {
            val path = "$directory/$name"
            // 中身をメモリに載せる前に大きさで断る
            val size = appFileSize(path) ?: return null
            return if (size > PasskeyInbox.MAX_FILE_BYTES) null else readAppFile(path)
        }
        override fun write(name: String, text: String) {
            ensureAppDirectory(directory)
            writeAppFileAtomically("$directory/$name", text)
        }
        override fun delete(name: String) = deleteAppFile("$directory/$name")
    })
}
