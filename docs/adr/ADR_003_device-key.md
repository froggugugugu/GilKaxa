# ADR-003: 端末鍵は Secure Enclave の P-256 で端末秘密を包む

## ステータス

Proposed(S-2 / T32 の実機確認待ち。確認できなければ代替案「Keychain のアクセス制御のみ」に切り替えて改訂する)

現状(2026-11-29): M1 の実装は暫定。端末の署名鍵の種は Keychain の汎用パスワード項目(`AfterFirstUnlockThisDeviceOnly`)に置く(`shared/app/src/appleMain/kotlin/gkx/app/wiring/KeychainDeviceKeyVault.kt`。iOS と macOS で共用。テスト `KeychainDeviceKeyVaultTest` だけは `iosTest`。セキュリティスキャン M-1)。生体解錠の秘密(個人秘密鍵・管理者署名鍵の種)は、代替案「Keychain のアクセス制御のみ」を先に適用した。項目に `SecAccessControl(kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly, .biometryCurrentSet)` を付け、評価済みの `LAContext` を `kSecUseAuthenticationContext` に渡して読む(`apps/ios/GilKaxa/Security/FaceIDBiometricUnlock.swift`。H-1)。シミュレータはアクセス制御を強制しないので、効き目は実機で確かめる(`output/tasks/spikes/T52-device-checklist.md` の #4・#13・#14)。Secure Enclave の P-256 で包む方式への置き換えは T32。

## コンテキスト

端末に置く秘密(X25519 / Ed25519 の秘密鍵)を OS のハードウェア保護で守りたい。Secure Enclave は P-256 しか扱えない。

## 判断

Secure Enclave の P-256 鍵で端末秘密(32 バイト)を ECIES で包み、包んだ状態で端末(Keychain)に置く。

## 検討した代替案

### 代替案: 秘密鍵を Keychain にそのまま置く

- **メリット**: 実装が最も単純
- **デメリット**: ハードウェアに紐づかず、抽出されうる
- **不採用理由**: 端末鍵の保護の水準が足りない

### 代替案: Ed25519 / X25519 を Secure Enclave で直接扱う

- **メリット**: 包む処理が要らない
- **デメリット**: Secure Enclave が対応していない
- **不採用理由**: 実現できない

## 影響

### ポジティブな影響

- 端末秘密を取り出すには Secure Enclave の操作が要る

### ネガティブな影響・リスク

- Secure Enclave の挙動は実機でしか確認できない(実機の確認項目 T52、スパイク `docs/spikes/S-2.md`)
- Android は Keystore で別実装(M3)

### 関連

- ADR-001

出典: `docs/design/ARCH_GilKaxa.md` §16.2、付録 A.6。目標の実装は T32(`shared/platform` の `DeviceKeyStore` と `apps/ios/Bridge/`)。暫定の実装は上の「現状」
