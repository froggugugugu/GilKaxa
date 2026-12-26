package gkx.crypto

/**
 * OS 標準の P-256(ADR-005。libsodium は P-256 を持たない)。iOS は Security フレームワーク、JVM は JCA。自前実装はしない。
 * 秘密鍵は X9.63 の並び(`04 || X || Y || K` の 97 バイト)で受け渡す。ゼロ化は呼び出し側([P256])。
 */
internal expect object OsP256 {
    /** 新しい鍵のペア。戻り値は `04 || X || Y || K`(97 バイト)。 */
    fun generate(): ByteArray

    /**
     * ES256(ECDSA P-256 + SHA-256)の署名。戻り値は DER(`SEQUENCE { r, s }`)。
     * OS が鍵を読めない・その鍵で署名できない(秘密の値が 0 や位数以上など)は null(JVM と iOS で同じ扱いにする)。
     */
    fun sign(x963PrivateKey: ByteArray, message: ByteArray): ByteArray?

    /** [signature] は DER。形式が違う・鍵が読めない・検証に通らないはすべて false。 */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}

/**
 * パスキーの鍵と署名(ES256。ADR-019)。秘密鍵は PKCS#8 の DER(公開鍵つき)で受け渡す。
 * ここでするのは DER の並びの読み書きだけで、曲線の計算は OS([OsP256])が行う。
 */
object P256 {
    /** GilKaxa が作る PKCS#8 の長さ(RFC 5915 の ECPrivateKey を RFC 5958 で包んだ形。公開鍵つき)。 */
    const val PKCS8_SIZE = 138

    /** 公開鍵(非圧縮の点 `04 || X || Y`)の長さ。 */
    const val PUBLIC_KEY_SIZE = 65

    /** 受け入れる PKCS#8 の上限(アイテムの上限と同じ)。 */
    const val MAX_PKCS8_SIZE = 512

    private const val SCALAR_SIZE = 32
    private const val X963_PRIVATE_SIZE = PUBLIC_KEY_SIZE + SCALAR_SIZE
    private const val UNCOMPRESSED: Byte = 0x04
    private val CONSISTENCY_MESSAGE = "GKX-PASSKEY-KEYCHECK-v1".encodeToByteArray()

