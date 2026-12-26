package gkx.crypto

import java.text.Normalizer

internal actual fun normalizeNfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)
