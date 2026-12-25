package gkx.app.search

import gkx.app.vault.ItemView
import gkx.domain.CreditCardItem
import gkx.domain.ItemContent
import gkx.domain.LoginItem
import gkx.domain.PasskeyItem
import gkx.domain.SecureNoteItem
import gkx.domain.TagPath

/**
 * タグの木の 1 つの節(FR-026)。[path] は正規形のタグ(`銀行/メイン`)、[name] は最後の段(`メイン`)、[depth] は 0 始まりの深さ。
 * [count] はこのタグか、その下のタグが付いたアイテムの数(同じアイテムは 1 回)。[children] は名前の昇順。
 * 下のタグしか使われていない親(`銀行/メイン` だけがあるときの `銀行`)も節になる。
 */
class TagNode(val path: String, val name: String, val depth: Int, val count: Int, val children: List<TagNode>) {
    override fun toString(): String = "TagNode($depth, $count)"
}

/** 検索の 1 件。[score] は大きいほど上(同点は名前・アイテム ID の順)。 */
class SearchHit(val item: ItemView, val score: Int)

/**
 * 端末の中の検索の索引(FR-026)。解錠中の一覧から作り、メモリの中だけに置く(保存しない。サーバーに問い合わせない)。
 * 対象はアイテム名・URL・ユーザー名・タグだけ(パスワード・メモ・カード番号などの秘密は索引に入れない)。
 * 同じ入力からは同じ順の結果を返す。`toString` は中身を出さない。
 */
class ItemSearchIndex(items: List<ItemView>) {
    private class Entry(val item: ItemView, val name: String, val fields: List<String>, val tags: List<String>)

    private val entries: List<Entry> = items.mapNotNull { v ->
        val c = v.content ?: return@mapNotNull null
        Entry(v, SearchText.fold(c.name), (others(c) + c.tags).map(SearchText::fold), c.tags)
    }.sortedWith(compareBy({ it.name }, { it.item.vaultId }, { it.item.itemId }))

    val size: Int get() = entries.size

    /** タグの木(最上位のタグの一覧。名前の昇順)。 */
    val tagTree: List<TagNode> by lazy { buildTree(null, 0) }

    /** 使われているタグ(正規形。昇順)。入力の候補に使う。 */
    val allTags: List<String> get() = entries.flatMap { it.tags }.distinct().sorted()

    /**
     * 検索する。[query] は空白で区切った語のすべてに当たるものだけを返す(語ごとに、名前・URL・ユーザー名・タグのどれかに当たればよい)。
     * 当たり方は、部分一致(先頭からの一致・名前での一致を上に)と、文字が順に現れるあいまい一致(3 文字以上の語だけ。下に)。
     * 大文字小文字・全角英数・ひらがなとカタカナは区別しない。[query] が空なら全件(名前順)。
     * [tag] が空でなければ、そのタグかその下のタグが付いたものに絞る。
     */
    fun search(query: String, tag: String): List<SearchHit> {
        val terms = SearchText.fold(query).split(' ').filter { it.isNotEmpty() }
        val filter = if (tag.isBlank()) null else TagPath.normalize(tag) ?: return emptyList()
        return entries.mapNotNull { e ->
            if (filter != null && e.tags.none { TagPath.isUnder(it, filter) }) return@mapNotNull null
            var total = 0
            for (t in terms) {
                val s = score(e, t)
                if (s == 0) return@mapNotNull null
                total += s
            }
            SearchHit(e.item, total)
        }.sortedByDescending { it.score } // 安定な整列: 同点は entries の順(名前・保管庫・ID)
    }

    /** [search] の結果のアイテムだけ。 */
    fun items(query: String, tag: String): List<ItemView> = search(query, tag).map { it.item }

    private fun score(e: Entry, term: String): Int {
        var best = SearchText.match(e.name, term).let { if (it > 0) it + NAME_BONUS else 0 }
        for (f in e.fields) best = maxOf(best, SearchText.match(f, term))
        return best
    }

    private fun buildTree(parent: String?, depth: Int): List<TagNode> {
        val prefix = if (parent == null) "" else parent + TagPath.SEPARATOR
        val names = entries.flatMap { it.tags }.filter { it.startsWith(prefix) }
            .map { it.substring(prefix.length).substringBefore(TagPath.SEPARATOR) }.distinct().sorted()
        return names.map { name ->
            val path = prefix + name
            TagNode(path, name, depth, entries.count { e -> e.tags.any { TagPath.isUnder(it, path) } }, buildTree(path, depth + 1))
        }
    }

    override fun toString(): String = "ItemSearchIndex($size)"

    private companion object {
        const val NAME_BONUS = 10

        /** 名前のほかに検索の対象にする項目(秘密は入れない)。 */
        fun others(c: ItemContent): List<String> = when (c) {
            is LoginItem -> listOfNotNull(c.url, c.username)
            is PasskeyItem -> listOf(c.relyingParty, c.username)
            is SecureNoteItem -> emptyList()
            is CreditCardItem -> emptyList()
        }
    }
}

/** 検索の文字のそろえ方と当たり方(純粋関数)。 */
internal object SearchText {
    /** 比較用の形: 小文字、全角英数 → 半角、カタカナ → ひらがな、空白の連なり(全角の空白も)→ 半角の空白 1 つ。 */
    fun fold(s: String): String {
        val sb = StringBuilder(s.length)
        var space = true // 先頭の空白を落とす
        for (ch in s) {
            val c = when (ch) {
                in '\uFF01'..'\uFF5E' -> (ch - 0xFEE0) // 全角の英数・記号
                in '\u30A1'..'\u30F6' -> (ch - 0x60) // カタカナ → ひらがな
                '\u3000' -> ' '
                else -> ch
            }
            if (c.isWhitespace()) {
                if (!space) sb.append(' ')
                space = true
            } else {
                sb.append(c.lowercaseChar())
                space = false
            }
        }
        return sb.toString().trimEnd()
    }

    /** [field] に [term] が当たる強さ(どちらも [fold] 済み)。0 = 当たらない、先頭からの一致 > 途中の一致 > あいまい一致。 */
    fun match(field: String, term: String): Int = when {
        term.isEmpty() || field.isEmpty() -> 0
        field.startsWith(term) -> 100
        // 語の先頭(区切りの直後)からの一致は、途中の一致より上
        field.contains(term) -> if (wordStart(field, term)) 80 else 60
        term.length >= FUZZY_MIN && isSubsequence(field, term) -> 20
        else -> 0
    }

    const val FUZZY_MIN = 3

    private fun wordStart(field: String, term: String): Boolean {
        var i = field.indexOf(term)
        while (i >= 0) {
            if (i == 0 || !field[i - 1].isLetterOrDigit()) return true
            i = field.indexOf(term, i + 1)
        }
        return false
    }

    private fun isSubsequence(field: String, term: String): Boolean {
        var j = 0
        for (c in field) {
            if (c == term[j] && ++j == term.length) return true
        }
        return false
    }
}
