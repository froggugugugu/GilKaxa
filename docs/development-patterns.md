# 開発パターン集

プロジェクト固有のコード規約と落とし穴をまとめる。構成は `docs/architecture.md`、スキーマは `docs/data-model.md`、ルーティングは `docs/project.md` を参照する。対象は サーバー(Go)、共通部(KMP)、iOS アプリ(`apps/ios`)、Mac アプリ(`apps/ios` のターゲット `GilKaxaMac`。作りかけ)、Chrome 拡張(`apps/extensions/chrome`)。

---

## 1. 状態管理・永続化

### 1.1 サーバーの SQLite 接続

- DSN は `_pragma` を**キーごとに繰り返す**(`file:path?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)...`)。mattn の `_busy_timeout=` 形式は無視される。接続ごとに実行される(`server/internal/store/store.go` の `dsn`)。
- `url.Values.Encode()` は空白を `+` にするので、`%20` に置き換えてから使う。
- 書き込みプールは `SetMaxOpenConns(1)`、読み取りプールは別(既定 4 接続)。読み取りは `query_only(1)` で誤書き込みを防ぐ。
- 書き込みトランザクションは `_txlock=immediate`(`BEGIN IMMEDIATE`)。`busy_timeout` は 5000 ms。既定の 0 のままだと競合時に即 `SQLITE_BUSY` になる。
- バックアップは `VACUUM INTO`(S-5 で採用)を書き込みプールとは別の短命な接続で実行する。出力先は存在しないパスにする(既存の非空ファイルはエラー)。取得後は DB・`cert.pem`・`key.pem`・`server_secret` を tar にして(ディスクに書かず age のストリームへ直接)暗号化し、平文を残さない。ファイル名は `gilkaxa-<UTC>.tar.age`。

### 1.2 マイグレーション

- 版は `PRAGMA user_version` で持つ。`PRAGMA user_version = ?` は**バインドできない**ので、整数を埋め込む。
- `BEGIN IMMEDIATE` → SQL → `user_version` の更新 → `COMMIT` を同一接続で行う(`server/internal/store/migrate.go`)。
- DB の版がバイナリより新しければ `ErrSchemaTooNew` で起動を拒否する(前進のみ)。既存 DB に適用する前に `VACUUM INTO` でバックアップを取る。
- SQL ファイル(`0001_init.sql`)には `BEGIN` / `COMMIT` / `PRAGMA user_version` を書かない(ランナーが行う)。
- 複数の表を読んで 1 つの応答を作る読み取りは `store.View`(1 つの読み取り取引)で行う。書き込みは `store.Update`。

### 1.3 ローカル DB(SQLDelight)

- 版は `schema_version` テーブルで持つ(`PRAGMA user_version` は使わない)。
- `STRICT` は付けない(SQLDelight の既定方言の制約)。
- `item_version.seq` は端末で作って未送信の版では NULL。送信後に確定値で更新する。

---

## 2. UI フレームワーク固有(iOS / SwiftUI)

- 画面は共通部を直接呼ばず、機能ごとの `*Gateway` / `*Backend` のプロトコル越しに使う(`apps/ios/GilKaxa/Items/ItemsGateway.swift` など)。Kotlin への橋渡しは `Kotlin*Gateway` に閉じ、ViewModel はテストでモックに差し替える。
- 画面から暗号(`sodium` / `shared.crypto`)を import しない(`make check-layers`)。ハードコード色と URL の手入力欄は `make ios-check` が検出する。
- 組み立ては `gkx.app.wiring` の `AppFactory` / `AppRuntime` / `UnlockedVault` を通す。アイテムの入力検証は共通部の `ItemForm`、同期の表示は `SyncStatusInfo` を使い、Swift で再実装しない。
- `LoopbackServer`(`shared/app` の `wiring`)は DEBUG・テスト専用。端末署名を検証しないので本番のコードから使わない。Swift から触るのは `#if DEBUG` の `DebugLaunch.swift` だけ(`make ios-check` が `#if DEBUG` の外からの参照を検出する)(起動引数 `-gkxLoopback 1` / `-gkxFreshData 1` / `-gkxAutoLockSeconds`)。`-gkxDemoItems 1` は、解錠なしで画面を確かめるための見本(メモリ上の口。アイテム・保管庫・家族リカバリー)で、`-gkxDemoRecovery alert|undo` を足すと「自分への要求が進んでいる」「取り消せる完了が 2 件ある」の見本になる。Loopback の操作パネルの `debug.loopback.family.*` は、家族(父 = 管理者)と別の端末の役をプロセス内で動かす(招待・承認・復旧の開始と承認・48 時間の時計)。見本の画面は `-gkxDemoItems 1`(メモリ上の口。ゴミ箱 2 件・衝突 1 件・共有の保管庫「家族」を含む。`-gkxDemoRecovery alert|undo` で家族リカバリーの知らせも出す)。`-gkxSpikeS4 <件数>` は S-4 の計測の用意(合成のログインを App Group の `GilKaxa-S4` に作る。そのあいだ DEBUG の拡張はそこを読む。本体を普通に起動すると片付く。`docs/spikes/S-4.md`)。Loopback の「オンラインに戻す」は接続の復帰として自動同期を起こす。

---

## 3. 数値・順序の扱い

- 版の競合は時計ではなくサーバー採番の `seq` とベース版番号(`base_version`)で判定する。端末時計のずれで結果を変えない(決定論)。
- 逆行の判定は `seq` を基準にする。版番号と `seq` の両方を見る(`protocol/vectors/rollback_detection.json`)。
- 判定順は 権限(403)→ 存在(404)→ `base_version`(409)→ 鍵の世代(409 `stale_key_generation`)(`server/internal/service/item.go` と `shared/domain` の `VersionLedger` で同じ)。
- 409(`base_version` の不一致)に当たった未送信の編集は、アプリの組み立てでは後勝ちで上書きせず、衝突の写し(別のアイテム。暗号文の中の `conflict_of` が元のアイテムの ID)として送り、利用者が `ItemRepository.resolveConflict` で選ぶ(ADR-008 改訂。`SyncEngine` の既定は後勝ちのままで、`AppRuntime` だけが `KeepBothOnConflict` と `ItemConflictCopier` を渡す)。
- 削除が絡む 409 は黙って通さず「送れなかった変更」に回す: 最新が削除(tombstone)のアイテムに当たった変更は復活させない(理由 `deleted_on_server`。土台ありの編集は両方保持の組み立てだけ)。自分の削除が相手の編集に当たったら削除を通さない(理由 `edited_on_server`)。利用者が再送を選ぶと、最新の次の版として送る(どれも 2026-12-25 の人間の決定。ADR-008)。
- サーバーで時刻から状態が決まる読み取り(家族リカバリーの「受け取れる」・失効・取り消しの期限)は、store の注入時計 `store.Queries.Now()` を使う(`time.Now` を直接呼ばない)。
- 時刻は Unix 秒の整数で持つ。

---

## 4. データモデル変更時の規約

- サーバーのスキーマは前進のみ。変更は新しいマイグレーションファイルで行う(`0001_init.sql` を書き換えない)。
- 契約(`protocol/openapi.yaml` と `protocol/vectors/`)を変えたら、先にその両方を更新し、`make protocol-validate`、`make vectors-gen`、`make vectors-check`、`make server-test`、`./gradlew allTests` を実行する。ベクタの JSON は手で編集せず `generate.py` を直して再生成する。
- アイテムの AD には版番号が入る。409 の再投稿では暗号文を作り直す(`PayloadRebaser` が担う)。
- 鍵の包みは AD を取り違えない。`member.recovery_wrap`(member 72 バイト / admin 104 バイト)と `admin_sign_wrap` は AD の文字列だけが違う。ベクタの負例で AD の取り違えを検出する(`protocol/vectors/recovery_wrap.json`、`admin_sign_wrap.json`)。

---

## 5. UI 規約

§2 のとおり。色は `Theme/Theme.swift` のトークンを使う。文言・アイコン・配置・画面の構造は `docs/ui-glossary.md`(HIG 点検で決めた標準)に合わせる。

