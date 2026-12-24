# 導入手順(サーバーの立ち上げと初代管理者の導入)

対象: 自宅のホスト(Docker が動く Mac / Linux)に GilKaxa のサーバーを立て、初代管理者の iPhone をつなぐ。
出典: `server/compose.yaml`、`server/.env.example`、`server/internal/config/config.go`、`server/cmd/gilkaxad/main.go`、設計書 §11.1・付録 A.4。
関連: Tailscale の準備は `ops/tailscale.md`、バックアップは `ops/backup.md`。

> 秘密の値(認証キー、age の秘密鍵)はこのファイルにも、リポジトリにも、チャットにも書かない。`.env` はコミットしない(`.gitignore` で除外済み)。

## 1. 前提

| 項目 | 内容 |
| --- | --- |
| ホスト | Docker Engine と Docker Compose v2 が動く(`docker compose version`)。TUN デバイス(`/dev/net/tun`)が使えること(compose が `tailscale` コンテナに渡す) |
| Tailscale | tailnet があり、ACL(`ops/tailscale.md` §2)と認証キー(同 §4)が用意できている。全体の順番は `ops/tailscale.md` の「進める順番」 |
| ポート | ホストのポートは開けない・公開しない(compose はポートを公開していない。ADR-007) |
| 管理者の iPhone | GilKaxa アプリが入り、Tailscale アプリで同じ tailnet に参加して接続している(`ops/tailscale.md` §1) |
| 人 | 管理者は 1 家庭 1 人(A-01)。初回 QR は管理者本人が読む |

## 2. 環境変数

`server/.env.example` を `server/.env` にコピーして値を入れる。

| 変数 | 必須 | 既定 | 内容 |
| --- | --- | --- | --- |
| `GILKAXA_PUBLIC_HOST` | 必須 | なし | tailnet 上のサーバー名(MagicDNS 名。例: `gilkaxa.<tailnet>.ts.net`)。スキーム・ポート・パスは書かない。証明書の SAN と接続 URL(`https://<host>/`)に使う。**`.ts.net` で終わる名前にする**(iOS アプリの ATS の例外が `*.ts.net` だけのため。ADR-017) |
| `TS_AUTHKEY` | 必須 | なし | `tag:gilkaxa-server` 付きの認証キー。`ops/tailscale.md` §4 のとおり発行する。値はここに書かない |
| `TS_HOSTNAME` | 任意 | `gilkaxa` | tailscale コンテナのホスト名。`GILKAXA_PUBLIC_HOST` の先頭ラベルと合わせる |
| `GILKAXA_LOG_LEVEL` | 任意 | `info` | `debug` / `info` / `warn` / `error` |
| `GILKAXA_SHUTDOWN_TIMEOUT` | 任意 | `10s` | 終了シグナル後に処理中の要求を待つ上限 |
| `GILKAXA_AGE_RECIPIENT` | 任意(推奨) | なし | バックアップ暗号化用の age 公開鍵(`age1...`)。未設定だとバックアップは行われない。詳細は `ops/backup.md` |
| `GILKAXA_BACKUP_DIR` | 任意 | `/data/backups` | 暗号化バックアップの保存先(コンテナ内パス) |
| `GILKAXA_BACKUP_COPY_DIR` | 任意 | なし | 保存後の複製先(コンテナ内の絶対パス)。compose の `volumes` でホストのディレクトリをマウントする |
| `GILKAXA_BACKUP_COPY_CMD` | 任意 | なし | 保存後に実行する外部コマンド。イメージ(distroless)には実質使えるコマンドが無い。`ops/backup.md` 参照 |
| `GILKAXA_BACKUP_DAILY` / `GILKAXA_BACKUP_WEEKLY` | 任意 | 7 / 4 | 保持する日次 / 週次の世代数 |
| `GILKAXA_OPS_EVENT_RETENTION_DAYS` | 任意 | 90 | 運用の記録(DB の `ops_event`)を残す日数(1〜3650)。§6 参照 |
| `GILKAXA_SELFCHECK_INTERVAL` | 任意 | `1h` | セルフチェックの間隔(1 分以上)。起動時にも 1 回行う。§7 参照 |
| `GILKAXA_SELFCHECK_DISK_MIN_MB` | 任意 | 1024 | ディスクの空きがこの値(MB)を下回ると警告する |
| `GILKAXA_SMTP_ADDR` | 任意 | なし | 異常をメールでも知らせるときの SMTP サーバー(`host:port`)。**空ならメールは送らない** |
| `GILKAXA_SMTP_FROM` / `GILKAXA_SMTP_TO` | `GILKAXA_SMTP_ADDR` を設定したら必須 | なし | 差出人 / 宛先のメールアドレス(宛先はカンマ区切りで複数可) |
| `GILKAXA_SMTP_USERNAME` / `GILKAXA_SMTP_PASSWORD` | 任意 | なし | SMTP の認証(両方設定するか、両方空)。パスワードは秘密。値はここに書かない |
| `GILKAXA_SMTP_ALLOW_PLAINTEXT` | 任意 | `false` | `true` のときだけ、TLS に対応しない認証なしの中継へ平文で送る(§7.1)。認証とは併用できない |

