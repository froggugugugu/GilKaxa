package gkx.app.vault

import gkx.crypto.SystemRandom
import gkx.domain.KeyHierarchy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 保管庫の情報(名前・色・アイコン)の読み書き(FR-021 の 1 つ目)。 */
class VaultMetaTest {
    private val keys = KeyHierarchy()
    private val vaultId = "11111111-2222-4333-8444-555555555555"

    private fun sealed(json: String, block: (VaultMetaContent?) -> Unit) {
        val vk = keys.newVaultKey()
        block(VaultMeta.open(vk, vaultId, VaultMeta.sealPlain(vk, vaultId, json.encodeToByteArray(), SystemRandom)))
    }

    @Test
    fun colorAndIconRoundTripAndAreOmittedWhenNotChosen() {
        val vk = keys.newVaultKey()
        val styled = assertNotNull(VaultMeta.open(vk, vaultId, VaultMeta.seal(vk, vaultId, "家計", SystemRandom, "green", "money")))
        assertEquals(Triple("家計", "green", "money"), Triple(styled.name, styled.color, styled.icon))
        val plain = assertNotNull(VaultMeta.openPlain(vk, vaultId, VaultMeta.seal(vk, vaultId, "家計", SystemRandom)))
        assertEquals("{\"name\":\"家計\"}", plain.decodeToString(), "選ばなければ、今までと同じ形")
        assertEquals("家計", VaultMeta.openName(vk, vaultId, VaultMeta.seal(vk, vaultId, "家計", SystemRandom, "green", "money")))
    }

    @Test
    fun oldShapeUnknownValuesAndWrongTypesReadAsNotChosen() {
        sealed("{\"name\":\"古い\"}") { assertEquals(Triple("古い", null, null), it?.let { m -> Triple(m.name, m.color, m.icon) }) }
        sealed("{\"name\":\"未知\",\"color\":\"ultraviolet\",\"icon\":\"rocket\"}") { assertEquals(Triple("未知", null, null), it?.let { m -> Triple(m.name, m.color, m.icon) }) }
        sealed("{\"name\":\"型\",\"color\":7,\"icon\":null,\"later\":{\"x\":[1]}}") { assertEquals(Triple("型", null, null), it?.let { m -> Triple(m.name, m.color, m.icon) }) }
        sealed("{\"name\":\"片方\",\"color\":\"blue\",\"icon\":\"rocket\"}") { assertEquals(Triple("片方", "blue", null), it?.let { m -> Triple(m.name, m.color, m.icon) }) }
        // 名前を読めない形は、今までどおり開けない扱い
        sealed("{\"color\":\"blue\"}") { assertNull(it) }
        sealed("[]") { assertNull(it) }
    }

    @Test
    fun rekeyingCopiesThePlaintextSoUnknownKeysSurvive() {
        val old = keys.newVaultKey()
        val new = keys.newVaultKey()
        val json = "{\"name\":\"家計\",\"color\":\"teal\",\"icon\":\"home\",\"later\":{\"x\":[1,2]},\"shade\":\"dark\"}"
        val before = VaultMeta.sealPlain(old, vaultId, json.encodeToByteArray(), SystemRandom)
        val plain = assertNotNull(VaultMeta.openPlain(old, vaultId, before))
        val after = VaultMeta.sealPlain(new, vaultId, plain, SystemRandom)
        assertNull(VaultMeta.open(old, vaultId, after), "古い鍵では開けない")
        assertContentEquals(json.encodeToByteArray(), VaultMeta.openPlain(new, vaultId, after), "知らないキーも落とさない")
        val m = assertNotNull(VaultMeta.open(new, vaultId, after))
        assertEquals(Triple("家計", "teal", "home"), Triple(m.name, m.color, m.icon))
        assertNull(VaultMeta.openPlain(new, vaultId, VaultMeta.sealPlain(new, vaultId, "{}".encodeToByteArray(), SystemRandom)), "名前の無い情報は引き継がない")
    }

    @Test
    fun choicesAreStableIds() {
        assertEquals(10, VaultAppearance.colors.size)
        assertEquals(10, VaultAppearance.icons.size)
        assertEquals(VaultAppearance.colors.size, VaultAppearance.colors.toSet().size)
        assertEquals(VaultAppearance.icons.size, VaultAppearance.icons.toSet().size)
        assertTrue((VaultAppearance.colors + VaultAppearance.icons).all { id -> id.isNotEmpty() && id.all { it in 'a'..'z' } })
        // 保存済みの値なので、消したり綴りを変えたりしない(足すのは末尾に)
        assertEquals(listOf("red", "orange", "yellow", "green", "teal", "blue", "indigo", "purple", "pink", "brown"), VaultAppearance.colors)
        assertEquals(listOf("home", "money", "shopping", "school", "work", "travel", "health", "subscription", "family", "key"), VaultAppearance.icons)
    }
}
