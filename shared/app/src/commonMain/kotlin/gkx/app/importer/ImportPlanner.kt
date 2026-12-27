package gkx.app.importer

import gkx.domain.CardExpiry
import gkx.domain.CardNumber
import gkx.domain.CreditCardItem
import gkx.domain.ItemContent
import gkx.domain.ItemSchema
import gkx.domain.withConflictOf
import gkx.domain.withTags
import gkx.domain.LoginItem
import gkx.domain.SecureNoteItem
import gkx.domain.TotpUri

/** 取り込む 1 件(中身は低層の型なので外へは出さない。画面には [ImportPlan.summary] と wiring の `ItemForm` で見せる)。[sources] はこの 1 件にまとめた入力の位置([ImportedItem] の並びの番号。先頭が採用した値の元)。 */
class PlannedItem internal constructor(internal val content: ItemContent, val modifiedAt: Long?, val sources: List<Int>) {
    override fun toString(): String = "PlannedItem(${content.type}, sources=$sources)"
}

/**
 * 重複としてまとめた組。[kept] は残した入力、[dropped] は捨てた入力(どちらも入力の位置)。
 * [passwordsDiffer] は、捨てた側に残した側と違うパスワードがあった(利用者に知らせる)。
 */
class MergedGroup(val kept: Int, val dropped: List<Int>, val passwordsDiffer: Boolean) {
    override fun toString(): String = "MergedGroup(kept=$kept, dropped=$dropped, passwordsDiffer=$passwordsDiffer)"
}

/** すでに保管庫にあるアイテム(取り込みで増やさないための照合用)。[itemId] は案内に使う。 */
internal class ExistingItem(val itemId: String, val content: ItemContent) {
    override fun toString(): String = "ExistingItem($itemId)"
}

/**
 * すでに保管庫にあるので取り込まなかったもの。[sources] は入力の位置、[existingItemId] は保管庫の側。
 * 保管庫の値は上書きしない。[passwordsDiffer] は、取り込み元のパスワードが保管庫と違う(利用者に知らせる)。
 */
class AlreadyPresent(val sources: List<Int>, val existingItemId: String, val passwordsDiffer: Boolean) {
    override fun toString(): String = "AlreadyPresent(sources=$sources, existing=$existingItemId, passwordsDiffer=$passwordsDiffer)"
}

enum class ExclusionReason {
    /** パスキー。サイトでの再登録を案内する。 */
    PASSKEY_NEEDS_REENROLLMENT,

    /** この版が扱わない種類。 */
    UNSUPPORTED_KIND,

    /** 値がアイテムの規則に合わない(長すぎる・カード番号が数字でない・不正な文字など)。 */
    INVALID_VALUE,

    /** 取り込める中身が無い。 */
    EMPTY,
}

/** 取り込まなかったもの。[source] は入力の位置、[label] は案内に出す名前(タイトル。パスキーはサイトとユーザー名)。秘密は入れない。 */
class Exclusion(val source: Int, val reason: ExclusionReason, val label: String, val kind: String) {
    override fun toString(): String = "Exclusion(source=$source, $reason, kind=$kind)"
}

/** 取り込みの計画(まだ何も書いていない)。同じ入力からは同じ計画になる(順序まで)。 */
class ImportPlan(
    val items: List<PlannedItem>,
    val merged: List<MergedGroup>,
    val excluded: List<Exclusion>,
    val inputCount: Int,
    val alreadyPresent: List<AlreadyPresent> = emptyList(),
) {
    /** 確認画面向けの要約。 */
    fun summary(): ImportSummary {
        fun of(reason: ExclusionReason) = excluded.filter { it.reason == reason }
        val unsupported = of(ExclusionReason.UNSUPPORTED_KIND)
        return ImportSummary(
            inputCount = inputCount,
            importCount = items.size,
            mergedCount = merged.sumOf { it.dropped.size },
            mergedWithDifferentPasswords = merged.count { it.passwordsDiffer },
            alreadyPresentCount = alreadyPresent.size,
            alreadyPresentWithDifferentPasswords = alreadyPresent.count { it.passwordsDiffer },
            passkeyLabels = of(ExclusionReason.PASSKEY_NEEDS_REENROLLMENT).map { it.label },
            unsupportedCount = unsupported.size,
            unsupportedKinds = unsupported.map { it.kind }.distinct().sorted(),
            invalidLabels = of(ExclusionReason.INVALID_VALUE).map { it.label },
            emptyCount = of(ExclusionReason.EMPTY).size,
        )
    }

    override fun toString(): String =
        "ImportPlan(items=${items.size}, merged=${merged.size}, excluded=${excluded.size}, alreadyPresent=${alreadyPresent.size}, input=$inputCount)"
}

