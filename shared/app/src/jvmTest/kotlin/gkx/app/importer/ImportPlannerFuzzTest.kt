package gkx.app.importer

import gkx.domain.ItemSchema
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 壊れた入力 1 万件(種は固定)で、例外を投げずに計画か失敗を返すこと。取り込む値はすべてアイテムの規則に合うこと。 */
class ImportPlannerFuzzTest {
    private val pieces = listOf(
        "", " ", "a", "hanako", "https://bank.example/login", "bank.example", "HTTP://[::1", "://", "@", "otpauth://totp/?secret=GEZDGNBVGY3TQOJQ",
        "otpauth://totp/?secret=", "GEZDGNBVGY3TQOJQ", "4111 1111 1111 1111", "4111", "07/31", "13/99", "2031-07", "123", "\uD800", "\uDFFF\uD800",
        "\u0000", "\n", "例え.jp", "%", "%zz", "🙂", "x".repeat(5000), "9".repeat(40), "a.".repeat(300),
    )

    private fun Random.text(): String = when (nextInt(6)) {
        0 -> pieces[nextInt(pieces.size)]
        1 -> pieces[nextInt(pieces.size)] + pieces[nextInt(pieces.size)]
        2 -> String(CharArray(nextInt(0, 40)) { nextInt(0, 0x10000).toChar() })
        3 -> pieces[nextInt(pieces.size)].let { s -> if (s.isEmpty()) s else s.substring(0, nextInt(s.length)) + "\uD83D" + s.substring(nextInt(s.length)) }
        4 -> "x".repeat(nextInt(0, 200_000))
        else -> nextLong().toString()
    }

    private fun Random.credential(): ImportedCredential = when (nextInt(6)) {
        0 -> ImportedCredential.Password(text(), text(), List(nextInt(0, 4)) { text() })
        1 -> ImportedCredential.Totp(text())
        2 -> ImportedCredential.Note(text())
        3 -> ImportedCredential.Card(text(), text(), text(), text())
        4 -> ImportedCredential.Passkey(text(), text())
        else -> ImportedCredential.Unsupported(text())
    }

    @Test
    fun mutatedInputsNeverThrow() {
        val random = Random(20261206)
        var planned = 0
        var failed = 0
        repeat(10_000) {
            val input = List(random.nextInt(0, 6)) {
                ImportedItem(random.text(), if (random.nextBoolean()) random.nextLong() else null, List(random.nextInt(0, if (random.nextInt(50) == 0) 80 else 5)) { random.credential() })
            }
            when (val r = ImportPlanner.plan(input)) {
                is ImportPlanResult.Planned -> {
                    planned++
                    assertEquals(input.size, r.plan.inputCount)
                    for (i in r.plan.items) {
                        assertTrue(ItemSchema.validate(i.content).isEmpty())
                        ItemSchema.encode(i.content) // 直列化できる
                        assertTrue(i.sources.all { s -> s in input.indices })
                    }
                    assertTrue(r.plan.excluded.all { e -> e.source in input.indices })
                }
                is ImportPlanResult.Failed -> failed++
            }
        }
        assertEquals(10_000, planned + failed)
        assertTrue(planned > 9_000, "ほとんどは計画になる(planned=$planned)")
        assertTrue(failed > 0, "上限の失敗も踏んでいる(failed=$failed)")
    }
}
