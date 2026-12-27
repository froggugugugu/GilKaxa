package gkx.crypto

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** SHOULD-3: パス未指定でシステムの libsodium を読んだとき、版が違えば失敗する。 */
class SodiumVersionCheckTest {
    @Test
    fun systemLibraryWithUnexpectedVersionIsRejected() {
        for (v in listOf("1.0.18", "1.0.21", "1.0.22-RELEASE", "1.0.220", "", null)) {
            assertFailsWith<IllegalStateException>("version=$v") { checkSodiumVersion(explicitPath = null, actualVersion = v) }
        }
    }

    @Test
    fun systemLibraryWithExpectedVersionIsAccepted() {
        checkSodiumVersion(explicitPath = null, actualVersion = EXPECTED_SODIUM_VERSION)
    }

    @Test
    fun explicitPathSkipsTheVersionCheck() {
        checkSodiumVersion(explicitPath = "/opt/custom/libsodium.so", actualVersion = "1.0.18")
    }

    /** テストの設定(gkx.sodium.path)で読み込めること。 */
    @Test
    fun testConfigurationLoadsViaExplicitPath() {
        assertNotNull(System.getProperty("gkx.sodium.path"))
        Sodium.init()
    }
}