- `GILKAXA_LISTEN_ADDR`(既定 `:443`)と `GILKAXA_DATA_DIR`(既定 `/data`)は compose が固定で渡す。`.env` には書かない。
- `GILKAXA_` で始まる未知の変数があると、サーバーは起動時にエラーで止まる(綴り間違いの検出)。

## 3. 手順

### 3.1 取得と設定

```bash
git clone <このリポジトリの URL> GilKaxa
cd GilKaxa/server
cp .env.example .env
# .env を編集して GILKAXA_PUBLIC_HOST と TS_AUTHKEY(と、使うなら GILKAXA_AGE_RECIPIENT)を入れる
```

- `.env` の権限は本人だけが読める設定にする(`chmod 600 .env`)。

### 3.2 起動

```bash
docker compose up -d --build
docker compose ps
```

- `tailscale` と `gilkaxad` が両方 `running` になること。
- Tailscale の管理画面(Machines)に `TS_HOSTNAME` のノードが `tag:gilkaxa-server` 付きで現れること。
- 名前の衝突に注意: 同じ名前の古いノードが残っていると、新しいノードは `gilkaxa-1` のように別の名前になり、`GILKAXA_PUBLIC_HOST` と合わなくなる。古いノードは先に管理画面から削除する。

### 3.3 初回の QR と指紋を確認する(1 回だけ)

サーバーは管理者が居ないときに限り、初代管理者の招待(`role=admin`、有効期間 1 時間)を 1 件発行し、接続 QR を **標準出力に 1 回だけ** 表示する(再表示はできない)。

```bash
docker compose logs gilkaxad
```

- `=== GilKaxa 初回接続 QR ===` の枠に、サーバー URL・SPKI 指紋・サーバー ID と QR が出る。
- 同じログ(JSON)の `TLS 証明書を用意しました` の行にも `spki_sha256_base64`(SPKI 指紋)が出る。2 つが一致することを確かめ、指紋を控える(紙か 1Password。秘密ではない)。
- QR は招待トークンを含む。スクリーンショットを撮らない・他人に見せない・チャットに貼らない。
- QR はログ(`docker compose logs`)に残る。表示されたらすぐ管理者の導入まで進める(1 時間で失効する)。
- QR を取りこぼした・期限が切れた場合: 未使用のまま 1 時間が過ぎてから `docker compose restart gilkaxad` すると、期限切れの招待を消して新しく発行し直す。**管理者がまだ誰も参加していない場合に限り**、`docker compose down -v` でボリュームごと作り直してもよい(証明書が作り直されるので指紋が変わる。誰も指紋を固定していない今なら問題ない)。

### 3.4 初代管理者の導入(iPhone)

