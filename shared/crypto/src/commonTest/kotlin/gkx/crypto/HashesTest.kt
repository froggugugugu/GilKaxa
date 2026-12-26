package gkx.crypto

import kotlin.test.Test
import kotlin.test.assertEquals

/** FIPS 180-2 の既知ベクタ(空文字列・"abc"・448 ビットの 2 ブロック例)。 */
class HashesTest {
    private fun hex(b: ByteArray) = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    @Test
    fun emptyString() = assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", hex(Hashes.sha256(ByteArray(0))))

    @Test
    fun abc() = assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex(Hashes.sha256("abc".encodeToByteArray())))

    @Test
    fun twoBlockMessage() = assertEquals(
        "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
        hex(Hashes.sha256("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray())),
    )
}
