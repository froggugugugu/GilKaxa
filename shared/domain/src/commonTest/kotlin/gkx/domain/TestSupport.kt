package gkx.domain

import gkx.crypto.RandomSource

/** protocol/vectors の JSON(Json.parse の結果)から値を取り出す小さなヘルパ。 */
internal class J(val raw: JsonValue?) {
    operator fun get(k: String): J = J((raw as JsonObject).fields[k])
    val str: String get() = (raw as JsonString).value
    val long: Long get() = (raw as JsonNumber).raw.toLong()
    val bool: Boolean get() = (raw as JsonBool).value
    val list: List<J> get() = (raw as JsonArray).items.map { J(it) }
    val bytes: ByteArray get() = hex(str)
    fun has(k: String) = (raw as JsonObject).fields.containsKey(k)
}

internal fun hex(s: String): ByteArray =
    ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

internal fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

internal fun vectors(file: String): List<J> = J(Json.parse(file))["vectors"].list

/** 与えたバイト列を順に返す乱数(ノンス等を固定する決定論テスト用)。 */
internal class FixedRandom(vararg chunks: ByteArray) : RandomSource {
    private val queue = chunks.toMutableList()
    override fun nextBytes(size: Int): ByteArray {
        check(queue.isNotEmpty()) { "FixedRandom が空" }
        val b = queue.removeAt(0)
        check(b.size == size) { "要求 $size バイトに対し固定値は ${b.size} バイト" }
        return b
    }
}

/** 連番から作る決定論的な乱数(何度でも呼べる)。 */
internal class CounterRandom(private var n: Int = 1) : RandomSource {
    override fun nextBytes(size: Int): ByteArray = ByteArray(size) { (n++ * 7 + it).toByte() }
}

internal const val VAULT_A = "d4ce0595-6bdf-46cc-9a09-ac0442dd6789"
internal const val VAULT_B = "0a0b0c0d-0000-4000-8000-000000000001"
internal const val ITEM_1 = "8791b126-7738-4d3b-8cf3-ec38a64a9a18"
internal const val ITEM_2 = "11111111-2222-4333-8444-555555555555"