/**
 * 確認画面に出す計画の要約(件数と、秘密を含まない名前だけ)。
 * [unsupportedKinds] は扱わない種類の名前(重複なし・名前順)、[passkeyLabels] と [invalidLabels] は案内に出す名前(入力の順)。
 */
class ImportSummary(
    val inputCount: Int,
    val importCount: Int,
    val mergedCount: Int,
    val mergedWithDifferentPasswords: Int,
    val alreadyPresentCount: Int,
    val alreadyPresentWithDifferentPasswords: Int,
    val passkeyLabels: List<String>,
    val unsupportedCount: Int,
    val unsupportedKinds: List<String>,
    val invalidLabels: List<String>,
    val emptyCount: Int,
) {
    override fun toString(): String = "ImportSummary(import=$importCount, input=$inputCount)"
}

enum class ImportFailure {
    /** 件数が上限を超えた。 */
    TOO_MANY_ITEMS,

    /** 1 件の中の資格情報が上限を超えた。 */
    TOO_MANY_CREDENTIALS,

    /** 全体の文字数が上限を超えた。 */
    TOO_LARGE,
}

sealed interface ImportPlanResult {
    class Planned(val plan: ImportPlan) : ImportPlanResult
    class Failed(val reason: ImportFailure) : ImportPlanResult
}

/**
 * 取り込みの計画を作る(純粋関数。書き込みは T112)。
 *
 * 変換の規則:
 * - パスワードがある入力はログインにする(パスワードごとに 1 件)。同じ入力のワンタイムコードとメモは、最初のログインに付ける
 * - パスワードが無くワンタイムコードだけの入力は、パスワードが空のログインにする
 * - カードがある入力はカードにする(メモはカードに付ける)
 * - メモだけの入力はセキュアメモにする
 * - パスキーと扱わない種類は取り込まず、[ImportPlan.excluded] に理由つきで入れる(黙って捨てない)
 *
 * 重複まとめ: 同じサイト(URL のホスト。小文字・末尾の `.` を除く)で同じユーザー名のログインを 1 件にする。
 * 残すのは更新が新しい方、同じ(または不明)なら入力の順で先の方。ワンタイムコードとメモは、残す側に無ければ引き継ぐ。
 * ホストが取れない・ユーザー名が空のログインと、ログイン以外は、内容がすべて同じときだけまとめる(別のものを誤ってまとめないため)。
 *
 * 保管庫との照合: すでに保管庫に同じもの(同じサイトとユーザー名のログイン、または内容がすべて同じアイテム)があれば取り込まず、
 * [ImportPlan.alreadyPresent] に入れる。保管庫の値は上書きしない(同じ取り込みを繰り返しても増えない・変わらない)。
 *
 * 上限を超えた入力は全体を失敗にする([ImportFailure])。例外は投げない。
 */
object ImportPlanner {
    const val MAX_ITEMS = 20_000
    const val MAX_CREDENTIALS_PER_ITEM = 64
    const val MAX_TOTAL_CHARS = 64 * 1024 * 1024
    const val FALLBACK_NAME = "(名前なし)"

    fun plan(input: List<ImportedItem>): ImportPlanResult = plan(input, emptyList())

