package gkx.app.importer

import gkx.domain.TotpUri

/**
 * 取り込みの中立モデル。取り込み元の形(iOS の資格情報の受け渡しが渡す OS の型、将来のファイル形式)に依らない単純な値。
 * 橋渡し側(iOS は Swift)が取り込み元の型をここへ写し、変換・重複まとめ・除外の判断は [ImportPlanner] だけが行う。
 * どの型も `toString` は中身を出さない(ログ混入の防止)。
 */
class ImportedItem(
    val title: String,
    /** 取り込み元での最終更新(Unix 秒)。分からなければ null。重複まとめで新しい方を残すのに使う。 */
    val modifiedAt: Long?,
    val credentials: List<ImportedCredential>,
) {
    override fun toString(): String = "ImportedItem(<redacted>, ${credentials.size} credentials)"
}

sealed interface ImportedCredential {
    /** ユーザー名とパスワード。[urls] は使えるサイト(先頭を保存する URL にする)。 */
    class Password(val username: String, val password: String, val urls: List<String>) : ImportedCredential {
        override fun toString(): String = "Password(<redacted>)"
    }

    /** ワンタイムコードの設定。`otpauth://` の文字列か、Base32 の設定キー。 */
    class Totp(val uriOrSecret: String) : ImportedCredential {
        /** 取り込み元が部品で渡すとき(iOS の受け渡しは秘密のバイト列・アルゴリズム名・桁数・周期)。読めない組み合わせは計画で値の不正になる。 */
        constructor(secret: ByteArray, algorithmName: String, digits: Int, periodSeconds: Int) :
            this(TotpUri.build(secret, algorithmName, digits, periodSeconds))

        override fun toString(): String = "Totp(<redacted>)"
    }

    class Note(val text: String) : ImportedCredential {
        override fun toString(): String = "Note(<redacted>)"
    }

    /** カード。[number] は区切り付きでもよい。[expiry] は `YYYY-MM` か `MM/YY`(空は「無し」)。 */
    class Card(val number: String, val holder: String, val expiry: String, val code: String) : ImportedCredential {
        override fun toString(): String = "Card(<redacted>)"
    }

    /** パスキー。秘密鍵は受け取らない(取り込まずに、サイトでの再登録を案内する。計画 §13)。 */
    class Passkey(val relyingParty: String, val username: String) : ImportedCredential {
        override fun toString(): String = "Passkey(<redacted>)"
    }

    /** この版が扱わない種類。[kind] は取り込み元での種類の名前(件数の報告に使う)。 */
    class Unsupported(val kind: String) : ImportedCredential {
        override fun toString(): String = "Unsupported($kind)"
    }
}