    // AlgorithmIdentifier の中身 { id-ecPublicKey(1.2.840.10045.2.1), prime256v1(1.2.840.10045.3.1.7) }
    private val ALGORITHM = byteArrayOf(
        0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01,
        0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07,
    )
    private val CURVE_OID = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07)

    // 138 バイトの形の固定部分: [HEAD] K(32) [MIDDLE] 04 || X || Y(65)
    private val HEAD = byteArrayOf(0x30, 0x81.toByte(), 0x87.toByte(), 0x02, 0x01, 0x00, 0x30, 0x13) + ALGORITHM +
        byteArrayOf(0x04, 0x6D, 0x30, 0x6B, 0x02, 0x01, 0x01, 0x04, 0x20)
    private val MIDDLE = byteArrayOf(0xA1.toByte(), 0x44, 0x03, 0x42, 0x00)

    /**
     * 保存・署名に使える PKCS#8 か(ADR-019 (b))。形だけを見る(鍵の値が正しいかは署名のときに OS が確かめる)。
     * 通すのは、版 0・P-256 の識別子・32 バイトの秘密の値・**公開鍵つき**の ECPrivateKey を包んだもの。
     * 公開鍵の無い形(67 バイト)、包んでいない形(SEC1・生の 32 バイト)、末尾の余分・欠けは通さない。
     */
    fun isAcceptablePkcs8(der: ByteArray): Boolean = layout(der) != null

    /** 新しい鍵を OS に作らせ、公開鍵つきの PKCS#8([PKCS8_SIZE] バイト)にして返す。使い終わったら呼び出し側がゼロ化する。 */
    fun generatePkcs8(): ByteArray {
        val raw = OsP256.generate()
        try {
            check(raw.size == X963_PRIVATE_SIZE && raw[0] == UNCOMPRESSED) { "OS の鍵の形が想定と違う" }
            val out = ByteArray(PKCS8_SIZE)
            HEAD.copyInto(out, 0)
            raw.copyInto(out, HEAD.size, PUBLIC_KEY_SIZE, X963_PRIVATE_SIZE)
            MIDDLE.copyInto(out, HEAD.size + SCALAR_SIZE)
            raw.copyInto(out, HEAD.size + SCALAR_SIZE + MIDDLE.size, 0, PUBLIC_KEY_SIZE)
            return out
        } finally {
            Wipe.wipe(raw)
        }
    }

    /** PKCS#8 に入っている公開鍵(`04 || X || Y`)。[isAcceptablePkcs8] に通らなければ [IllegalArgumentException]。 */
    fun publicKey(pkcs8: ByteArray): ByteArray {
        val l = requireNotNull(layout(pkcs8)) { "P-256 の PKCS#8(公開鍵つき)でない" }
        return pkcs8.copyOfRange(l.publicKey, l.publicKey + PUBLIC_KEY_SIZE)
    }

    /**
     * 入っている公開鍵が秘密の値と対になっているか(形の検査 [isAcceptablePkcs8] に加えて、OS で実際に確かめる)。
     * 固定のメッセージに署名し、入っている公開鍵で検証する。形が不正・OS が鍵を読めない・検証に通らないはすべて false(例外を投げない)。
     * 署名を 1 回走らせるので、公開鍵を外へ出す前(登録応答)や取り込みのときにだけ使う。
     */
    fun isConsistentPkcs8(pkcs8: ByteArray): Boolean = try {
        sign(pkcs8, CONSISTENCY_MESSAGE)
        true
    } catch (e: IllegalArgumentException) {
        false
    } catch (e: IllegalStateException) {
        false
    }

    /**
     * ES256 で署名する。戻り値は DER(WebAuthn の形式。ADR-019 (f))。乱数の k を使うので、同じ入力でも毎回違う値になる。
     * [pkcs8] は書き換えない(ゼロ化は呼び出し側)。途中で作る秘密鍵の写しはここでゼロ化する。
     * 署名は、入っている公開鍵で検証できたものだけを返す。次はどれも [IllegalArgumentException](JVM と iOS で同じ):
     * [isAcceptablePkcs8] に通らない、OS が鍵を読めない・署名できない(秘密の値が 0 や位数以上)、公開鍵が秘密の値と対でない。
     */
    fun sign(pkcs8: ByteArray, message: ByteArray): ByteArray {
        val l = requireNotNull(layout(pkcs8)) { "P-256 の PKCS#8(公開鍵つき)でない" }
        val raw = ByteArray(X963_PRIVATE_SIZE)
        try {
            pkcs8.copyInto(raw, 0, l.publicKey, l.publicKey + PUBLIC_KEY_SIZE)
            pkcs8.copyInto(raw, PUBLIC_KEY_SIZE, l.scalar, l.scalar + SCALAR_SIZE)
            val signature = requireNotNull(OsP256.sign(raw, message)) { "P-256 の鍵として使えない" }
            require(OsP256.verify(raw.copyOf(PUBLIC_KEY_SIZE), message, signature)) { "公開鍵が秘密鍵と対になっていない" }
            return signature
        } finally {
            Wipe.wipe(raw)
        }
    }

    /** ES256 の署名(DER)を検証する。[publicKey] は `04 || X || Y`。DER でない署名(`r || s` の 64 バイトなど)は false。 */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != PUBLIC_KEY_SIZE || publicKey[0] != UNCOMPRESSED || signature.isEmpty()) return false
        return OsP256.verify(publicKey, message, signature)
    }

    /** 秘密の値と公開鍵(04 から)の位置。 */
    private class Layout(val scalar: Int, val publicKey: Int)

    private fun layout(der: ByteArray): Layout? {
        if (der.size > MAX_PKCS8_SIZE) return null
        val top = Der(der, 0, der.size)
        // PrivateKeyInfo ::= SEQUENCE { version 0, AlgorithmIdentifier, OCTET STRING }(属性などの続きは受け入れない)
        val info = top.take(0x30) ?: return null
        if (!top.done) return null
        if (info.take(0x02)?.contentIs(byteArrayOf(0)) != true) return null
        if (info.take(0x30)?.contentIs(ALGORITHM) != true) return null
        val wrapped = info.take(0x04) ?: return null
        if (!info.done) return null
        // ECPrivateKey ::= SEQUENCE { version 1, OCTET STRING, [0] 曲線(省略可), [1] 公開鍵(必須にする) }
        val ec = wrapped.take(0x30) ?: return null
        if (!wrapped.done) return null
        if (ec.take(0x02)?.contentIs(byteArrayOf(1)) != true) return null
        val scalar = ec.take(0x04) ?: return null
        if (scalar.length != SCALAR_SIZE) return null
        if (ec.nextTag == 0xA0) {
            val curve = ec.take(0xA0) ?: return null
            if (curve.take(0x06)?.contentIs(CURVE_OID) != true || !curve.done) return null
        }
        val tagged = ec.take(0xA1) ?: return null
        if (!ec.done) return null
        // BIT STRING: 余りのビット数 0 の後に 04 || X || Y
        val bits = tagged.take(0x03) ?: return null
        if (!tagged.done || bits.length != 1 + PUBLIC_KEY_SIZE) return null
        if (der[bits.start] != 0.toByte() || der[bits.start + 1] != UNCOMPRESSED) return null
        return Layout(scalar.start, bits.start + 1)
    }

    /** DER の要素を順に読む。長さは最短の表記だけを受け入れる。 */
    private class Der(private val data: ByteArray, val start: Int, private val end: Int) {
        private var pos = start
        val length: Int get() = end - start
        val done: Boolean get() = pos == end
        val nextTag: Int get() = if (pos < end) data[pos].toInt() and 0xff else -1

        /** 次の要素のタグが [tag] なら、その中身を返して次へ進む。違う・長さが合わないは null。 */
        fun take(tag: Int): Der? {
            if (end - pos < 2 || nextTag != tag) return null
            var p = pos + 1
            val first = data[p++].toInt() and 0xff
            val len = when {
                first < 0x80 -> first
                first == 0x81 -> {
                    if (p >= end) return null
                    (data[p++].toInt() and 0xff).also { if (it < 0x80) return null }
                }
                first == 0x82 -> {
                    if (p + 1 >= end) return null
                    (((data[p].toInt() and 0xff) shl 8) or (data[p + 1].toInt() and 0xff)).also {
                        p += 2
                        if (it < 0x100) return null
                    }
                }
                else -> return null
            }
            if (len > end - p) return null
            pos = p + len
            return Der(data, p, p + len)
        }

        fun contentIs(expected: ByteArray): Boolean {
            if (length != expected.size) return false
            for (i in expected.indices) if (data[start + i] != expected[i]) return false
            return true
        }
    }
}