1. iPhone の Tailscale を VPN オンにする。
2. GilKaxa アプリで QR を読む。サーバー URL と指紋が固定され、指紋が手順 3.3 の控えと一致することを確かめる。
3. マスターパスワードを決める。シークレットキー(SK)と復旧コード(RC)が生成される。
4. **リカバリーキット**(SK、復旧コード RC、アカウント ID、サーバー接続 QR)を印刷して保管する。保存確認が終わるまでアプリは先へ進めない。キットの保管場所は家の外にも 1 部(`ops/recovery-disaster.md` の前提)。
5. 管理者の導入は自己承認なしで `active` になる(設計書 A.4 の手順 0)。

> 画面名・ボタンの文言はアプリ実装(T50〜)で確定する。【要確認:T62 でアプリの実際の文言に合わせて直す】

### 3.5 バックアップと証明書の控えを用意する

- `ops/backup.md` に従って age の鍵を作り、公開鍵を `.env` の `GILKAXA_AGE_RECIPIENT` に入れてから `docker compose up -d gilkaxad` で再起動する(起動時に公開鍵を確認するので、後から設定した場合は再起動が必要)。
- サーバーの証明書(`cert.pem` / `key.pem`)と `server_secret` は暗号化バックアップに含まれるので、手で控える必要は無い(age の秘密鍵を保管しておく。`ops/backup.md` §6)。

## 4. 成功の判定

- [ ] `docker compose ps` で `tailscale` と `gilkaxad` が `running`
- [ ] `docker compose logs gilkaxad` に `待受を開始しました` が出ている
- [ ] 管理者の iPhone と Mac から `/v1/hello` が JSON を返す(`proto` / `server_id` / `server_version`)。確かめ方は `ops/tailscale.md` §6
- [ ] アプリで管理者の導入が完了し、リカバリーキットを保管した
- [ ] 再起動(`docker compose restart gilkaxad`)しても指紋が同じ(`spki_sha256_base64` が変わらない)
- [ ] `docker compose restart gilkaxad` 後に新しい QR が出ない(管理者が居るため)
- [ ] 24 時間以内に `docker compose logs gilkaxad` で `バックアップを作成しました` が出る(`GILKAXA_AGE_RECIPIENT` を設定した場合)

## 5. 所要時間の記録欄(T62 の検証用)

| 項目 | 内容 |
| --- | --- |
| 実施日 | |
| 実施者 | |
| ホスト・Docker の版 | |
| clone から `docker compose up -d` まで | 分 |
| 初回 QR の確認から管理者導入の完了まで | 分 |
| つまずいた点・手順書の直し | |

## 6. ログの保持(FR-029)

サーバーが残す記録は 2 種類ある。どちらにもアイテム名・ユーザー名・URL などの内容は入らない(ログは許可した属性だけを出し、それ以外の値は `[REDACTED]` に置き換える)。

| 記録 | 置き場 | 中身 | 消え方 |
| --- | --- | --- | --- |
| 運用の記録(`ops_event`) | DB(`gilkaxad-data` ボリューム) | バックアップの成否、端末の登録・無効化、復旧、復元の宣言などの時刻と種類(メンバー・端末の ID を含むことがある) | **期間**で消す。`GILKAXA_OPS_EVENT_RETENTION_DAYS`(既定 90 日)を過ぎたものを、1 時間ごとの削除ジョブが消す |
| 標準出力のログ(`docker compose logs`) | ホストの Docker(json-file) | 起動・待受・削除ジョブ・バックアップなどの構造化ログ | **大きさ**で消す。1 コンテナあたり 10 MB × 5 ファイル(最大 約 50 MB)を超えると古いものから消える |

- 標準出力のログを期間で消せない理由: Docker の json-file ドライバは大きさ(`max-size` / `max-file`)でしか回らず、日数の指定が無い。そのため「期間」は `ops_event` で、標準出力は「大きさ」で抑える。上限は `server/compose.yaml` の `x-logging` で変えられる(変えたら `docker compose up -d` でコンテナを作り直す。既存のコンテナには効かない)。
- 標準出力のログも日数で消したい場合は、ホスト側で行う(例: Docker のログドライバを `journald` にして journald の保持期間を使う)。この手順書の範囲外。
- 例外: 「最後のバックアップの結果」と「直近の復旧」は、それぞれ最新の 1 件だけ保持期間を過ぎても残す(管理者のアプリの表示に使うため)。新しい結果が入ると、古い 1 件は次の削除で消える。
- 初回の接続 QR(§3.3)も標準出力のログに残る。招待は 1 時間で失効し 1 回しか使えないが、気になる場合は導入後に `docker compose up -d --force-recreate gilkaxad` でコンテナを作り直すとログが消える(データは `gilkaxad-data` に残る)。

