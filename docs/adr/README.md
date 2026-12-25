# ADR 一覧

設計判断の記録(Nygard 形式)。ADR-001〜011 は `docs/design/ARCH_GilKaxa.md` §16.2 の候補を確定したもの、ADR-012〜017 は M1 で新しく決めたもの、ADR-018〜020 は M2、ADR-021 以降は M3(Mac)。

| # | タイトル | ステータス |
| - | -------- | ---------- |
| ADR-001 | [鍵導出と認証に 2SKD と署名認証を使う](ADR_001_key-derivation.md) | Accepted |
| ADR-002 | [libsodium は公式 tarball を自前ビルドして使う(ionspin は採用しない)](ADR_002_libsodium-selfbuild.md) | Accepted(S-1 / S-1b で確定) |
| ADR-003 | [端末鍵は Secure Enclave の P-256 で端末秘密を包む](ADR_003_device-key.md) | Proposed(S-2 / T32 の実機確認待ち。M1 は Keychain の暫定実装) |
| ADR-004 | [家族リカバリーは 2-of-2 の XOR 分割にする](ADR_004_family-recovery.md) | Accepted(M1 では実装しない。M2)。M2 に向けた改訂も Accepted(人間の決定。2026-12-25。R-1〜R-8 は推奨どおり) |
| ADR-005 | [TOTP の HMAC-SHA1 とパスキーの ES256 は OS 標準 API を使う](ADR_005_os-crypto.md) | Accepted(TOTP は実装済み。パスキーは M2 で実装) |
| ADR-006 | [API は JSON + base64 で表現する](ADR_006_api-json.md) | Accepted |
| ADR-007 | [サーバーは Tailscale のサイドカーでだけ公開し、TLS は自己署名 + SPKI 固定にする](ADR_007_server-exposure.md) | Accepted(S-6 で iPhone から到達を確認) |
| ADR-008 | [同期の競合はサーバー採番の版とベース版の比較で判定する](ADR_008_sync-conflict.md) | Accepted(2026-12-25 改訂: 409 は両方を残して利用者が選ぶ。削除が絡む 2 点は【仮定】人間の確認待ち) |
| ADR-009 | [サーバーの DB は SQLite(WAL)と modernc.org/sqlite にする](ADR_009_server-db.md) | Accepted(S-5 で確定) |
| ADR-010 | [バックアップは age の公開鍵宛てに暗号化する](ADR_010_backup-age.md) | Accepted |
| ADR-011 | [メンバーの公開鍵は管理者の署名で信頼し、管理者は 1 家庭 1 人にする](ADR_011_member-trust.md) | Accepted(人間承認 A-01、2026-11-28) |
| ADR-012 | [パスワードを忘れても復旧コードで復旧できるようにする](ADR_012_recovery-code.md) | Accepted(M1 で新規。2026-11-28) |
| ADR-013 | [サーバーの復元は管理者の署名付き宣言を端末が検証してから受け入れる](ADR_013_restore-declaration.md) | Accepted(M1 で新規。T70〜T77) |
| ADR-014 | [バックアップに証明書と鍵を含める](ADR_014_backup-includes-keys.md) | Accepted(M1 で新規) |
| ADR-015 | [承認待ち・無効なメンバーの書き込みはクライアントで保留する](ADR_015_hold-pending-writes.md) | Accepted(人間の決定。M1 で新規) |
| ADR-016 | [復旧の包み(recovery_wrap)の鍵にシークレットキーを混ぜる](ADR_016_recovery-wrap-binds-secret-key.md) | Accepted(人間の決定。2026-11-29) |
| ADR-017 | [iOS の ATS は tailnet の名前(*.ts.net)にだけ例外を付ける](ADR_017_ats-exception-tsnet.md) | Accepted(人間の決定。2026-12-05) |
| ADR-018 | [自動入力拡張は本体と保管場所を共有し、読み取り専用・生体だけで動く](ADR_018_autofill-extension.md) | Accepted(人間の決定。2026-12-06。候補の作り方は S-4 で確定)。改訂(ログインの保存の提案)も Accepted(人間の決定。2026-12-25。名前の付け替えは未実施) |
| ADR-019 | [パスキーの秘密鍵は保管庫のアイテムに PKCS#8 で置く](ADR_019_passkey.md) | Accepted(人間の決定。2026-12-06。AAGUID と flags は T117 で具体化。取り込みは S-7 で確定) |
| ADR-020 | [共有の保管庫は署名つきの名簿と送り主つきの鍵の包みで配り、鍵の世代は保管庫とアイテム版に番号で持つ](ADR_020_vault-sharing.md) | Accepted(人間の決定。2026-12-25。D-1〜D-9 は推奨どおり) |
| ADR-021 | [Mac アプリは macOS ネイティブのターゲットにし、Swift のソースと共通部の appleMain を iOS と共有する](ADR_021_mac-app.md) | Accepted(人間の決定。2026-12-25。T202 で確認) |
| ADR-022 | [Mac の保存と鍵は iOS と同じ形にし、Keychain は data protection keychain に固定する](ADR_022_mac-storage-keys.md) | Accepted(人間の決定。2026-12-25。App Group と生体の共有は S-8 待ち) |
| ADR-023 | [Chrome 拡張は鍵も一覧も持たず、Native Messaging とソケットで Mac アプリに 1 件を求める](ADR_023_chrome-native-messaging.md) | Accepted(人間の決定。2026-12-25。S-10 待ち) |
| ADR-024 | [Chrome のパスキーは OS のプロバイダに任せ、拡張で WebAuthn を差し替えない](ADR_024_chrome-passkey.md) | Proposed(S-9 待ち。no なら差し替え案へ) |
| ADR-025 | [Mac は App Sandbox で App Store 配布にし、Chrome のホストのマニフェストは利用者が選んだフォルダに書く](ADR_025_mac-distribution.md) | Accepted(人間の決定。2026-12-25。S-10 と審査待ち) |

新しい判断は `/adr` の雛形(`.agents/skills/adr/references/adr-template.md`)で足し、この表に 1 行足す。置き換えるときは旧 ADR を `Superseded by ADR-NNN` にする。
