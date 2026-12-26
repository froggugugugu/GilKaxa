package gkx.app.passkey

import gkx.crypto.Hashes
import gkx.crypto.P256
import gkx.crypto.RandomSource
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe

/** 登録応答(サイトへ返すもの)。公開鍵だけが入り、秘密鍵は入らない。 */
class PasskeyRegistrationResponse(
    /** authenticatorData(rpIdHash 32 + flags 1 + 回数 4 + AAGUID 16 + ID の長さ 2 + クレデンシャル ID + COSE 公開鍵 77)。 */
    val authenticatorData: ByteArray,
    /** attestationObject(CBOR。`fmt: none`・`attStmt: {}`・`authData`)。 */
    val attestationObject: ByteArray,
)

/**
 * 新しく作ったパスキー。[privateKey](PKCS#8 の DER。公開鍵つき)と [credentialId] は保管庫のアイテムに入れる値で、
 * サイトへ返すのは [response] だけ。[privateKey] は使い終わったら [wipe] でゼロ化する。`toString` は中身を出さない。
 */
class NewPasskey(
    val privateKey: ByteArray,
    val credentialId: ByteArray,
    val response: PasskeyRegistrationResponse,
) {
    fun wipe() = Wipe.wipe(privateKey)

    override fun toString(): String = "NewPasskey(<redacted>)"
}

/** 認証応答(サイトへ返すもの)。 */
class PasskeyAssertion(
    /** authenticatorData(rpIdHash 32 + flags 1 + 回数 4 の 37 バイト)。 */
    val authenticatorData: ByteArray,
    /** `authenticatorData || clientDataHash` への ES256 の署名(DER)。 */
    val signature: ByteArray,
)

/**
 * パスキーの認証器としての応答の組み立て(WebAuthn。ADR-019)。鍵の生成と署名は `shared/crypto` の [P256](OS の API)。
 * ここでするのは並べることだけ(authenticatorData・COSE 公開鍵・attestationObject)。
 * 署名の回数は常に 0((c))、AAGUID は固定((d))、attestation は付けない((e))、flags は登録 0x5D・利用 0x1D((i))。
 */
object PasskeyAuthenticator {
    /** GilKaxa の AAGUID `3bb30c03-6f3a-4d46-bea7-a41aa5977f33`(ADR-019 (d))。 */
    val AAGUID: ByteArray
        get() = byteArrayOf(
            0x3b, 0xb3.toByte(), 0x0c, 0x03, 0x6f, 0x3a, 0x4d, 0x46,
            0xbe.toByte(), 0xa7.toByte(), 0xa4.toByte(), 0x1a, 0xa5.toByte(), 0x97.toByte(), 0x7f, 0x33,
        )

    /** 登録の flags: UP + UV + BE + BS + AT。 */
    const val FLAGS_REGISTRATION: Int = 0x5D

    /** 利用の flags: UP + UV + BE + BS。 */
    const val FLAGS_ASSERTION: Int = 0x1D

    /** GilKaxa が作るクレデンシャル ID の長さ(乱数)。 */
    const val CREDENTIAL_ID_SIZE: Int = 32

    /** WebAuthn の上限(クレデンシャル ID は 1023 バイト)。 */
    const val MAX_CREDENTIAL_ID: Int = 1023

    const val CLIENT_DATA_HASH_SIZE: Int = 32
    const val ASSERTION_AUTH_DATA_SIZE: Int = 37

    private const val FIELD_SIZE = 32

    // CBOR の固定部分。attestationObject = { "fmt": "none", "attStmt": {}, "authData": bstr }
    private val ATTESTATION_HEAD = byteArrayOf(
        0xa3.toByte(),
        0x63, 0x66, 0x6d, 0x74, // "fmt"
        0x64, 0x6e, 0x6f, 0x6e, 0x65, // "none"
        0x67, 0x61, 0x74, 0x74, 0x53, 0x74, 0x6d, 0x74, // "attStmt"
        0xa0.toByte(), // {}
        0x68, 0x61, 0x75, 0x74, 0x68, 0x44, 0x61, 0x74, 0x61, // "authData"
    )

    // COSE_Key = { 1: 2(EC2), 3: -7(ES256), -1: 1(P-256), -2: bstr(32) X, -3: bstr(32) Y }
    private val COSE_HEAD = byteArrayOf(0xa5.toByte(), 0x01, 0x02, 0x03, 0x26, 0x20, 0x01, 0x21, 0x58, 0x20)
    private val COSE_Y = byteArrayOf(0x22, 0x58, 0x20)

    /**
     * 新しいパスキーを作る: 端末の中で鍵のペアとクレデンシャル ID(乱数 [CREDENTIAL_ID_SIZE] バイト)を作り、登録応答を組み立てる。
     * 秘密鍵は戻り値の [NewPasskey.privateKey] にだけ入る(応答には入らない)。
     *
     * 呼び出し側の約束:
     * - 生体(またはパスワード)で本人確認した直後にだけ呼ぶ(応答は UV = 本人確認済みを常に申告するため)。
     * - [rpId] は OS が渡した値をそのまま使う。保管庫のアイテムの `relyingParty` から作らない。正規化しない。
     */
    fun create(rpId: String): NewPasskey = create(rpId, SystemRandom)