    internal fun plan(input: List<ImportedItem>, existing: List<ExistingItem>): ImportPlanResult {
        if (input.size > MAX_ITEMS) return ImportPlanResult.Failed(ImportFailure.TOO_MANY_ITEMS)
        var chars = 0L
        for (item in input) {
            if (item.credentials.size > MAX_CREDENTIALS_PER_ITEM) return ImportPlanResult.Failed(ImportFailure.TOO_MANY_CREDENTIALS)
            chars += size(item)
            if (chars > MAX_TOTAL_CHARS) return ImportPlanResult.Failed(ImportFailure.TOO_LARGE)
        }

        val excluded = ArrayList<Exclusion>()
        val drafts = ArrayList<PlannedItem>()
        input.forEachIndexed { index, item -> convert(index, item, drafts, excluded) }

        val merged = ArrayList<MergedGroup>()
        val deduped = dedupe(drafts, merged)

        // 保管庫との照合(保管庫の側で先に出たものを相手にする)
        val inVault = LinkedHashMap<String, ExistingItem>()
        for (e in existing) {
            dedupeKey(e.content)?.let { k -> if (k !in inVault) inVault[k] = e }
            exactKey(e.content).let { k -> if (k !in inVault) inVault[k] = e }
        }
        val items = ArrayList<PlannedItem>(deduped.size)
        val present = ArrayList<AlreadyPresent>()
        for (d in deduped) {
            val match = dedupeKey(d.content)?.let { inVault[it] } ?: inVault[exactKey(d.content)]
            if (match == null) {
                items += d
            } else {
                val differ = d.content is LoginItem && match.content is LoginItem && d.content.password != match.content.password
                present += AlreadyPresent(d.sources, match.itemId, differ)
            }
        }
        return ImportPlanResult.Planned(ImportPlan(items, merged, excluded, input.size, present))
    }

    private fun size(item: ImportedItem): Long {
        var n = item.title.length.toLong()
        for (c in item.credentials) {
            n += when (c) {
                is ImportedCredential.Password -> c.username.length + c.password.length + c.urls.sumOf { it.length.toLong() }
                is ImportedCredential.Totp -> c.uriOrSecret.length.toLong()
                is ImportedCredential.Note -> c.text.length.toLong()
                is ImportedCredential.Card -> (c.number.length + c.holder.length + c.expiry.length + c.code.length).toLong()
                is ImportedCredential.Passkey -> (c.relyingParty.length + c.username.length).toLong()
                is ImportedCredential.Unsupported -> c.kind.length.toLong()
            }
        }
        return n
    }

    private fun convert(index: Int, item: ImportedItem, out: MutableList<PlannedItem>, excluded: MutableList<Exclusion>) {
        val title = item.title.trim()
        val passwords = item.credentials.filterIsInstance<ImportedCredential.Password>()
        val totps = item.credentials.filterIsInstance<ImportedCredential.Totp>()
        val cards = item.credentials.filterIsInstance<ImportedCredential.Card>()
        val notes = item.credentials.filterIsInstance<ImportedCredential.Note>().map { it.text }.filter { it.isNotEmpty() }
        val note = notes.joinToString("\n\n").ifEmpty { null }

        for (c in item.credentials) {
            when (c) {
                is ImportedCredential.Passkey -> excluded += Exclusion(
                    index, ExclusionReason.PASSKEY_NEEDS_REENROLLMENT,
                    label(listOf(c.relyingParty.trim(), c.username.trim()).filter { it.isNotEmpty() }.joinToString(" / ").ifEmpty { title }), "passkey",
                )
                is ImportedCredential.Unsupported -> excluded += Exclusion(index, ExclusionReason.UNSUPPORTED_KIND, label(title), c.kind.take(MAX_KIND))
                else -> {}
            }
        }

        val produced = ArrayList<ItemContent>()
        var invalid = false
        fun add(content: ItemContent) {
            if (ItemSchema.validate(content).isEmpty()) produced += content else invalid = true
        }

        // ワンタイムコードの設定は、読めるものの先頭を使う(読めないものは値の不正として報告する)
        val totp = totps.firstNotNullOfOrNull { TotpUri.normalize(it.uriOrSecret) }
        if (totps.isNotEmpty() && totp == null) invalid = true

        var noteUsed = false
        passwords.forEachIndexed { i, p ->
            val url = p.urls.firstOrNull { it.isNotBlank() }?.trim()
            val name = title.ifEmpty { url?.let(::hostOf) ?: p.username.trim() }.ifEmpty { FALLBACK_NAME }
            add(LoginItem(name, p.username, p.password, url, if (i == 0) note else null, if (i == 0) totp else null))
            if (i == 0) noteUsed = note != null
        }
        if (passwords.isEmpty() && totp != null) {
            add(LoginItem(title.ifEmpty { FALLBACK_NAME }, "", "", null, note, totp))
            noteUsed = note != null
        }
        cards.forEachIndexed { i, c ->
            val number = CardNumber.normalize(c.number)
            val expiry = c.expiry.trim().ifEmpty { null }?.let { CardExpiry.normalize(it) ?: it }
            if (number == null) {
                invalid = true
            } else {
                val useNote = i == 0 && !noteUsed
                add(CreditCardItem(title.ifEmpty { FALLBACK_NAME }, number, expiry, c.holder.trim().ifEmpty { null }, c.code.trim().ifEmpty { null }, if (useNote) note else null))
                if (useNote) noteUsed = note != null
            }
        }
        if (!noteUsed && note != null && passwords.isEmpty() && cards.isEmpty() && totp == null) {
            add(SecureNoteItem(title.ifEmpty { FALLBACK_NAME }, note))
        }

        for (content in produced) out += PlannedItem(content, item.modifiedAt, listOf(index))
        if (invalid) excluded += Exclusion(index, ExclusionReason.INVALID_VALUE, label(title), "")
        val nothing = produced.isEmpty() && !invalid &&
            item.credentials.none { it is ImportedCredential.Passkey || it is ImportedCredential.Unsupported }
        if (nothing) excluded += Exclusion(index, ExclusionReason.EMPTY, label(title), "")
    }