---

## 6. テストパターン

- サーバーのテストは `server/internal/*/*_test.go` に置く。ファジングは `make server-fuzz FUZZ_PKG=... FUZZ_TARGET=...`(`go test -fuzz` は 1 パッケージ・1 ターゲットしか指定できない)。
- `make server-test` はリポジトリ全体を読み取り専用で `/repo` にマウントし、`server/` だけを書き込み可にする。テストは `protocol/vectors/` を `../../../` から読むため、この配置が前提。
- iOS: `make ios-test`(Xcode と iPhone 17 のシミュレータが前提。`IOS_DEST` で変更)。共通部は `make ios-xcframework` で書き出した `GkxApp` を使う。XCUITest は `make ios-uitest`(DEBUG の起動引数 `-gkxLoopback 1` でプロセス内の模擬サーバー)と `make ios-uitest-server`(Docker の実 gilkaxad。無ければ Skip)。
- 結合: `make interop-test` と `make restore-interop-test` は Docker 必須(無いと Skip で exit 0)。Docker があるのに結合が Skip された場合は Makefile が失敗にする。
- 結合で失敗したテストの名前と例外は、`-q` でもコンソールに出る(`shared/sync/build.gradle.kts` の `testLogging`)。
- `make server-fuzz-all` は `Makefile` の `FUZZ_ALL` を順に回す。Fuzz の対象を足したらそこへ足す。
- サーバーのテスト用の口(時計を進める `/v1/test/advance-clock`)は、ビルドタグ `gkxtest` のファイルにだけ書く(`TestTestClockOnlyInTaggedFile` が検査)。配布するバイナリは `GILKAXA_TEST_CLOCK` を未知の環境変数として起動を拒む。確認は `make server-check-testhooks`。
- サーバーのテストで名簿を作るときは `t121RosterOf`(`server/internal/api/vaults_test.go`)を使う(名簿はメンバーの表と照合される)。
- 認証の例外(`RequireRecoveryWatch`)を使う経路を足すときは、`TestDecisionRevokedDeviceMayWatchAndCancelOnly` の負例にも足す。サーバーで NaCl を import してよいのは `internal/auth/family_seal.go` だけ(`TestNoNaClOrLibsodiumInDeps`)。
- Mac: `make mac-test`(署名なし。Keychain・App Group・Touch ID の実際の挙動は確かめられない)。Chrome 拡張: `make ext-test`(node のテスト)。
- Mac のテストは利用者の Mac の上で動く(シミュレータが無い)。テストのホストとして起動したアプリは本物の組み立てを作らない(`DebugLaunch.isHostingTests`。`GilKaxaApp` は画面を出さず、OS の候補ストアにも触れない)。テストのホストでの既定の置き場は一時ディレクトリ(`AppContainer.legacyDataDirectory`)。実物の Keychain を使うテストは最初に `TestKeychain.requireUsable()` を呼ぶ(署名なしの Mac では Skip。iOS では常に通る)。`MacHostSafetyTests` が確かめる。
- ローカル DB の移行のテスト(`shared/storage` の `SchemaMigrationTest`)は、古い版の DB を、その版のコミット済みの DDL の写しで作る(今のスキーマから列を引いて再現しない)。
- サーバーの時計を進める結合(`make family-recovery-interop-test`)は、端末側の署名の時刻も同じだけ進める(進めないと端末署名が時刻のずれで拒まれる)。iOS の 48 時間の XCUITest は Loopback の `LoopbackServer.advanceClock` で行う(実サーバーの配布するバイナリには時計を進める口が無いので通らない)。
- 30 日の削除(古い世代の版・ゴミ箱)の結合は、保存してある版を古くして起動し直すことで起こす(`DockerServer.restartWithAgedItemVersions`)。削除ジョブは起動の直後と 1 時間ごとにしか走らず、テスト用の時計は起動のたびに戻るので、時計を進めても起きない
- 応答を書き換えるテストで公開鍵を文字列置換すると、同じ応答の名簿の中の同じ値まで変わる。JSON のキーごと置き換える。
- Loopback(`LoopbackServer`)に固定の日付を置かない(その日付が過去になると、端末の時計で数える表示が合わなくなる)。版・メンバーの日時と招待の期限は実時刻(`itemClock`)。家族リカバリーの時計(`now`)は、作ったときの実時刻から始まり `advanceClock` でだけ進む(端末は応答の `now` との差で残り時間を出すので、進めた後に端末の時計とずれてよい)。
- Loopback の同期は `members` を返す(`LoopbackServer`)。同期の応答にメンバーが居ない前提のテストは見直す。
- 非暗号用の乱数は `NonCryptoRandomSource`(`shared/platform`)を使う。**暗号用途に使ってはいけない**。鍵・nonce・ソルトには `shared/crypto` の乱数を使う。

---

## 7. デザインシステム

