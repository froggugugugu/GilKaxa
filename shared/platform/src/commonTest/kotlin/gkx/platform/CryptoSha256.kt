package gkx.platform

import gkx.crypto.Hashes

/** テスト用の [Sha256]。実体は shared/crypto(libsodium)。platform の main は crypto に依存しない。 */
val TestSha256 = Sha256 { Hashes.sha256(it) }
