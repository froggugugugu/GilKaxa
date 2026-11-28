# ADR-002: libsodium は公式 tarball を自前ビルドして使う(ionspin は採用しない)

## ステータス

Accepted(S-1 / S-1b で確定)

## コンテキスト

KMP から libsodium の Argon2id・KDF・BLAKE2b・XChaCha20-Poly1305・sealed box・Ed25519 を呼ぶ必要がある。S-1 では ionspin `multiplatform-crypto-libsodium-bindings` 0.9.6 が JVM と iOS の両方で通ったが、人間が「保守者が実質 1 人」として不採用にした。

## 判断

libsodium 1.0.22 の公式 tarball を minisign で検証し(sha256 固定)、自前でビルドする。iOS は cinterop で静的リンクし、JVM は同じソースの共有ライブラリを JNA 5.19.1 で呼ぶ。`shared/crypto` の薄い API の裏に置く。

## 検討した代替案

### 代替案: ionspin のバインディング

- **メリット**: S-1 で 6 API が通り、導入が最も簡単
- **デメリット**: 保守者が実質 1 人。`String` のパスワードをゼロ化できない
- **不採用理由**: 人間の判断で不採用(供給網のリスク)

### 代替案: OS 標準の暗号 API だけで実装する

- **メリット**: 自前ビルドが要らない
- **デメリット**: Argon2id などが無く、JVM と iOS で挙動が変わる
- **不採用理由**: 必要な API が揃わない

## 影響

### ポジティブな影響

- S-1b で ionspin 案と同じベクタ(raw バイトのパスワードを含む)が JVM と iOS で一致した
- 供給元を公式 tarball と署名検証に固定できた

### ネガティブな影響・リスク

- ビルドの手間(`shared/crypto/native/build-libsodium.sh`)と、JNA・cinterop の自前の橋渡しが要る
- `.a` の再現性には `ZERO_AR_DATE` と `SOURCE_DATE_EPOCH` の固定が要る
- iosArm64(実機)は klib のコンパイルとリンクまでの確認で、実行は T52 で確認する

### 関連

- ADR-005 OS 標準 API

出典: `output/tasks/spikes/S-1.md`、`S-1b.md`。落とし穴は `docs/development-patterns.md` §8