`apps/ios/GilKaxa/Theme/Theme.swift`(`Palette` / `Symbol` / `Spacing`、`HeroIcon`)と `Assets.xcassets` が正。用語とアイコンの標準は `docs/ui-glossary.md`。アプリのアイコンは `apps/ios/scripts/render-app-icon.swift` の `cube`(鍵の箱。採用)で描く。原図は `apps/ios/design/AppIcon.svg`。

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
| 空の `ByteArray` で cinterop がクラッシュする | `addressOf(0)` は範囲外 | 空のときは 1 バイトのダミー領域を渡す(`appleMain` の `ByteArray.ptr`) |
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
| `make deps-scan` が到達しない脆弱性で失敗する | osv-scanner はロックファイル全体を見る(到達解析は govulncheck だけ) | 配布物に入らない・到達しないと確認できたものだけ `osv-scanner.toml` に理由と `ignoreUntil` を付けて除外する。期限が来たら見直す |
| gosec / govulncheck が `make server-vet` で失敗する | `server-vet` は go vet + govulncheck + gosec(`GOSEC_VERSION`)をまとめて実行する | 指摘は直す。到達しない脆弱性は理由を記録する |
| 何も変えていないのに `make server-vet` が失敗する | Go の標準ライブラリに脆弱性が報告され、修正版が出た(govulncheck は到達する呼び出しを検出する。例: 2026-12 の GO-2026-7052) | Go を修正版に上げる。上げるのは 4 か所: `Makefile` の `GO_IMAGE`、`tools/check-layers.sh`、`server/Dockerfile`(タグと digest)、`server/go.mod` の `toolchain` |
| CI の Docker の中の `go build` が `error obtaining VCS status: exit status 128` で落ちる(手元では通る) | `go build` は main パッケージに Git の情報を埋めるために `git status` を呼ぶ。コンテナの利用者とチェックアウトの所有者が違うと、git が断る(手元の Docker Desktop は所有者をそろえて見せるので起きない)。`go test` / `go vet` は埋めないので通る | `go build` には `-buildvcs=false` を付ける(`server/scripts/check-testhooks.sh`、`make server-build`。Dockerfile は `.git` が文脈に無いので元から埋めていない) |
| セルフチェックを足したら復元の結合テストが接続エラーで落ちた | 起動時のセルフチェックを待受ソケットを開く前に走らせ、コンテナのポートは開いているのにサーバーが待ち受けていない時間が延びた(推測) | 起動時の重い処理は `net.Listen` の後・`Serve` の前に置く(`server/cmd/gilkaxad/main.go`) |
| nil の通知先を渡したのに通知の処理が走って落ちる | nil の `*MailNotifier` をインターフェースの変数に入れると、インターフェースとしては nil でなくなる | 未設定のときはインターフェースに入れない(`server/cmd/gilkaxad/selfcheck.go`)。`internal/api` は `internal/ops` を import できないので、セルフチェックの結果は main が `api.SelfCheckStatus` に写して渡す |
| ログに秘密が出る | slog に任意の属性を渡せる | `ops.NewLogger` は許可リストの属性だけ値を出す。新しい属性は `logAllowedKeys` に足し、秘密を含まないことをレビューで確認する |
| 復元したサーバーに端末が黙って巻き戻される | 宣言なしで `restore_id` の変化を受け入れた | `restore_id` が変わったら同期を止め(`RestorePending`)、管理者署名の宣言を端末が検証してから巻き戻す(`RestoreAcceptance`)。巻き戻しで消える版は `restore_orphan` に退避して送り直す |
| 復元後のサーバーで証明書の指紋が変わり端末が接続できない | バックアップに証明書・鍵を含めていなかった | バックアップは DB・`cert.pem`・`key.pem`・`server_secret` を age で暗号化した `.tar.age`。復元先に既存の証明書・鍵があると拒否し、置き換えるときだけ `--force-keys` |
| `gilkaxad restore` が拒否される | 復元先に DB がある(常に拒否)/ 証明書・鍵・秘密がある(`--force-keys` が無い) | 空のデータディレクトリに復元する |
| iOS の指紋固定のテストが単体で失敗する | テストは Gradle がホスト側に立てる HTTPS サーバーに接続する | 必ず Gradle 経由で実行する(`./gradlew allTests`) |
| libsodium を ionspin で使おうとして保守が不安 | 保守者が実質 1 人。`String` パスワードもゼロ化できない | 採用しない(ADR-002)。公式 tarball を minisign 検証して自前ビルドし、JVM は JNA、iOS は cinterop(S-1b) |
| amd64 のイメージを Apple Silicon で起動すると TLS が `bad decrypt` で壊れる | qemu のエミュレーションの問題(`GODEBUG=cpu.all=off` で動く) | x86_64 の確認は CI のネイティブのランナー(`server-image-amd64`)で行う。回避策は CI に入れない |
| XCUITest で List の行の識別子が見つからない | `Section { ... }.accessibilityIdentifier(x)` は中の行すべてに x を付け、行の識別子を上書きする | 節の識別子は見出し(`header:` の `Text`)に付ける(`AdminView.swift`) |
| XCUITest で Form の下のほうの欄が見つからない | `Form` / `List` は画面の外の行を作らない(要素が存在しない) | `tapVisible` は要素ができるまで下へスクロールしてから押す(`UITests/Support/UITestSupport.swift`)。段が変わる画面は `.id(段)` で先頭から表示する |
| アイコン付きの `Label` に識別子を付けると、読み上げ・XCUITest のラベルが「警告」などアイコン名になる | 識別子が子のアイコン側の要素に付く | `.accessibilityElement(children: .combine)`(または `.ignore` + `.accessibilityLabel(文言)`)を識別子の前に付ける |
| シミュレータでキットの接続 QR を読めない | カメラが無い。QR は画像だけ | DEBUG ビルドだけ要素の値に文字列を載せる(`DebugAccessibilityValue`)。招待・キットの QR は DEBUG の貼り付け欄で入れる |
| 実機の iPhone が実サーバーに `-1200`(`-9802`)でつながらない | SPKI 固定で証明書を受け入れても、ATS が自己署名の証明書を止める。`localhost` の UITest には ATS がかからないので気づけない | `apps/ios/Support/Info.plist` で `ts.net` にだけ例外を付ける(ADR-017)。`AppTransportSecurityTests` が範囲を確かめる |
| 実機に入れるために Xcode で Team を選ぶと pbxproj に Team ID が入る | Signing & Capabilities の Team はターゲットの設定(pbxproj)に書かれる | Team ID は `apps/ios/Config/Local.xcconfig`(Git 管理外。`Base.xcconfig` が `#include?` で読む)に置く。pbxproj に入ったら `make ios-check` が失敗する |
| アイテムを保存した直後に iOS の「パスワードを保存しますか?」が出る | 伏せ字の欄(`SecureField`)に入力したまま画面を閉じると、iOS がログインとみなして自分のパスワードアプリへの保存を勧める。`textContentType(.oneTimeCode)` では止まらない(iOS 26 のシミュレータで確認) | カードのセキュリティコードは通常の `TextField` にする(伏せるのは詳細画面)。ログインのパスワード欄で同じことが起きるかは実機で確かめる(H14)。XCUITest が「押せない」で落ちたら、失敗時の画面の階層に `Sheet` が無いかを見る |
| 実機へのビルドが App Group の署名で失敗する | 本体のエンタイトルメント(`apps/ios/Support/GilKaxa.entitlements`)に App Group がある。プロビジョニングに同じ App Group が要る | Xcode の自動署名で登録する(Signing & Capabilities に App Groups が出る)。シミュレータと CI は Team なしで通る |
| 拡張が OS に登録されたかをシミュレータで確かめたい | 設定アプリを開かなくても分かる | `xcrun simctl install` の後に `xcrun simctl spawn <端末> pluginkit -m -p com.apple.authentication-services-credential-provider-ui`。`app.gilkaxa.ios.autofill` が出れば登録済み |
| iOS の資格情報の受け渡し(取り込み)の名前が文書と違う | 文書や記事の表記が揺れている | SDK の `AuthenticationServices.swiftinterface` と、シミュレータの `AuthenticationServicesCore` の文字列で確かめた値を使う: 活動の種類は `ASCredentialExchangeActivity`(本体の `NSUserActivityTypes`)、引き換えの番号は `userInfo[ASCredentialImportToken]`、拡張の宣言は `SupportsCredentialExchange` と `SupportedCredentialExchangeVersions`(`1.0`)。受け取りは `ASCredentialImportManager().importCredentials(token:)`(iOS 26.0 以降) |
| 手元では通る iOS のテストが CI でコンパイルできない | CI の Xcode(SDK)が手元より古い。新しい OS で引数が増えた初期化子など(例: `ASImportableCredential.Passkey` は 26.4 で `fido2Extensions` が増えた)は、`#available` では防げない(コンパイル時に無い) | 新しい SDK にしか無い API をテストで直接使わない。使うなら push の前に CI の Xcode の版を確かめる |
| JVM で作った P-256 の秘密鍵の PKCS#8 が 67 バイトで、保存できない | JCA の `getEncoded` は公開鍵を省く。GilKaxa は公開鍵つきの形だけを受け入れる(ADR-019 (b)) | X・Y・S から 138 バイトの形を組み立てる(`P256.generatePkcs8`)。テストで合成の鍵を作るときも 138 バイトにする |
| iOS で PKCS#8 の P-256 の秘密鍵を SecKey にできない | SecKey の楕円曲線の秘密鍵は PKCS#8 を読まない | `04 \|\| X \|\| Y \|\| K`(97 バイト)に並べ替えて `SecKeyCreateWithData` に渡す。DER の署名は `kSecKeyAlgorithmECDSASignatureMessageX962SHA256`。属性の辞書は `CFDictionaryCreateMutable` に `kSecAttr…` をそのまま入れる |
| 公開鍵がすり替わった・秘密の値が 0 や位数以上の P-256 の鍵を iOS が受け入れる | `SecKeyCreateWithData` は公開鍵と秘密の値の対も、値の範囲も確かめない(シミュレータで確認) | 読み込みの成否を信用しない。「署名して、入っている公開鍵で検証する」で確かめる(`P256.sign` が毎回行う) |
| ツールバーのボタンに重ねた印(`overlay`)が出ない | ツールバーは `Label` からアイコンだけを取り出して描くので、`Label` に重ねたものは描かれない | `Image` に重ねる(`AdminEntryBadgedButton`) |
| Loopback の XCUITest で「キットで新しい端末を登録」が「予期しないエラー」になる | `LoopbackServer` に `/v1/auth/challenge`・`/v1/auth/enroll-device` が無い | 同じ人の 2 台目が要るシナリオは実サーバーの XCUITest(`make ios-uitest-server`)で行う。Loopback で 2 台の編集の衝突を起こすときは、共有の保管庫の 2 人で起こす(`debug.loopback.family.sharedLogin` / `.fatherEdit`) |
| 操作パネルの相手役(父など)の操作が `locked` で失敗する | 相手役の解錠中のセッションも、無操作が続くと自動ロックされる。XCUITest が遅い実行(画面が静まるのを 60 秒ずつ待つ「App animations complete notification not received」が続く。何が動き続けているかは不明)になると、その時間を超える | 相手役は `LoopbackHarness.peerFactory` で作る(自動ロックまでを 30 日にする) |
| 導入を終える XCUITest が、一覧の前でシートに止められる | 導入の直後に「次の設定」の案内(`SetupGuideView`)が出る | `AppLauncher.launch` は既定で `-gkxSkipSetupGuide 1`(DEBUG)を付ける。案内のシナリオだけ `setupGuide: true` で起動する |
| 承認待ちの人が家族リカバリーの画面を開くと「サーバーとやり取りできませんでした」と出る | 承認待ちの人には、サーバーが `GET /v1/recovery/config` を 403 `member_not_approved` で拒む。Swift からは拒否のコードが見えない(`RecoveryErrorApi` の中身の型は書き出されない) | 読み取りが失敗したら、Kotlin の `setupGuide` の判定(`WAITING_FOR_APPROVAL`)を聞いて「承認を待っています」に倒す(`KotlinRecoverySetupGateway.overview`) |
| 自動入力拡張(`apps/ios/AutoFill/`)で、本体の `Theme` や `PlatformCompat` の名前が見つからない | 拡張のターゲットに入るのは `AutoFill/` と `Shared/` だけ(`GilKaxa/` は入らない)。iOS と Mac の拡張は同じソースを使う | 本体と拡張の両方で要るものは `Shared/` に置く(`BiometryWording`、macOS 用の修飾子の代わり `ViewCompat.swift`)。OS の差は `#if os(...)`(Mac の拡張は `NSHostingController`・`loadView` で大きさを決める・保存の入口は iOS だけ) |
| 中継ヘルパー(`GilKaxaNativeHost`)のテストで、応答が返らずに終了コード 0 で終わる | テストが要求を書いた直後に stdin を閉じている。ヘルパーは stdin の EOF を「拡張が先に切断した」と読み、応答を待たずにソケットを閉じる | Chrome と同じく、応答が返るまで stdin を開けておく(`NativeHostTests.runHost`。先に切る検査だけ `closeStdinEarly`) |
| Chrome 拡張の受け口・ヘルパーのテストでソケットを作れない | UNIX ドメインソケットのパスは 104 バイトまで。`NSTemporaryDirectory()` の下は長い | テストのソケットは `/tmp/gkx-…/host.sock` に置く。本番のパスは `BridgeWire.socketPath()`(App Group のコンテナ直下。署名なしのビルドでは nil = 待ち受けない) |
| `make mac-bridge-test` が node を見つけられない・`make mac-test` の中で結合が Skip される | テストのプロセスの PATH に node の場所が入らない | `make mac-bridge-test` は `command -v node` の結果を `TEST_RUNNER_GKX_NODE` で渡す(xcodebuild は `TEST_RUNNER_` を外してテストへ渡す)。`make mac-test` の中では `/opt/homebrew/bin`・`/usr/local/bin`・`/usr/bin` を探し、無ければ Skip |
| 拡張のテストの偽物(`apps/extensions/chrome/test/fakes.js`)を変えたら `make mac-bridge-test` が落ちる | 結合の運転役 `tools/chrome-bridge-test/run.mjs` が `fakeChrome` と `input` を読む | 偽物の形を変えるときは `run.mjs` も直し、`make mac-bridge-test` を回す |
| DEBUG の操作パネルに行を足したら、別の XCUITest が要素を見つけられなくなった | List は画面の外の行を作らない。途中に行を足すと、既存の行が画面の外へ出る | 行は最後に足す。起動引数で済むならパネルに足さない(`-gkxSelfCheck bad\|ok`)。テストは `tapVisible(in:)` で押す |
| XCUITest のランナーが起動前に kill される・途中で打ち切られる | 同じ derivedData への xcodebuild の同時実行、または同じ Mac のほかのプロジェクトのビルドとテスト(load average が高い) | iOS のビルドとテストは同時に 1 つ。専用のシミュレータを ID で指定して(`IOS_DEST='platform=iOS Simulator,id=<UDID>'`)使い、負荷の低いときにフォアグラウンドで回す。並行して回すなら derivedData を分ける |
| メンバー一覧が再起動で消える | `LocalSyncStore.members`(同期の応答のサーバーの申告)はメモリのみ | 起動後の同期で再取得する。共有の判断には使わない(検証できた名簿をローカル DB の `roster_state` / `roster_member` に保存して使う) |
| 既存のベクタに 1 件足しただけで Kotlin のテストが落ちる | 件数を固定で確かめるテストがある(`KeyHierarchyTest` の `item_aead`) | 既存のファイルに足さず、新しいベクタのファイルに置く(例: `key_rotation.json`) |
| ベクタのスキーマを直したら差分が全行になる | `protocol/vectors/schema/vector-file.schema.json` は手書きの書式 | JSON として書き戻さない。変える kind の定義だけを文字列で差し替える |
| ベクタの JSON が 64 KB を超えると JVM のテストがコンパイルできない(`UTF8 string too large`) | クラスファイルの文字列定数は UTF-8 で 65535 バイトまで | `shared/crypto/build.gradle.kts` の `generateVectorSources` が自動で分割する(手で分けない) |
| 「包みが残っていない」ことの検査が空振りする | `store.ListKeyWraps` の引数は(メンバー, 保管庫)の順。逆に渡すと 0 件が返る | 引数の順を確かめる。0 件を期待するテストは、先に 1 件以上ある状態でも確かめる |
| スキーマ版や規約バージョンを上げたら関係ないテストが落ちる | 固定値で確かめているテストがある(`store_test`・`restore_test`・`main_test`・各 `NewRouter(Deps{Proto: …})`) | 上げるときに一緒に直す |
| `store.Clock` を `==` で比べると panic する | `ClockFunc`(関数の型)が入っていると、インターフェースの比較が実行時に落ちる | 時計は比べない(nil かどうかだけを見る) |
| 配布するイメージに `GILKAXA_TEST_CLOCK=1` を付けると起動しない | 配布するバイナリには時計を進める口が無く、未知の `GILKAXA_` 変数として起動を拒む(意図どおり) | 時刻に依る結合は、タグ `gkxtest` で作ったバイナリで行う |
| `server_secret` を戻さずに DB だけ復元すると、家族リカバリーが使えない | サーバーの断片は `server_secret` 由来の鍵で封じて DB に置く | バックアップ(`.tar.age`)から 4 つをまとめて戻す。セルフチェックの `family_recovery` が開けない件数を知らせる。戻せなければ各自が設定し直す |
| Mac のリンクで `_sqlite3_load_extension` などが未定義になる | SQLDelight のネイティブドライバが、macOS の SDK の libsqlite3 に無い関数への参照を持つ(使わない) | Mac のターゲットは `DEAD_CODE_STRIPPING = YES`(ADR-021) |
| iOS のビルドが libsodium の `.a` が無くて失敗する | 共通部に macosArm64 を足したので、iOS のビルドでも `macos-arm64-static` の libsodium が要る | `shared/crypto/native/build-libsodium.sh`(引数なしで 4 ターゲット) |
| iOS と macOS のネイティブのテストが互いの後始末で落ちる | 同じ Gradle のビルドで両方のテストが走る | テスト用の後始末の Gradle タスクを 2 つのターゲットで共用しない |
| macOS で Keychain の項目がログイン Keychain に入る | SecItem に `kSecUseDataProtectionKeychain` を付けていない | すべての SecItem の問い合わせに付ける(iOS は無視する。ADR-022)。`tools/check-keychain.sh`(`make ios-check`)が検査する |
| 署名なしの Mac のビルド・テストが、利用者の共有の置き場(`~/Library/Group Containers/…`)に触れる | macOS の `containerURL(forSecurityApplicationGroupIdentifier:)` は、エンタイトルメントが無くても場所を返す(iOS は nil) | 使う前に署名のエンタイトルメントを確かめる(`SharedContainer.hasAppGroupEntitlement`。無ければ nil を返す) |
| 署名なしの Mac のビルドで Keychain への書き込みが -34018 になる・「使えるか」の判定が誤る | data protection keychain にはエンタイトルメントが要る。読むだけの問い合わせは署名なしでも「見つからない」を返すので、読めたかどうかでは判定できない | 使えるかは署名のエンタイトルメントで判定する(`TestKeychain.requireUsable`。項目を作って試さない) |
| `make ios-check` が、DEBUG の中のはずの `LoopbackServer` の参照を検出する | `apps/ios/scripts/check-ios-rules.sh` は `#elseif DEBUG && os(macOS)` を DEBUG の中と認識しない | `#if DEBUG` の中で `#if os(...)` に分ける |
| OS ごとの差を pbxproj の除外(ターゲットごとのファイルの出し入れ)で分けて、どのファイルがどちらに入るか追えなくなる | 除外はプロジェクトファイルの中にしか現れない | ファイル単位の `#if os(...)` と `Theme/PlatformCompat.swift` に寄せる |
| 自分のコミットに、ほかの人の変更が紛れる(またはその逆) | 索引に載せた変更(`git mv` / `git add`)は、次に誰がコミットしても入る(同じ作業ツリーを複数のエージェントが使う) | コミットの前に `git diff --cached --stat` を見る |
| シミュレータが見つからず `make ios-test` が始まらない | 新しい iOS のランタイムが入ると、`name=` の宛先は OS:latest を探して見つからない | 宛先は ID で指定する(`IOS_DEST='platform=iOS Simulator,id=<UDID>'`) |
| 結合のテストが、サーバーを起こした直後の最初の要求で接続エラーになることがある | 公開したポートは、中のサーバーが待ち受ける前に Docker が開く(TCP がつながっても、すぐ切られる) | 起動は待ち受け開始のログで待つ(`DockerServer.waitUntilServing`、`apps/ios/scripts/uitest-server-control.py` の `start_container`。ログの文言 `待受を開始しました` に依る) |
| Chrome 拡張の入力がページで `ReferenceError` になる | `chrome.scripting.executeScript` は関数の本文だけを送る | `apps/extensions/chrome/fill.js` の関数は、外の名前(import・ファイルの上の定数)を参照しない |
| XCUITest で、List の行の中の `Menu` の項目が見つからない | 行の中のメニューの項目は、開いても要素として見つからない | 行の中に `Menu` を置かず、sheet で選ばせる(別の保管庫へ移す先は sheet の一覧にした) |
| XCUITest で、画面の下のボタンを押した後の失敗の表示が見つからない | 失敗を `Form` の先頭に出すと、画面の外の行になり要素が作られない | 失敗は、押したボタンのそばに出す |
| `fullScreenCover(isPresented:)` を閉じても、画面が前の状態のまま | `fullScreenCover(isPresented:)` に `$x` で渡しただけの `@State` は、変わっても body を読み直さない(推測。確かめたのは、閉じた後も入口の文言が変わらなかったことと、`onDismiss` で読み直すと直ったこと) | `onDismiss` で読み直す |
| 覆いを閉じた直後に出すはずの別の覆いが出ない | 覆いが閉じるのと同時に、別の覆いを出そうとしている(推測。再現はしていない。導入の画面の覆いが閉じる時に重なるので、先に避けた) | 同時に出さない。根の画面の置き換えで出す(家族リカバリーの完了の直後の、新しいキットの保存の画面。`RootView` の `RecoveryOverlay`) |
| XCUITest で、Form の `.pickerStyle(.inline)` の選択肢が見つからない | 選択肢は Button として現れる(セルや静的なテキストではない) | `buttons[...]` で探す |
| XCUITest で、List の行の中の `Text` の識別子が見つからない | 行の入れ物(`VStack`)に識別子を付けると、中の要素の識別子が見えなくなる(節だけでなく行の入れ物でも起きる) | 入れ物には付けず、確かめたい要素に付ける(`TrashContent`) |
| XCUITest で、`ContentUnavailableView` に付けた識別子が見つからない | 原因は未確認(空の状態の識別子 `trash.empty` が見つからなかった) | 空の状態は、消えるはずの要素が消えたことで確かめる(`waitForDisappearance`) |
| List の `Section` に付けた `.sheet` が出ない | `Section` に付けた sheet が出なかった(XCUITest で sheet の中の要素が見つからず、行へ移すと出た。仕組みは未確認) | sheet と alert は、行(ボタン)か List の外側に付ける(`ItemTagsSection`・`ItemVaultSection`) |
| Loopback の XCUITest で、ゴミ箱の残りが 30 日を超える(「あと 51 日」) | 模擬サーバーの時計が端末より 3 週間ほど進んでいて、削除の時刻がその時計で付く。残りは端末の時計で数える | XCUITest では日数の数を確かめない(数え方は単体テスト `ItemCareTests`) |
| Mac の無人のテストで、キットの PDF を書くところが 513(書き込みの権限が無い)で落ちることがある | `KitDocument.writePDF` は `.completeFileProtection`(ロック中は読めない保護)を付けて書く。Mac の画面がロックされているあいだは作れない(推測) | Mac のテストは保護なしで一時ファイルに書く(`MacOnboardingTests`)。本体の書き方は変えない |
| Mac の画面の取得(スクリーンショット)に、ほかのウインドウや画面全体が写る | 画面全体や範囲の指定で撮っている | ウインドウ ID を指定して撮る(`screencapture -l <ウインドウ ID>`) |
| QR の読み取りが、中身が空の QR で「読めた」として先へ進む | OS(CoreImage)は空の文字列の QR も検出して返す | 読み取り側で、空の文字列は「読めなかった」に倒す(`QRFileReader` の `nonEmpty`) |
| XCUITest で、sheet の中の画面の「戻る」を押しても戻らない | `app.navigationBars.buttons.element(boundBy: 0)` は、sheet の後ろの画面のナビゲーションバーのボタンに当たる | バーを名前で指定する(`app.navigationBars["家族リカバリー"].buttons…`) |
| XCUITest で、`confirmationDialog` を付けたボタンを識別子で数えると、確認が出ているあいだ数が増える | ボタンの識別子が、確認の中のボタンにも付く(推測。数が 1 → 3 になった) | 識別子に加えて文言でも絞る(`identifier BEGINSWITH … AND label == …`)。確認の中のボタンは文言で押す |
| XCUITest が CI の最初のテストで「Neither element nor any descendant has keyboard focus」で落ちる(手元では通る) | 起動した直後のシミュレータでは、欄を押しても入力先にならないことがある | 入力は `replaceText` / `focus(in:)`(`UITests/Support/UITestSupport.swift`。入力先になるまで待ち、ならなければ押し直す)を通す。欄を押してすぐ `typeText` を呼ばない |
| 手元では通る Swift のテストが CI でコンパイルできない(`function is unused`) | 関数を返す関数の結果を捨てる呼び出しは、CI の古い Swift では `@discardableResult` を付けてもエラーになる | 結果を使わない口と使う口に分ける(`BridgeTests` の `send` / `sendKeepingDisconnect`) |
| Chrome 拡張の zip にファイルが入っていない | zip に入れるファイルは一覧で決めている | `apps/extensions/chrome/scripts/package.sh` の一覧に足す |