## 7. セルフチェックと異常の通知(FR-028)

サーバーは起動時と定期(既定 1 時間ごと)に、次の 5 項目を自分で確かめる(5 つ目は、家族リカバリーを設定している人が居るときだけ出る)。結果と直し方は、管理者のアプリ(`GET /v1/admin/status` の `self_check`)に出る。

既定値は決定済み(2026-12-25 人間の決定。仮の値ではない): 運用の記録の保持 90 日(§6)/ セルフチェックの周期 1 時間 / ディスクの空きの下限 1024 MB / バックアップを古いとみなすまで 48 時間 / 証明書の警告は期限の 30 日前から / 通知は同じ異常が 2 回続いたとき(§7.1)。

| 項目 | 異常とみなす条件 | 主な直し方 |
| --- | --- | --- |
| ディスクの空き | データ(`/data`)かバックアップ先の空きが `GILKAXA_SELFCHECK_DISK_MIN_MB`(既定 1024 MB)未満 | ホストの空きを増やす。バックアップの世代(`GILKAXA_BACKUP_DAILY` / `GILKAXA_BACKUP_WEEKLY`)を減らす |
| バックアップ | `GILKAXA_AGE_RECIPIENT` が未設定 / 最後のバックアップが失敗 / 最後の成功から 48 時間を超えた / 起動から 1 時間たっても 1 回も成功していない | `ops/backup.md`。`docker compose logs gilkaxad` の「バックアップに失敗」の行を確かめる |
| 証明書の期限 | 期限まで 30 日未満、または期限切れ(証明書は 10 年有効) | 証明書を作り直すと指紋が変わり、全端末の接続のやり直しが要る。指紋を保ったままの更新は今後の版(FR-039)。サーバーとアプリを最新版にする |
| Tailscale の接続 | gilkaxad のネットワーク(`tailscale` コンテナと共有)に tailnet のアドレス(`100.64.0.0/10` か `fd7a:115c:a1e0::/48`)が無い | `ops/tailscale.md` §7.2 の順に確かめる |
| 家族リカバリーの断片 | 保存してある家族リカバリーのサーバーの断片のうち、今の `server_secret` で開けないものがある(DB だけを復元して `server_secret` を戻さなかった、など) | バックアップから DB と一緒に `server_secret` も戻す(`ops/backup.md` §6)。戻せないときは、家族リカバリーを使っている人がアプリの設定から設定し直す(それまでその人の家族リカバリーは使えない。保管したデータは無事) |

- 結果は標準出力のログにも出る(`セルフチェックを実行しました` / `セルフチェックで異常が見つかりました`。項目の ID だけ)。結果が変わったときと起動時には `ops_event`(`self_check` / `self_check_failed`)にも 1 件残る。
- **バックアップを設定していないサーバーは、常に「バックアップ」が異常になる**(`GILKAXA_AGE_RECIPIENT` が空。管理者のアプリに警告が出続け、メールを設定していれば起動の約 1 分後に 1 通届く)。直し方は `ops/backup.md` の手順で age の鍵を作り、公開鍵を `server/.env` の `GILKAXA_AGE_RECIPIENT` に入れて `docker compose up -d gilkaxad`。バックアップなしで運用する設定は用意していない(サーバーが壊れると保管したデータを戻せないため)。
- Tailscale の判定は「アドレスが付いているか」だけを見る。次のものは見逃す: tailnet の中で実際に届くか、ACL の誤り、**ノードの鍵の失効**(失効してもアドレスがインターフェースに残っているあいだは正常と出る)。正常と出ているのに届かないときは `ops/tailscale.md` §7.1、ノードの鍵の期限は同 §4。
- Tailscale が切れているあいだは、管理者のアプリもサーバーに届かない。**この異常に気づく手段はメールだけ**なので、放置する運用ならメールを設定する。