    /** 乱数を差し替えられる版(テスト用。クレデンシャル ID を固定する)。 */
    internal fun create(rpId: String, random: RandomSource): NewPasskey {
        require(rpId.isNotEmpty()) { "rpId が空" }
        val credentialId = random.nextBytes(CREDENTIAL_ID_SIZE)
        val privateKey = P256.generatePkcs8()
        try {
            return NewPasskey(privateKey, credentialId, registrationResponse(rpId, credentialId, privateKey))
        } catch (e: Throwable) {
            Wipe.wipe(privateKey)
            throw e
        }
    }

    /**
     * 登録応答を組み立てる。同じ入力から同じバイト列になる(署名を含まない)。[privateKey] からは公開鍵だけを読む。
     * 公開鍵をサイトへ返す前に、秘密の値と対になっていることを OS で確かめる([P256.isConsistentPkcs8])。
     * [privateKey] が P-256 の PKCS#8(公開鍵つき)でない・鍵として使えない・対でないは [IllegalArgumentException]。
     */
    fun registrationResponse(rpId: String, credentialId: ByteArray, privateKey: ByteArray): PasskeyRegistrationResponse {
        require(credentialId.size in 1..MAX_CREDENTIAL_ID) { "credentialId は 1〜$MAX_CREDENTIAL_ID バイト" }
        val authDataHead = authenticatorData(rpId, FLAGS_REGISTRATION)
        require(P256.isConsistentPkcs8(privateKey)) { "P-256 の PKCS#8(公開鍵つき)として使えない" }
        val cose = coseKey(P256.publicKey(privateKey))
        val authData = authDataHead + AAGUID +
            byteArrayOf((credentialId.size ushr 8).toByte(), credentialId.size.toByte()) + credentialId + cose
        return PasskeyRegistrationResponse(authData, ATTESTATION_HEAD + cborByteStringHead(authData.size) + authData)
    }

    /**
     * 認証応答を作る: authenticatorData(37 バイト)と、`authenticatorData || clientDataHash` への署名。
     * [privateKey] は書き換えない(ゼロ化は呼び出し側)。P-256 の PKCS#8(公開鍵つき)でない・鍵として使えない・
     * 公開鍵が秘密の値と対でないは [IllegalArgumentException]。
     *
     * 呼び出し側の約束:
     * - 生体(またはパスワード)で本人確認した直後にだけ呼ぶ(応答は UV = 本人確認済みを常に申告するため)。
     * - [rpId] は OS が渡した値をそのまま使う。保管庫のアイテムの `relyingParty` から作らない。正規化しない。
     */
    fun assertion(rpId: String, privateKey: ByteArray, clientDataHash: ByteArray): PasskeyAssertion {
        require(clientDataHash.size == CLIENT_DATA_HASH_SIZE) { "clientDataHash は $CLIENT_DATA_HASH_SIZE バイト" }
        val authData = authenticatorData(rpId, FLAGS_ASSERTION)
        return PasskeyAssertion(authData, P256.sign(privateKey, signedData(authData, clientDataHash)))
    }

    /** 署名対象(`authenticatorData || clientDataHash`)。 */
    fun signedData(authenticatorData: ByteArray, clientDataHash: ByteArray): ByteArray = authenticatorData + clientDataHash

    /** 公開鍵(`04 || X || Y`)を COSE の EC2 / ES256 / P-256 の鍵(77 バイト)にする。 */
    fun coseKey(publicKey: ByteArray): ByteArray {
        require(publicKey.size == P256.PUBLIC_KEY_SIZE && publicKey[0] == 0x04.toByte()) { "公開鍵は 04 || X || Y の ${P256.PUBLIC_KEY_SIZE} バイト" }
        return COSE_HEAD + publicKey.copyOfRange(1, 1 + FIELD_SIZE) + COSE_Y + publicKey.copyOfRange(1 + FIELD_SIZE, 1 + 2 * FIELD_SIZE)
    }

    /** rpIdHash(RP ID の UTF-8 の SHA-256)+ flags + 署名の回数(常に 0)。 */
    private fun authenticatorData(rpId: String, flags: Int): ByteArray {
        require(rpId.isNotEmpty()) { "rpId が空" }
        return Hashes.sha256(rpId.encodeToByteArray()) + byteArrayOf(flags.toByte(), 0, 0, 0, 0)
    }

    /** CBOR のバイト列(major type 2)の先頭。長さは最短の表記。 */
    private fun cborByteStringHead(length: Int): ByteArray = when {
        length < 24 -> byteArrayOf((0x40 or length).toByte())
        length < 0x100 -> byteArrayOf(0x58, length.toByte())
        length < 0x10000 -> byteArrayOf(0x59, (length ushr 8).toByte(), length.toByte())
        else -> throw IllegalArgumentException("authData が長すぎる")
    }
}
