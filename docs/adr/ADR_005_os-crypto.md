# ADR-005: TOTP の HMAC-SHA1 とパスキーの ES256 は OS 標準 API を使う

## ステータス

Accepted(M1 の範囲外。M2)

## コンテキスト

libsodium は HMAC-SHA1 と P-256 ECDSA を持たない。自前実装は避けたい。

## 判断

`shared/crypto` のインターフェース越しに `expect` / `actual` で、iOS は CommonCrypto / CryptoKit、Android は `javax.crypto` を使う。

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

出典: `output/design/ARCH_GilKaxa.md` §16.2