    private fun dedupe(drafts: List<PlannedItem>, merged: MutableList<MergedGroup>): List<PlannedItem> {
        // キーごとに、入力の順で最初に出た位置へまとめる(出力の順は、各組で最初に出た入力の順)
        val slots = LinkedHashMap<String, MutableList<PlannedItem>>()
        val order = ArrayList<Any>() // PlannedItem(まとめない)か String(キー)
        for (d in drafts) {
            val key = dedupeKey(d.content) ?: exactKey(d.content)
            run {
                val list = slots[key]
                if (list == null) {
                    slots[key] = mutableListOf(d)
                    order += key
                } else {
                    list += d
                }
            }
        }
        val out = ArrayList<PlannedItem>(order.size)
        for (o in order) {
            if (o is PlannedItem) {
                out += o
                continue
            }
            val group = slots.getValue(o as String)
            if (group.size == 1) {
                out += group[0]
                continue
            }
            // 新しい方を残す。更新が同じ・不明なら入力の順で先(安定な整列なので順は保たれる)
            val ranked = group.sortedByDescending { it.modifiedAt ?: Long.MIN_VALUE }
            val winner = ranked[0]
            var content = winner.content
            var differ = false
            if (content is LoginItem) {
                var login: LoginItem = content
                for (other in ranked.drop(1)) {
                    val o2 = other.content as? LoginItem ?: continue
                    if (o2.password != login.password) differ = true
                    login = login.copy(notes = login.notes ?: o2.notes, totp = login.totp ?: o2.totp)
                }
                // 引き継いだ結果が規則に合わなくなることは無い(どちらも検証済みの値)が、念のため確かめる
                if (ItemSchema.validate(login).isEmpty()) content = login
            }
            val sources = ranked.flatMap { it.sources }
            out += PlannedItem(content, winner.modifiedAt, sources)
            merged += MergedGroup(winner.sources[0], ranked.drop(1).flatMap { it.sources }, differ)
        }
        return out
    }

    /** 内容がすべて同じものをまとめるキー(直列化した保存値。決定論的)。サイトとユーザー名のキーとは接頭辞で分ける。 */
    private fun exactKey(content: ItemContent): String = "=" + ItemSchema.encode(content.withTags(emptyList()).withConflictOf(null)).decodeToString() // 分類(タグ・衝突の印)は内容の同一に数えない

    /** まとめるキー(ログインで、ホストとユーザー名の両方があるときだけ)。 */
    private fun dedupeKey(content: ItemContent): String? {
        if (content !is LoginItem || content.username.isEmpty()) return null
        val host = content.url?.let(::hostOf) ?: return null
        return "@" + host + "\u0000" + content.username
    }

    /**
     * URL のホスト(小文字・末尾の `.` を除く)。スキームが無ければホストから始まるとみなす。取れなければ null。
     * 照合のための比較用で、接続先の検証には使わない。
     */
    internal fun hostOf(url: String): String? {
        var s = url.trim()
        val scheme = s.indexOf("://")
        if (scheme >= 0) s = s.substring(scheme + 3)
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.substringAfterLast('@')
        if (s.startsWith("[")) {
            s = s.substringBefore(']') + "]" // IPv6
        } else {
            s = s.substringBefore(':')
        }
        s = s.lowercase().trimEnd('.')
        return s.takeIf { it.isNotEmpty() && it.none { c -> c.isWhitespace() } }
    }

    private const val MAX_LABEL = 120
    private const val MAX_KIND = 64

    private fun label(text: String): String = text.take(MAX_LABEL).ifEmpty { FALLBACK_NAME }
}
