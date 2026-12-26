package gkx.sync

import gkx.crypto.Hashes
import gkx.platform.Sha256

/** テスト用の [Sha256]。実体は shared/crypto(libsodium)。sync の main は crypto に依存しない。 */
val TestSha256 = Sha256 { Hashes.sha256(it) }
