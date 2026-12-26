# ADR-005: TOTP の HMAC-SHA1 とパスキーの ES256 は OS 標準 API を使う

## ステータス

Accepted(TOTP の HMAC は 2026-12-06 に実装。パスキーの ES256 は 2026-12-19 に実装。`gkx.crypto.P256`。iOS は Security の SecKey、JVM は JCA。検証は `protocol/vectors/passkey.json`)

## コンテキスト

libsodium は HMAC-SHA1 と P-256 ECDSA を持たない。自前実装は避けたい。

## 判断

`shared/crypto` のインターフェース越しに `expect` / `actual` で、iOS は CommonCrypto / CryptoKit、Android は `javax.crypto` を使う。

### 実装(2026-12-06。TOTP)

- 置き場は `shared/crypto` の `OsMac`(`internal expect object`)。iOS は CommonCrypto の `CCHmac`(`platform.CoreCrypto`)、JVM は `javax.crypto.Mac`。SHA-1 / SHA-256 / SHA-512 の 3 つとも OS の実装を使う(経路を 1 本にする)。
- 公開するのは `Otp.hotp` / `Otp.totp`(RFC 4226 / RFC 6238。時刻は引数)と `OtpAlgorithm` だけ。HMAC そのものは外へ出さない。
- `shared/platform` の `OsCrypto.hmacSha256(keyAlias, ...)` は使わない。TOTP の秘密は保管庫のアイテムの中にあり、OS の鍵(別名で参照する鍵)ではないため。暗号の呼び出しを `shared/crypto` の外に置かない検査(`checkNoPrimitivesOutsideCrypto`)にも例外を足さずに済む。
- アルゴリズム名(`algorithm` の値)の解釈は `OtpAlgorithm.fromWire` に閉じ、`shared/crypto` の外では綴らない。
- 検証: `protocol/vectors/totp.json`(RFC 6238 付録 B の 18 件、RFC 4226 付録 D の 10 件、境界 7 件)。生成は Python の `hmac`、照合は RFC の表の写しと `openssl` の HMAC(別経路)。Kotlin は JVM と iOS シミュレータで全件一致。

## 検討した代替案

### 代替案: 純 Kotlin で実装する

- **メリット**: プラットフォーム差が無い
- **デメリット**: 暗号の独自実装になる
- **不採用理由**: 独自実装をしない方針に反する

### 代替案: 別の暗号ライブラリを足す

- **メリット**: 実装が不要
- **デメリット**: 依存と検証対象が増える
- **不採用理由**: OS 標準で足りる

## 影響

### ポジティブな影響

- 暗号の独自実装が増えない

### ネガティブな影響・リスク

- プラットフォームごとにテストが要る

### 関連

- ADR-002

出典: `docs/design/ARCH_GilKaxa.md` §16.2