## 9. shared の規約

- UUID は小文字 16 進・8-4-4-4-12 だけを受理する(`gkx.domain.isCanonicalUuid`)。
- ローカル DB は seq が別の版と衝突すると `SeqConflictException` を投げる(行を黙って消さない)。KDF パラメータは `KdfParams.isAcceptable` の上下限内だけ受理する。
- 自動同期は `gkx.app.wiring.AutoSync` が担う(Swift で再実装しない)。きっかけは 解錠の直後・書き込みの成功後(1.5 秒のデバウンス)・前面への復帰(`AppRuntime.onForeground()`)・接続の復帰(`onNetworkAvailable()`。iOS は `NetworkMonitor`)と、オフライン・失敗のあいだの再試行(30 秒〜5 分の指数バックオフ)。ロック中、端末の無効化(`DEVICE_REVOKED`)・指紋の不一致・規約バージョンの範囲外・巻き戻しの疑いでは自動で走らせない。承認待ち・復元の確認待ちは時間では再試行しない。JVM では既定で無効(`autoSyncDispatcher` が null)
- 自動ロックの期限を延ばすのは利用者の操作の入口(`UnlockedSession.touch()`)だけ。鍵を開く処理、同期のたびの一覧の読み直し(`ItemRepository.list` / `restoreMarkedItems`)、409 の作り直しは `ensureUnlocked()` で確かめるだけにする(自動同期で解錠が続かない)
- SK は端末に置く(`Wiring.secretKeys`。iOS は `KeychainSecretKeyStore`、JVM・Loopback はメモリ)。`UnlockGate.unlockWithPassword` は SK が空なら端末の SK を使い、入力された SK で解錠できたらそれを置く。導入・キットでの登録・復旧の完了(`finishOnboarding(enableBiometrics)` など)は SK を置き、指定があれば生体の口にも鍵を預ける。iOS は生体が使えれば `true` を渡す。XCUITest は導入で Face ID が入らないよう、各テストの最初にシミュレータの生体を未登録にする
- クレジットカード(`CreditCardItem`)の番号の保存値は半角数字だけ(8〜19 桁)。区切りと伏せ字(`•••• 1111`。下 4 桁だけ)は `CardNumber` が表示のたびに作り、保存値に戻さない。Luhn に合わない番号は警告だけで保存は拒まない(`ItemForm.cardNumberLooksMistyped`)。有効期限の保存値は `YYYY-MM`(入力は `MM/YY` も受け、表示は `MM/YY`。`CardExpiry`)
- 他のアプリからの取り込みは `gkx.app.importer` を通す。橋渡し側(iOS は Swift)は取り込み元の型を中立モデル(`ImportedItem` / `ImportedCredential`)へ写すだけにし、変換・重複まとめ・除外の判断は `ImportPlanner.plan`(純粋関数。同じ入力から同じ計画)に置く。CXF の JSON は解析しない(iOS の受け渡しは OS の型で届く。ファイルからの取り込みは今後)。パスキーは取り込まず再登録の案内に入れる(S-7 と ADR-019 の後に見直す)。扱わない種類・規則に合わない値は黙って捨てず `ImportPlan.excluded` に理由つきで入れる。同じサイト(URL のホスト)で同じユーザー名のログインは新しい方へまとめ、パスワードが違っていたら `MergedGroup.passwordsDiffer` で知らせる。iOS は `CredentialExchangeMapper`(OS の型 → 中立モデル。パスキーの秘密鍵は Kotlin へ渡さない)と確認画面 `ImportView`(承認するまで書かない)。DEBUG の確認画面は受け取ったデータの形(件数・版・長さだけ)を出す(実機の確認 S-7 用)。見本とテストは合成の値だけ(実データを入れない)。書き込みは `UnlockedVault.planImport`(計画。何も書かない)→ 利用者の承認 → `applyImport`(個人保管庫へ。送信待ちに積む)の 2 段。すでに保管庫にあるもの(同じサイトとユーザー名のログイン、または内容がすべて同じアイテム)は取り込まず `ImportPlan.alreadyPresent` に入れ、保管庫の値は上書きしない(同じ取り込みを繰り返しても増えない)
- iOS の端末のデータ(`gilkaxa.db`・`account.json`)は App Group `group.app.gilkaxa` のコンテナに置く(自動入力拡張と共有。ADR-018)。M1 の置き場(本体のサンドボックス)からは起動時に `DataDirectoryMigration` が移す(複製 → 照合 → 置き換え → 旧い場所の削除。DB を開く前に呼ぶ)。移せない・App Group が使えないときは旧い場所を使い続ける。拡張と共有する Keychain の項目は生体の口だけ(アクセスグループ = App Group の名前)。SK と端末の署名鍵は共有しない。M1 で預けた生体の口は、次に生体で解錠できたときに共有の置き場へ置き直す(`shareIfNeeded`)
- 自動入力の照合は `gkx.domain.UrlMatch.matches(保存した URL, 開いているサイト)` だけで決める(Swift で比べない)。ホストの一致か、開いている側が保存した側の下位ドメイン。区切りは `.`、IP とラベル 1 つのホストは完全一致、保存が `https` で開いているのが `http` なら出さない。公開サフィックスの一覧は使わない
- 自動入力拡張は `gkx.app.wiring.AutoFillReader.open(置き場)` → 生体の口から読んだ個人秘密鍵で `unlock` → `AutoFillSession`(候補の一覧と、選ばれた 1 件の値)だけを使う。DB は `LocalDb.openExisting`(作成・移行・書き込みなし。版が違えば開かない)で開き、同期もしない。使い終わったら `close`(鍵をゼロ化)。QuickType バーの候補は、本体が OS の候補ストアへ預ける(`CredentialIdentitySync`。載せる一覧は `UnlockedVault.autoFillIdentities` = URL のあるログインのサイトとユーザー名。パスワードは預けない)。解錠中に同期の状態が変わるたびにそろえ、ロックでは消さず、未導入・端末鍵なし・端末の無効化で全部消す。拡張へは `recordId`(保管庫 ID/アイテム ID)が戻り、`AutoFillSession.credential(recordId)` で引く
- ワンタイムコードの自動入力(FR-016。iOS 18 以降の API。拡張の Info.plist の `ProvidesOneTimeCodes`)は、パスワードと同じ経路を通る: コードの欄では `prepareOneTimeCodeCredentialList` → 生体 → コードの設定があるログインだけの一覧 → `AutoFillSession.oneTimeCode`(計算は Kotlin。パスワードは取り出さない)→ `completeOneTimeCodeRequest`。OS の候補ストアには、コードの設定があるログインを `ASOneTimeCodeCredentialIdentity` でも預ける(サイトと表示名だけ。設定の中身は預けない)。iOS 17 にはコードの欄の入口が無い(代わりの手段は入れていない)
- パスキー(`PasskeyItem`。ADR-019)の秘密鍵は PKCS#8 の DER で、アイテムの JSON には標準の Base64 で入れる。保存できるのは `Pkcs8P256.looksValid`(形だけの検査。暗号の計算はしない)に通る鍵だけ。画面向けの `ItemForm` は種類 `PASSKEY` で名前・サイト・ユーザー名だけを持ち、秘密鍵を運ばない(Swift に渡さない)。そのため `ItemForm` からは保存できず(`validate` が `kind` の違反を返す)、iOS の詳細画面は編集を出さない。削除のときは「サイトの設定でも削除してください」と案内する
- パスキーの鍵と署名は `gkx.crypto.P256`(OS の API。曲線の計算を Kotlin で書かない)、応答の組み立ては `gkx.app.passkey.PasskeyAuthenticator`(`create` = 鍵とクレデンシャル ID と登録応答、`assertion` = 利用の応答)。鍵の形の判定は `P256.isAcceptablePkcs8` の 1 か所(`Pkcs8P256.looksValid` は委譲)。`assertion` と `create` は本人確認(生体かパスワード)の直後にだけ呼ぶ(UV を常に申告するため)。`rpId` は OS が渡した値をそのまま使い、アイテムの `relyingParty` から作らず、正規化もしない。候補の照合も OS の RP ID との完全一致にする(`UrlMatch` の下位ドメインの一致を使わない)。期待値は `protocol/vectors/passkey.json`
- 拡張のパスキーは `AutoFillSession` の `passkeyCandidates` / `passkeyAssertion` / `registerPasskey` だけを使う(ADR-019 (j))。登録は受け渡し領域(`PasskeyInbox`。ADR-018 (f))に書き終えてから `Registered` を返し、拡張は DB に書かない。本体の取り込みは `AppRuntime` が解錠の直後と前面への復帰で行う(Swift から呼ばない)。受け渡し領域を消す処理を「導入の完了」に入れてはいけない(復旧で取り込み前のパスキーを失う)。XCUITest で「拡張が登録した状態」を作るのは Loopback の操作パネル(`debug.loopback.stagePasskey`)
- 管理者向けのサーバーの異常は `ServerHealth`(判定)と `ServerHealthMonitor`(読むきっかけ = 管理者の解錠の直後と前面への復帰。60 秒以内は読み直さない。ロックで消す。自動ロックの期限を延ばさない)が持つ。Swift は表示だけ。`self_check` の `id` / `code` は文字列のまま扱う(列挙にしない。同期の応答で未知の列挙の値を受けると同期全体が止まるのと同じ落とし穴を作らない)
- 拡張の画面(`apps/ios/AutoFill`)は、呼ばれるたびに生体を求め、生体が通るまで候補も値も出さない。QuickType バーの候補が選ばれたときも「画面が要る」と答えてから生体を通す(`provideCredentialWithoutUserInteraction` では値を返さない)。開けない理由(未導入・本体で未解錠・生体が使えない・生体の登録の変更・DB の版が違う)はまとめて「GilKaxa を開いて解錠してください」に倒す。画面を閉じるときに鍵をゼロ化する
- 401 `device_revoked` は `SyncStatusKind.DEVICE_REVOKED`(他の 401 は `AUTH_FAILED`)。
- 端末の無効化は置き場の印 `device-revoked`(`DeviceRevokedMark`。中身は端末の ID。ADR-018 (g))にも残す。本体が同期か家族リカバリーの見張りで知ったときに置き、`AutoFillReader.open` は印が有れば `AutoFillUnavailable.DEVICE_REVOKED` で開かない。消えるのは、新しい端末として登録したときと、同じ端末の同期が通ったときだけ(家族リカバリーの取り消しでは消さない)。値を出す入口を足すときは、この印を見る(`AutoFillReader.open` を通すか `DeviceRevokedMark.isSet`)
- 同期の状態は `Incomplete` / `AwaitingApproval` / `MemberDisabled` を持つ。拒否された変更は `retryRejected` / `discardRejected` で利用者が選ぶ。承認待ち・無効のメンバーの書き込みはクライアントが保留し、承認後に送る。
- リカバリーキットと接続 QR には管理者署名公開鍵 `ak` が入る(新端末登録・復旧での信頼の起点)。
- libsodium の版(1.0.22)は読み込み時に照合する。
- ワンタイムコードは `gkx.crypto.Otp`(HMAC は OS 標準。ADR-005)で計算し、`otpauth://` の解析は `gkx.domain.TotpUri`、設定はログインの `totp`(URI の文字列のまま保存)に置く。アルゴリズム名は `OtpAlgorithm.fromWire` だけが解釈する(`shared/crypto` の外で綴ると `checkNoPrimitivesOutsideCrypto` が失敗する。テストの文字列も対象)。時刻は引数で渡す。`ItemForm` / Swift の `ItemDraft` は `totp` を運ぶ(編集で消さないため)。画面は `ItemForm.totpCode(unixSeconds)` でコードと残り秒数を得る(Swift で計算しない)。設定キーだけの入力は保存のとき URI にそろう
- 共有の保管庫(ADR-020)のユースケースは `gkx.app.vault` の `VaultSharing`(`VaultSharing.kt`)に置く(作成・メンバーの追加と除外・権限の変更・鍵の作り直し・抜ける)。包む相手の公開鍵は、検証できた名簿で `active` の人のものだけを使い、包む直前に名簿を読み直す(読めない・受け入れられない名簿なら包まない)
- 共有の保管庫の鍵は、送り主つきの包み(`gkx.crypto.VaultKeyWrapV2`。中は `AuthBox`)だけを開く。使ってよい送り主かは `gkx.domain.WrapSenderRule.decide` だけで決め、開けて中の保管庫 ID と世代が合ったときに、受け入れた送り主を `wrap_acceptance` に記録する(受け入れ済みの世代は、同じ送り主の包みだけを使い続ける)。判定は `UnlockedSession` の中に閉じ、Swift で比べない
- 自動入力拡張は新しい包みを受け入れない(`UnlockedSession` の `recordWrapAcceptance = false`。DB を読むだけなので記録できない)。拡張で読めるのは、本体で 1 度開いた世代の共有の保管庫だけ
- 封じ直し(鍵を作り直した後、古い世代の版を新しい鍵で封じて送る)は `ItemRepository.planReseals`。同期エンジンが pull の後に呼ぶ(`gkx.sync` の `Ports.kt` の口)。画面や Swift から呼ばない
- 封じ直しの版の更新者・更新日時の表示は `gkx.domain.ResealAuthorship.displayed`(サーバーが版に入れる `original_author_member` / `original_created_at` を使い、無ければ手元に残っている封じ直しでない最新の版。Swift で求めない。期待値は `protocol/vectors/item_retention.json` の `display`)。サーバーは古い世代の版を上書きから 30 日で消すので、前の版が手元に有る前提にしない
- 同期の応答の未知の `kind`・未知の列挙の値(役割・状態)は、適用せずに読み飛ばす(`SyncChange.Unknown`。警告に残す。同期全体は止めない)。形の違反は従来どおり拒む
- 管理者が署名する名簿は `gkx.app.admin` の `RosterPublisher` が組み立てる。載せるのは、保存済みの検証済みの名簿の人、管理者自身、指紋を読み合わせて今承認する人、`approval_sig` が端末の管理者署名公開鍵で検証できる人だけ。サーバーが申告しただけの人・公開鍵には署名しない
- 家族リカバリー(ADR-004 改訂)は `gkx.app.recovery` に置く。暗号は `gkx.crypto.FamilyRecovery` / `FamilyShares`、状態の判定は `gkx.domain.RecoveryRequestState.effective`(保存された状態・要求の時刻・サーバーの時刻から決める。Swift で時刻から状態を計算しない)、照合の語は `VerificationWords`。復旧の QR は `RecoveryQr`(書式は契約の `POST /v1/recovery/requests` の説明)
- 家族リカバリーの入口: 見張り・停止・取り消しは `AppRuntime`(`familyRecoveryStatus` / `cancelFamilyRecovery` / `undoFamilyRecovery` = いちばん新しい完了を取り消す / `undoFamilyRecoveryOf(requestId, …)` = 状態の `undos` から選んだ完了を取り消す。解錠は要らない。無効化された本人の端末でも、完了の後の無効化なら読めて取り消せる)、設定・承認は `UnlockedVault`(`setFamilyRecoveryApprover` / `removeFamilyRecovery` / `previewRecoveryApproval` / `approveRecovery`)、新しい端末は `AppSetup`(`beginFamilyRecovery` / `pendingFamilyRecovery` / `abandonFamilyRecovery` / `finishFamilyRecovery`)
- 家族リカバリーの残り時間は、応答の `now`(サーバーの時計)から求めた残り秒数と、読んでからの経過秒数で計算する(`remainingSeconds(経過秒数)`。端末の時計の絶対値を使わない)。状態の文字列は列挙にせず `RecoveryStage.of` で読む(未知の値は `UNKNOWN`。同期を止めない)
- 管理者の「家族の削除」と「持ち主の居ない保管庫の指名」の入口は `UnlockedVault`(`familyRemovalPreviews` / `familyRemovalPreview` = 削除できる相手かと確認に出す内容、`removeFromFamily` = 削除して続けて同期し、いま持ち主の居ない保管庫を返す、`ownerlessVaults`、`appointVaultOwner`。型は `FamilyAdminModels.kt`)。削除できる相手か・指名できる相手かは Kotlin が決める(Swift で役割や状態を比べない)。確認に出す保管庫の数は、管理者の端末が入っている保管庫の範囲だけ(管理者には、入っていない保管庫のメンバーが見えない)。指名された人が鍵を作り直せるのは、持ち主が居るうちにその保管庫を 1 度開いた端末だけ(無効になった送り主の包みは、新しくは受け入れない。`WrapSenderRule`)
- 共有の保管庫の色とアイコン(FR-021 の 1 つ目)は、保管庫の情報(`meta_blob` の暗号文の中。`VaultMeta`)の任意の `color` / `icon` に、`VaultAppearance` の一覧の ID を入れる。ID は保存済みの値なので変えない・消さない(足すのは末尾に)。選べる一覧は `UnlockedVault.vaultColorChoices()` / `vaultIconChoices()` から出し、Swift は ID → 実際の色と SF Symbol の対応だけを持つ(一覧を Swift に書かない)。読むときは、欠けている・一覧に無い値を「指定なし」(`VaultSummary.color` / `icon` が null)とし、作るときは一覧に無い値を拒む。選べるのは作成のときだけ(`createSharedVault(name, color, icon)`。`meta_blob` を置き換える API は作成と鍵の作り直しだけ)。鍵の作り直しは平文をそのまま新しい鍵で封じる(`openPlain` → `sealPlain`。知らないキーも落とさない。名前から組み立て直さない)
- 共有の保管庫の「パスワード変更を促す一覧」(FR-022 の 3 つ目。ADR-020 判断 5)は `UnlockedVault.sharedVaultPasswordReview(vaultId)` / `sharedVaultPasswordReviews()`(個人の保管庫の一覧 `passwordChangeReview` とは別)。対象の保管庫と出すアイテムは Kotlin が鍵の世代で決める(Swift で世代や日時を比べない。切り替えの時刻は端末に無い): 今の世代より古い鍵で封じた版か封じ直しの版を持つログインとパスキーを出し、ログインは切り替えの前の最後の版とパスワードが違えば外す。作り直し待ちのあいだは、いまあるものをすべて出す。現行の版しか持たない端末(後から入った端末)では、切り替えの後に編集されたアイテムは出ない
- 家族のだれかの進行中の家族リカバリー(ADR-004 改訂 判断 8)は `UnlockedVault.familyRecoveriesInProgress`(同期の応答の `recovery_pending`。メモリのみ。ロック中は空。自分への要求も入る)。残りの秒数は端末の時計で数えた目安(同期の応答にサーバーの今の時刻が無い)なので、秒まで正しい表示と「止める」は `AppRuntime.familyRecoveryStatus` を使う。形の違う要素は読み飛ばす(同期を止めない)
- 検索とタグは `gkx.app.search` の `ItemSearchIndex`(検索・タグの木)と `gkx.domain.TagPath`(タグの正規形)を使う(Swift で再実装しない)。索引は解錠中の一覧から作ってメモリにだけ置き、入れるのは名前・URL・ユーザー名・タグだけ(パスワード・メモ・カード番号は入れない)。タグの保存値は `ItemContent.withTags` でそろえる
- 同期がつながらないときの案内は `SyncStatusInfo.connectionHint(serverUrl, deviceOnline)`。「Tailscale を開く」(`OPEN_TAILSCALE`)を出すのは、状態が `OFFLINE` で理由が通信そのものの失敗(`network_error`)、端末はオンライン、接続先が `*.ts.net` のときだけ。サーバーが応答した失敗(4xx・5xx・429)・指紋の不一致・端末のオフラインでは出さない
- ゴミ箱(`ItemRepository.trash` / `restoreFromTrash`)の 30 日(`TRASH_RETENTION_SECONDS`)は端末の表示の規則で、端末の時計で数える(版の順序の判定には使わない)。サーバーも削除から 30 日で、削除(tombstone)より前の版をすべて消す(2026-12-25 の人間の決定。古い世代の、最新でない版も上書きから 30 日で消える)。消えた版は同期の変更として流れないので、端末の写しは残る。復元(`restoreFromTrash` / `restoreVersion`)は端末の写しだけを使い、サーバーに取りに行かない。削除の版しか持たない端末(後から同期した端末)では `TrashedItem.canRestore` が false で、戻そうとすると `NotFound` が返る
- 導入の後半(承認者の選択 → 自動入力の有効化)の次の段は `SetupGuide`(`UnlockedVault.setupGuide(autoFillEnabled)`)で決める(Swift で段を決めない)。サーバーに家族リカバリーの設定を問い合わせ、判定そのものは何も保存しない。画面は `SetupGuideCoordinator`(`AppContainer.setupGuide`。導入の直後に出し、解錠の直後・前面への復帰・家族リカバリーの画面を閉じたときに読み直す)。Mac は自動入力拡張が無いので `autoFillEnabled = true` を渡す。承認者をまだ選べないとき(承認待ち・名簿の登録前・家族が自分だけ)・通信できないときは止めずに自動入力へ進める
- 拡張でのログインの保存(FR-047。ADR-018 改訂)は `AutoFillSession.planSaveLogin`(何を出すかの判定)/ `saveNewLogin` / `saveLoginUpdate` だけを使う(`saveLoginUpdate` は生体と利用者の承認の直後にだけ呼ぶ)。置く先は受け渡し領域(`PasskeyInbox`。名前はパスキーのままだが、ログインの新規と更新も入る。`version` 1 = 新しいアイテム、2 以上 = 既存のアイテムの更新)で、拡張は DB に書かない。更新で変えるのはパスワードだけ。iOS の入口は 26.2 以降の `prepareInterface(for: ASSavePasswordRequest)`(拡張の Info.plist の `SupportsSavePasswordCredentials`)。画面なしの入口(`performWithoutUserInteractionIfPossible(savePasswordRequest:)`)では保存せず「画面が要る」と答える(生体と確認を必ず通す)。画面の状態は `SaveLoginViewModel`(`apps/ios/Shared/SaveLogin.swift`)で、更新の相手は Kotlin の計画が挙げたものだけを受ける。OS の候補ストアへは拡張から書かない(本体が取り込んだ後に預ける)
- Mac の Chrome 拡張の受け口(`apps/ios/Mac/Bridge/`。ADR-023)は、要求ごとに `BridgeApprovalModel` を作り、自動入力拡張と同じ口(`AutoFillBackend` = 置き場を読み取り専用で開いて生体で解錠)で毎回生体を求める。見せるのは `AutoFillSession` の候補のうち `matchesSite`(= `UrlMatch`)のものだけで、Swift では origin とアイテムを比べない。電文の形(未知の欄・型・版を拒む)は `BridgeMessages` の 1 か所で確かめ、テストは契約の例(`protocol/native-messaging/examples/`)を読む。同時に 1 件(ほかは `busy`)、取り消し・時間切れ・拡張の切断の後は 3 秒、`no_match`・`not_ready` の後は 1 秒 `busy`。要求が終わったら(承認・取り消し・時間切れ・切断・画面のロックやスリープ)必ず `AutoFillBackend.cancel()` で OS の生体の確認を取り下げ、開いた保管庫を閉じる。ソケットの相手は `BridgePeer`(`apps/ios/BridgeWire/`)で確かめる: 受け口は相手がヘルパーか、ヘルパーは相手が本体かを、識別子と Team ID(署名の情報。証明書の OU ではない)で見る。署名なしのビルドは誰も通さない(ヘルパーは DEBUG のテスト用ソケットだけ確かめずに使う)。画面に出すホストは `BridgeRequest.host`(検査済みの origin から切り出す。punycode を戻さない)。枠・上限・ソケットのパスは、ヘルパーと共用の `apps/ios/BridgeWire/`(共通部と `Shared/` を使わない)に置く
- Chrome の拡張 ID は、ビルド設定 `GKX_CHROME_EXTENSION_ID`(`apps/ios/Config/Base.xcconfig`)の 1 か所に置く。ヘルパーは自分の Info.plist(`GKXChromeExtensionID`)から読み、アプリの登録(`ChromeHostRegistration.bundled()`)は同梱のヘルパーの Info.plist から読む(別の場所に書かない)。空のあいだは、ヘルパーは誰も通さず、登録もできない。マニフェストを書く先は、利用者が選んだ `…/Google/Chrome`(かその中の `NativeMessagingHosts`)だけで、`name` が GilKaxa のホスト名でない既存のファイルは上書きも削除もしない。テストは一時ディレクトリの `Google/Chrome` に書く
- `gkx.app.search` と `gkx.app.recovery` は `checkUseCaseImports` の対象外(検査するユースケースは `admin` / `onboarding` / `vault` / `importer`、土台は `device` / `common` / `passkey`)。対象に入れるまでは、ユースケース間の import をレビューで見る
