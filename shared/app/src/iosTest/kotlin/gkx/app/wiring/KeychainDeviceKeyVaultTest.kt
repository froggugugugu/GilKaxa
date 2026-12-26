package gkx.app.wiring

import gkx.crypto.Signer
import platform.Foundation.NSUUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * **仮の実装**(M1 の実機検証前の暫定。Secure Enclave は使わない。T32 で置き換える)の [KeychainDeviceKeyVault] の確認。
 * 確かめること: 保存した鍵で署名でき、公開鍵で検証できる・別のインスタンス(= 再起動)からも同じ鍵を使える・消せる。
 * 保護の強さ(Secure Enclave・生体)はここでは確かめない(T32 の実機検証の範囲)。
 *
 * Kotlin/Native のテストはアプリを持たない実行ファイルとして simctl で起動され、Keychain が使えない(`errSecNotAvailable` = -25291)。
 * その場合はここでは確かめず、アプリをホストにした Swift のテスト(apps/ios/Tests/AppFactoryBridgeTests.swift)で確かめる。
 */
class KeychainDeviceKeyVaultTest {
    private val service = "app.gilkaxa.test." + NSUUID().UUIDString

    @Test
    fun storesSignsAndRemovesProvisionalKey() {
        val vault = KeychainDeviceKeyVault(service)
        val deviceId = NSUUID().UUIDString.lowercase()
        val present = try {
            vault.contains(deviceId)
        } catch (e: IllegalStateException) {
            if (e.message?.contains("OSStatus $ERR_SEC_NOT_AVAILABLE") == true) {
                println("KeychainDeviceKeyVaultTest: Keychain を使えない実行環境(ホストのアプリ無し)。Swift のテストで確かめる")
                return
            }
            throw e
        }
        assertFalse(present)
        val pk = vault.createKey(deviceId)
        try {
            assertTrue(vault.contains(deviceId))
            assertFailsWith<IllegalStateException> { vault.createKey(deviceId) }
            val msg = "hello".encodeToByteArray()
            assertTrue(Signer.verify(vault.sign(deviceId, msg), msg, pk))

            // 再起動の代わりに別のインスタンスで読む
            val again = KeychainDeviceKeyVault(service)
            val sig = again.sign(deviceId, msg)
            assertTrue(Signer.verify(sig, msg, pk))
            assertContentEquals(vault.sign(deviceId, msg), sig) // Ed25519 は決定論的
        } finally {
            vault.remove(deviceId)
        }
        assertFalse(vault.contains(deviceId))
        vault.remove(deviceId) // 無くても失敗しない
    }
}

private const val ERR_SEC_NOT_AVAILABLE = -25291
