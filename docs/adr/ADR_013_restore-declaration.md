# ADR-013: サーバーの復元は管理者の署名付き宣言を端末が検証してから受け入れる

## ステータス

Accepted(M1 で新規。T70〜T77)

## コンテキスト

サーバーをバックアップから復元すると、`seq` が巻き戻る。端末が黙って巻き戻すと、攻撃者が古い状態を押し付けられる。一方で巻き戻しを拒むだけでは、正当な復元から家族が復帰できない。

## 判断

サーバーに系統の識別子 `restore_id` を持たせ、`gilkaxad restore` / `mark-restored` で作り直す。端末は `restore_id` が変わったら同期を止める(`RestorePending`)。管理者が署名した宣言(`POST /v1/admin/restore-declaration`、端末は `GET /v1/restore-declaration`)を、固定済みの管理者署名公開鍵で検証してから巻き戻す(判定は `RestoreAcceptance`)。巻き戻しで消える版は `restore_orphan` に退避し、`RestoreResyncPlanner` が送り直す。

## 検討した代替案

### 代替案: 宣言なしで巻き戻しを受け入れる

- **メリット**: 復帰が簡単
- **デメリット**: 古い状態の押し付けを防げない
- **不採用理由**: 攻撃 4 通り(偽の署名・宣言の再利用・宣言より古い状態・宣言のない巻き戻し)に耐えない

### 代替案: 巻き戻しを常に拒否する

- **メリット**: 安全
- **デメリット**: 復元後に端末を作り直すしかなく、未送信の編集を失う
- **不採用理由**: データを消さない原則に反する

## 影響

### ポジティブな影響

- 攻撃 4 通りと家全体の被災を実サーバーで検証した(`make restore-interop-test`)
- データを消さない(`restore_orphan`)

### ネガティブな影響・リスク

- 管理者の手作業が要る(確認コードの見比べ)
- 端末のローカル DB にスキーマ版 2(`restore_state` / `restore_orphan`)の移行が要る

### 関連

- ADR-011
- ADR-014

出典: `output/design/ARCH_GilKaxa.md` 付録 B.3a / C、`output/tasks/TASK_BUNDLE_RESTORE_declaration.md`、`protocol/vectors/restore_*.json`
