# ADR-009: サーバーの DB は SQLite(WAL)と modernc.org/sqlite にする

## ステータス

Accepted(S-5 で確定)

## コンテキスト

家庭向けの単一サーバーで、暗号文だけを保存する DB を選ぶ。マルチアーキ(amd64 / arm64)でビルドしたい。

## 判断

SQLite(WAL)を `modernc.org/sqlite` v1.63.0(CGO なし)で使う。Go 1.26。書き込みは 1 接続、読み取りは別プール。バックアップは `VACUUM INTO`。

## 検討した代替案

### 代替案: mattn/go-sqlite3

- **メリット**: 最も使われている
- **デメリット**: CGO が要り、クロスビルドが難しい
- **不採用理由**: マルチアーキのビルドが複雑になる

### 代替案: PostgreSQL

- **メリット**: 同時実行に強い
- **デメリット**: 運用するコンテナが増える
- **不採用理由**: 家庭向けの規模では過剰

## 影響

### ポジティブな影響

- 単一バイナリ、CGO なし
- S-5 で amd64 / arm64 の動作と保守状況(継続中)を確認した

### ネガティブな影響・リスク

- DSN の指定が mattn と異なる(`_pragma` をキーごとに繰り返す)
- modernc は Go 1.26 以上が必要

### 関連

- ADR-010

出典: `output/tasks/spikes/S-5.md`。落とし穴は `docs/development-patterns.md` §1.1 / §8
