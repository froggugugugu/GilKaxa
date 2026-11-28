# 開発パターン集

プロジェクト固有のコード規約と落とし穴をまとめる。構成は `docs/architecture.md`、スキーマは `docs/data-model.md`、ルーティングは `docs/project.md` を参照する。M1 は サーバー(Go)と共通部(KMP)が対象で、iOS UI は T50 以降。

---

## 1. 状態管理・永続化

### 1.1 サーバーの SQLite 接続

- DSN は `_pragma` を**キーごとに繰り返す**(`file:path?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)...`)。mattn の `_busy_timeout=` 形式は無視される。接続ごとに実行される(`server/internal/store/store.go` の `dsn`)。
- `url.Values.Encode()` は空白を `+` にするので、`%20` に置き換えてから使う。
- 書き込みプールは `SetMaxOpenConns(1)`、読み取りプールは別(既定 4 接続)。読み取りは `query_only(1)` で誤書き込みを防ぐ。
- 書き込みトランザクションは `_txlock=immediate`(`BEGIN IMMEDIATE`)。`busy_timeout` は 5000 ms。既定の 0 のままだと競合時に即 `SQLITE_BUSY` になる。
- バックアップは `VACUUM INTO` を書き込みプールとは別の短命な接続で実行する。出力先は存在しないパスにする(既存の非空ファイルはエラー)。取得後は DB・`cert.pem`・`key.pem`・`server_secret` を tar にして(ディスクに書かず age のストリームへ直接)暗号化し、平文を残さない。ファイル名は `gilkaxa-<UTC>.tar.age`。

### 1.2 マイグレーション

- 版は `PRAGMA user_version` で持つ。`PRAGMA user_version = ?` は**バインドできない**ので、整数を埋め込む。
- `BEGIN IMMEDIATE` → SQL → `user_version` の更新 → `COMMIT` を同一接続で行う(`server/internal/store/migrate.go`)。
- DB の版がバイナリより新しければ `ErrSchemaTooNew` で起動を拒否する(前進のみ)。既存 DB に適用する前に `VACUUM INTO` でバックアップを取る。
- SQL ファイル(`0001_init.sql`)には `BEGIN` / `COMMIT` / `PRAGMA user_version` を書かない(ランナーが行う)。

### 1.3 ローカル DB(SQLDelight)

- 版は `schema_version` テーブルで持つ(`PRAGMA user_version` は使わない)。
- `STRICT` は付けない(SQLDelight の既定方言の制約)。
- `item_version.seq` は端末で作って未送信の版では NULL。送信後に確定値で更新する。

---

## 2. UI フレームワーク固有

該当なし(M1 はサーバー + KMP。iOS UI は T50 以降)。

---

## 3. 数値・順序の扱い

- 版の競合は時計ではなくサーバー採番の `seq` とベース版番号(`base_version`)で判定する。端末時計のずれで結果を変えない(決定論)。
- 逆行の判定は `seq` を基準にする。版番号と `seq` の両方を見る(`protocol/vectors/rollback_detection.json`)。
- 判定順は 権限(403)→ 存在(404)→ `base_version`(409)(`server/internal/service/item.go` と `shared/domain` の `VersionLedger` で同じ)。
- 時刻は Unix 秒の整数で持つ。

---

## 4. データモデル変更時の規約

- サーバーのスキーマは前進のみ。変更は新しいマイグレーションファイルで行う(`0001_init.sql` を書き換えない)。
- 契約(`protocol/openapi.yaml` と `protocol/vectors/`)を変えたら、先にその両方を更新し、`make protocol-validate`、`make vectors-gen`、`make vectors-check`、`make server-test`、`./gradlew allTests` を実行する。ベクタの JSON は手で編集せず `generate.py` を直して再生成する。
- アイテムの AD には版番号が入る。409 の再投稿では暗号文を作り直す(`PayloadRebaser` が担う)。
- 鍵の包みは AD を取り違えない。`member.recovery_wrap`(member 72 バイト / admin 104 バイト)と `admin_sign_wrap` は AD の文字列だけが違う。ベクタの負例で AD の取り違えを検出する(`protocol/vectors/recovery_wrap.json`、`admin_sign_wrap.json`)。

---

## 5. UI 規約

該当なし(M1 は UI なし。iOS UI の規約は T50 以降に追記する)。

---

## 6. テストパターン

- サーバーのテストは `server/internal/*/*_test.go` に置く。ファジングは `make server-fuzz FUZZ_PKG=... FUZZ_TARGET=...`(`go test -fuzz` は 1 パッケージ・1 ターゲットしか指定できない)。
- `make server-test` はリポジトリ全体を読み取り専用で `/repo` にマウントし、`server/` だけを書き込み可にする。テストは `protocol/vectors/` を `../../../` から読むため、この配置が前提。
- 非暗号用の乱数は `NonCryptoRandomSource`(`shared/platform`)を使う。**暗号用途に使ってはいけない**。鍵・nonce・ソルトには `shared/crypto` の乱数を使う。

---

## 7. デザインシステム

該当なし(M1 は UI なし)。

---

## 8. 過去の問題事例

