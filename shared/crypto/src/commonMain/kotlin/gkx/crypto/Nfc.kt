package gkx.crypto

/** Unicode NFC 正規化(JVM = java.text.Normalizer、iOS = NSString)。パスワード正規化(付録 A.3)だけが使う。 */
internal expect fun normalizeNfc(s: String): String
