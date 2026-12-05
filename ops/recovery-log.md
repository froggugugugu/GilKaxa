# 復旧の実地検証の記録(T62)

FR-014 の受け入れ基準「4 種の復旧を実際に行い、結果(成功 / 失敗、所要時間)を記録する」の記録です。
- 手順と記録欄は、各手順書の「所要時間の記録欄」「成功の判定」にあります。
- ここには、その要約を 1 行ずつ転記します。
- 秘密の値(パスワード・シークレットキー・復旧コード・`TS_AUTHKEY`)は書きません。

| シナリオ | 手順書 | 実施日 | 実施者 | 結果(成功 / 失敗) | 所要時間 | メモ(つまずいた点・手順書の直し) |
| -------- | ------ | ------ | ------ | ------------------- | -------- | ---------------------------------- |
| 端末の紛失・故障 | `ops/recovery-device.md` | | | | | |
| パスワードの忘却 | `ops/recovery-password.md` | | | | | |
| サーバー故障 | `ops/recovery-server.md` | | | | | |
| 家全体の被災 | `ops/recovery-disaster.md` | | | | | |
| 管理者の端末の喪失(A-01) | `ops/admin-handover.md` | | | | | |

## 実施の前提(実施日に確認)

- [ ] サーバーは `ops/setup.md` の手順で立てた(Tailscale 経由。tailnet 上の名前で接続)
- [ ] 印刷したリカバリーキットが手元にある(管理者・メンバーの両方)
- [ ] バックアップ(`gilkaxa-<UTC>.tar.age`。`ops/backup.md` §2〜§4 の設定で日次に作られる)が別の場所にある。age の秘密鍵は家の外にある
- [ ] アプリは最新(「キットで新しい端末を登録」「マスターパスワードを忘れた」の入口がある版)

## 自動テストで確かめてあること(実地の代わりにはならない)

| シナリオ | 自動テスト |
| -------- | ---------- |
| 端末の紛失・故障 | `RealServerUITests.testEnrollNewDeviceWithKitAgainstRealServer`(実 gilkaxad。シミュレータ)、`AppFactoryTest.enrollAnotherDeviceWithKit` |
| パスワードの忘却 | `RealServerUITests.testRecoverForgottenPasswordWithKitAgainstRealServer`(管理画面の「直近の復旧」まで)、`AppFactoryTest.recoverWithKitAfterForgettingThePassword` |
| サーバー故障・家全体の被災 | `make restore-interop-test`(`RestoreInteropTest`。復元の宣言・攻撃 4 通り・家全体の被災) |