### 7.1 メールの通知(任意)

設定しなければメールは 1 通も送らない。設定するときは `server/.env` に次を入れて `docker compose up -d gilkaxad` で再起動する。

```bash
GILKAXA_SMTP_ADDR=smtp.example.com:587     # 465 は最初から TLS、それ以外は STARTTLS
GILKAXA_SMTP_FROM=gilkaxa@example.com
GILKAXA_SMTP_TO=admin@example.com          # 複数ならカンマ区切り
GILKAXA_SMTP_USERNAME=<ユーザー名>          # 認証が要らない中継なら 2 つとも空
GILKAXA_SMTP_PASSWORD=<このサーバー専用のパスワード>
```

- 送るのは、同じ項目の異常が 2 回続けて確認されたとき(最初の異常の 1 分後に確かめ直す。起動直後の一時的な異常では送らない)。同じ異常が続いているあいだは送り直さず、直ってから再び異常になったらまた送る。直ったことの通知は送らない。
- **サーバーを再起動すると数え直す**。異常が続いたまま再起動すると、起動の約 1 分後に同じ異常のメールがもう一度届く(「通知済み」はメモリだけに持つ。再起動後の知らせ直しとして、そのままにしている)。
- メールに入る情報は次のものだけ。アイテム・メンバー・端末の情報、鍵、トークンは入らない。
  - 件名: `[GilKaxa] サーバーの異常: ` と異常の項目の名前(ディスクの空き / バックアップ / 証明書の期限 / Tailscale の接続 / 家族リカバリーの断片)
  - 本文: サーバーの名前(`GILKAXA_PUBLIC_HOST`)、確認した時刻、項目ごとの状態の説明(空きの MB と下限、最後のバックアップの時刻、証明書の期限の日付)と直し方(手順書の名前、環境変数の名前、`docker compose` のコマンド)
- メールを設定していると、家族リカバリーの動きでも 1 通ずつ届く(異常の通知と違い、1 回めで送る): 要求の開始(`[GilKaxa] 家族リカバリーの要求がありました`)、完了(`…が完了しました`)、完了の取り消し(`…が取り消されました`)。本文はサーバーの名前と時刻と次にすることだけで、**誰の要求かは書かない**(管理者のアプリで見る)。心当たりの無い要求は、48 時間以内に本人か承認者のアプリで止める。送信に失敗したら 10 秒・1 分・5 分後に送り直し、それでも送れなければログだけが残る(要求そのものは成立する。送り直しはメモリだけで、再起動すると失われる)。
- **TLS は必須**(既定)。465 番は最初から TLS、それ以外のポートは STARTTLS で TLS に上げる。上げられないサーバーには送らず、ログに `異常の通知メールを送れませんでした` が出る。
- TLS に対応しない認証なしの中継(家の中の SMTP)を使うときだけ、`GILKAXA_SMTP_ALLOW_PLAINTEXT=true` を足す。このときメールは平文で流れ、同じネットワークの他の機器から上の情報(サーバーの名前と異常の内容)が読める。秘密は含まれないが、tailnet の名前を知られたくない場合は使わない。認証(`GILKAXA_SMTP_USERNAME`)とは併用できない(起動時エラー)。
- パスワードは、メールサービスの「アプリ パスワード」など、このサーバー専用で取り消せるものを使う。`.env` は `chmod 600`。値はログにも設定の表示にも出ない(起動ログの `config.smtp` は `true` / `false` だけ)。
- 認証情報は TLS の上でしか送らない。サーバーの証明書は検証する(自己署名の SMTP サーバーには送れない)。
- 送信に失敗すると、ログに `異常の通知メールを送れませんでした` が出て、次のセルフチェックでもう一度送る。設定の確認には、`GILKAXA_SELFCHECK_DISK_MIN_MB` を一時的に大きな値(例 `1048576`)にして再起動し、約 1 分後にメールが届くことを見る(確認後に戻す)。