| 問題 | 原因 | 対策 |
| ---- | ---- | ---- |
| SQLite の書き込みが `SQLITE_BUSY` で失敗する | `busy_timeout` が既定の 0。書き込みプールが大きい | `_pragma=busy_timeout(5000)`、書き込みは `SetMaxOpenConns(1)` と `_txlock=immediate` |
| DSN の設定が効かない | mattn 形式の `_busy_timeout=` を使った。modernc では無視される | `_pragma=name(value)` をキーごとに繰り返す |
| `PRAGMA user_version = ?` がエラーになる | PRAGMA の値はバインドできない | 整数を `fmt.Sprintf` で埋め込む |
| バックアップが失敗する | `VACUUM INTO` の出力先が既存の非空ファイル | 存在しないパスを指定する。書き込みプールとは別の接続で実行する |
| `/v1/...` の `PathValue` が空になる | `mux.Handler(r)` で選んだハンドラを直接呼ぶと、ServeMux がパターン値を入れない | `server/internal/api/router.go` で `rt.mux.ServeHTTP` 経由で呼ぶ(修正済み) |
| `crypto_pwhash_str_verify` がコンパイルエラーになる(iOS) | `String?` 版と `CValuesRef<ByteVar>?` 版のオーバーロードが曖昧 | `hash.cstr.getPointer(memScope)` で C 文字列のポインタを渡す |
| 空の `ByteArray` で cinterop がクラッシュする | `addressOf(0)` は範囲外 | 空のときは 1 バイトのダミー領域を渡す(`iosMain` の `ByteArray.ptr`) |
| cinterop で `.a` が見つからない | `staticLibraries` だけでは探索されない | `extraOpts("-libraryPath", ...)` をターゲット別に渡す |
| libsodium の `.a` の sha256 が毎回変わる | `ar` のタイムスタンプ | `ZERO_AR_DATE=1` と `SOURCE_DATE_EPOCH` を固定する |
| JVM で libsodium が読めない | 実行時のライブラリ探索 | システムプロパティ `gkx.sodium.path` > 環境変数 `GKX_SODIUM_LIB` > 名前 `sodium` の順。絶対パスで渡す |
| JVM の `memzero` で鍵をゼロ化しきれない | JNA が配列を一時コピーすることがある(best-effort) | JVM は配列をゼロにするまでを保証範囲とする。iOS は `usePinned` で元の配列をゼロ化する |
| `String` のパスワードを消せない | ionspin / JVM の `String` は不変でゼロ化できない | M1 では許容し、保持時間を最短にする。要件になったら ADR で扱う |
| 逆行を検出できない | 端末時計で判定していた | `seq` を基準にする |
| compose のコンテナに環境変数が渡らない | `environment:` に書いていない変数は渡らない(`.env` は置換にだけ使われる) | `server/compose.yaml` の `environment:` に追加する。`server/internal/config/compose_env_test.go` が config の環境変数と照合する |
| `make server-build` が `go` のバージョンで失敗する | `modernc.org/sqlite` v1.63.0 は Go 1.26 以上が必要 | `Makefile` の `GO_IMAGE` と `server/go.mod` の `go` 行を揃える |
| 依存ロックが更新されない | ロックはモジュール単位 | `./gradlew :shared:<m>:dependencies --write-locks` をモジュールごとに実行する |
| 同じ暗号処理が別の場所に書かれる | 暗号処理を `shared/crypto` の外に置いた | `checkNoPrimitivesOutsideCrypto` と `checkLayers` で検査する |
| iOS のリンクで sqlite3 のシンボルが見つからない | SQLDelight のネイティブドライバは system の sqlite3 を使う | iOS の `binaries` に `linkerOpts("-lsqlite3")`(`shared/app/build.gradle.kts`) |
| KDoc を書いただけでコンパイルエラーになる | KDoc の中に `/*` があると、Kotlin はコメントの入れ子を数えて閉じない(例: パスの `a/*`) | KDoc に `/*` を書かない(言い換えるか `*` の前に空白を入れる) |
| アイテムの JSON の未知のキーが再保存で消える | `ItemContent` / `ItemSchema` は未知のキーを読み飛ばす(前方互換だが保持しない) | 新しいキーを足すときは古い端末が編集すると落ちることを前提にする(`shared/domain` の `ItemContent.kt`) |
| iOS の指紋固定のテストが単体で失敗する | テストは Gradle がホスト側に立てる HTTPS サーバーに接続する | 必ず Gradle 経由で実行する(`./gradlew allTests`) |

## 9. shared の規約(2026-11-28 レビュー反映)

- UUID は小文字 16 進・8-4-4-4-12 だけを受理する(`gkx.domain.isCanonicalUuid`)。
- ローカル DB は seq が別の版と衝突すると `SeqConflictException` を投げる(行を黙って消さない)。KDF パラメータは `KdfParams.isAcceptable` の上下限内だけ受理する。
- 同期の状態は `Incomplete` / `AwaitingApproval` / `MemberDisabled` を持つ。拒否された変更は `retryRejected` / `discardRejected` で利用者が選ぶ。承認待ち・無効のメンバーの書き込みはクライアントが保留し、承認後に送る。
- リカバリーキットと接続 QR には管理者署名公開鍵 `ak` が入る(新端末登録・復旧での信頼の起点)。
- libsodium の版(1.0.22)は読み込み時に照合する。
