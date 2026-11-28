# バックアップとリストア

出典: `server/internal/ops/backup.go`・`retention.go`・`restore.go`、`server/cmd/gilkaxad/backup.go`・`restore.go`、`server/internal/config/config.go`、`server/compose.yaml`、`server/.env.example`、設計書 FR-012。

## 1. 仕組み(確認済みの事実)

- 日次で SQLite のスナップショットを取り、**age で暗号化**して保存する(`gilkaxa-<UTC 日時>.db.age`。例 `gilkaxa-20261128T150405Z.db.age`)。平文は暗号化の直後に消す。
- 暗号化に使うのは **公開鍵だけ**。復号用の秘密鍵はサーバーに置かない。
- `GILKAXA_AGE_RECIPIENT` が無い(`meta.age_recipient` も空)と **バックアップは行われない**(起動ログに警告が 1 回出る)。公開鍵は起動時に確認されるので、後から設定した場合は `docker compose up -d gilkaxad` で再起動する。
- 起動後、最新のバックアップから 24 時間経つまで待ってから次を取る(再起動のたびには増えない)。失敗したら 1 時間後に再試行する。
- 結果は `ops_event` に記録され、管理者の `GET /v1/admin/status` の `last_backup`(時刻と成否)で見られる。

## 2. age の鍵を作って別の場所に保管する

1. 作業用の端末(サーバーとは別の Mac など)で age を入れる(例: `brew install age`)。【要確認:age のインストール方法は公式で確認する】
2. 鍵を作る。

   ```bash
   age-keygen -o gilkaxa-backup.agekey
   ```

   - 画面に `Public key: age1...` が出る。これが **公開鍵**(秘密ではない)。ファイル `gilkaxa-backup.agekey` の `AGE-SECRET-KEY-...` が **秘密鍵**。
3. **秘密鍵を、サーバーとは別の場所に保管する。** 秘密鍵が無いとバックアップは復号できない。サーバーと一緒に失う場所(同じホスト、同じ家の同じ引き出し)だけに置かない。
   - 例: 1Password に保存 + 紙に印刷して家の外(実家・貸金庫など)に 1 部。リカバリーキットとは別の封筒にする(キットと秘密鍵が同時に盗まれると被害が大きいため)。
   - 秘密鍵をチャット、リポジトリ、`.env`、サーバーのボリュームに置かない。
4. 公開鍵だけを `server/.env` に書き、再起動する。

   ```bash
   # server/.env
   GILKAXA_AGE_RECIPIENT=age1...(公開鍵)
   ```

   ```bash
   docker compose up -d gilkaxad
   docker compose logs gilkaxad | grep バックアップ    # 「バックアップを有効にしました」が出る
   ```

5. 保管した秘密鍵が **本当に使えるか** を一度確かめる(§5.2 の手順で、取れたバックアップを別のディレクトリに復元してみる)。確かめていない秘密鍵は無いのと同じ。

## 3. 世代の設定

| 変数 | 既定 | 範囲 | 意味 |
| --- | --- | --- | --- |
| `GILKAXA_BACKUP_DAILY` | 7 | 1〜3650 | 新しい日から数えて残す日数(UTC の日ごとに最新の 1 件) |
| `GILKAXA_BACKUP_WEEKLY` | 4 | 0〜3650 | 新しい週から数えて残す週数(ISO 週ごとに最新の 1 件。0 で週次なし) |

- 最新の 1 件は設定に関わらず必ず残る。
- 保存先とコピー先の両方に同じ世代管理が適用される。形式外のファイル名には触れない。
- 範囲外の値や数字でない値を入れるとサーバーは起動時にエラーで止まる。

## 4. 保存先とコピー先

既定の保存先は `GILKAXA_BACKUP_DIR`(既定 `/data/backups`、`gilkaxad-data` ボリューム内)。**同じボリュームだけでは、ディスク故障や誤操作と一緒に失う。** 別の場所にコピーする。

### 4.1 `GILKAXA_BACKUP_COPY_DIR`(ホストのディレクトリへコピー)

1. `server/compose.yaml` の `gilkaxad.volumes` のコメント例を有効にし、ホストのディレクトリをマウントする(例)。

   ```yaml
   - /mnt/backup:/backup-copy
   ```

2. `.env` に **コンテナ内のパス** を書く。

   ```bash
   GILKAXA_BACKUP_COPY_DIR=/backup-copy
   ```

3. コンテナは nonroot(UID 65532)で動く。ホスト側のディレクトリは、このユーザーが書ける権限にする(例: `sudo chown 65532:65532 /mnt/backup`)。
4. ホスト側のディレクトリを、さらに外部(別のディスク、NAS、クラウド)へ同期する(§4.3)。

### 4.2 `GILKAXA_BACKUP_COPY_CMD`(外部コマンド)には頼れない

- 値は空白区切りで、シェルを経由せず実行される。`{file}`(保存したファイルの絶対パス)と `{name}`(ファイル名)が置換される(どちらも無ければ末尾に `{file}` が足される)。実行の上限は 10 分。
- **サーバーのイメージは distroless で、rclone / scp / sh は入っていない。** そのため、ここに書けるのはイメージに含まれるコマンドだけで、実質は何も無い。外部へ複製したいときは `GILKAXA_BACKUP_COPY_DIR` をマウントし、**ホスト側** で同期する。
- コマンドに認証情報を書かない。

### 4.3 ホスト側で外部へ同期する(例)

ホストの `/mnt/backup` を、rclone などで別の場所へ同期する。ファイルは age で暗号化済みなので、コピー先に置いても中身は読めない。

```bash
# 例(ホストで実行。設定済みのリモート名 offsite を使う。cron や launchd で日次に)
rclone copy /mnt/backup offsite:gilkaxa-backup
```

- 【要確認:rclone のリモート設定と定期実行の方法は環境ごとに決める。この手順書では指定しない】

## 5. リストア(`gilkaxad restore`)

構文(`server/cmd/gilkaxad/restore.go`):

```text
gilkaxad restore --identity <age の秘密鍵ファイル> --in <暗号化バックアップ(*.db.age)> --data-dir <復元先のデータディレクトリ>
```

3 つとも必須。動作(`server/internal/ops/restore.go`):

- 復元先に `gilkaxa.db`(と `-wal` / `-shm`)が **既にあれば何もせず拒否** する(既存の DB を上書きしない)。復元先は空の DB の場所にする。
- 秘密鍵は、この呼び出しの間だけ読まれる(サーバーの設定・DB には置かない)。
- 復号結果が SQLite の DB でなければ中止する。改ざん・切り詰めがあれば失敗する。
- 復元後は通常起動で、マイグレーション(前進のみ)が適用される。
- 【T76 で確定】設計(付録 B.3a)では、`gilkaxad restore` が系統の識別子(`restore_id` など)の更新と確認コードの出力も行う。現行の実装(`restore.go`)は DB の配置だけで、これらは T70〜T76 で追加される。出力と手順は T76 で更新する。

### 5.1 手順(compose で動かす場合)

**サーバーを起動する前に** 実行する(先に起動すると空の DB が作られ、復元が拒否される)。

```bash
cd GilKaxa/server

# 1. tailscale だけ先に上げる(gilkaxad の network_mode が tailscale を指すため)
docker compose up -d tailscale

# 2. 秘密鍵ファイルとバックアップを、一時的にコンテナへ渡して復元する
#    (秘密鍵は読み取り専用でマウント。コンテナの UID 65532 が読める権限にしておく)
docker compose run --rm --no-deps \
  -v "$PWD/gilkaxa-backup.agekey:/id/age.key:ro" \
  -v "$PWD/restore-in:/in:ro" \
  gilkaxad restore --identity /id/age.key --in /in/gilkaxa-<日時>.db.age --data-dir /data

# 3. 起動する
docker compose up -d gilkaxad
```

- 【要確認:`docker compose run --no-deps` が `network_mode: service:` のサービスで期待どおり動くか、秘密鍵ファイルの権限(UID 65532 から読める)の扱い、`gilkaxad` の ENTRYPOINT へ引数 `restore ...` が渡ること。T62 の実復旧で確認して直す】
- 復元先 `/data` は `gilkaxad-data` ボリューム。ボリュームは初回にイメージの `/data`(所有者 65532)を引き継ぐ。
- 復元が終わったら、秘密鍵のファイルをホストの作業場所から消す。

### 5.2 動作確認だけをしたい場合(本番に影響させない)

空のディレクトリを使い、`docker run` でイメージを直接動かす。本番のボリュームは使わない。

```bash
mkdir -p restore-check
docker run --rm --user "$(id -u):$(id -g)" \
  -v "$PWD/gilkaxa-backup.agekey:/id/age.key:ro" -v "$PWD/restore-in:/in:ro" \
  -v "$PWD/restore-check:/out" <gilkaxad のイメージ> \
  restore --identity /id/age.key --in /in/<ファイル> --data-dir /out
ls restore-check/gilkaxa.db      # 復元された DB がある
rm -r restore-check              # 検証が済んだら消す
```

- 【要確認:イメージ名は `docker compose images` で確認する。未検証】

## 6. バックアップに含まれないもの(重要)

バックアップは **SQLite の DB だけ** を暗号化して保存する。`DATA_DIR`(`/data`)の次のファイルは含まれない(`server/internal/ops/cert.go`、`secret.go`)。

| ファイル | 内容 | 失うとどうなるか |
| --- | --- | --- |
| `server_secret`(32 バイト) | 偽ソルト・偽 `recovery_wrap` を作るサーバーの秘密 | **バックアップの対象外。失っても保管データは無事。** 失うと、再起動時に新しい値が作られ、**未知のメンバー(存在しない ID)に返す偽ソルトが変わる**。これはメンバーの存在を隠す(列挙対策)ための値で、変わると同じ ID を以前に問い合わせた者には応答の違いから「実在しない ID」と見分けられうる。実在するメンバーの動作・保管データには影響しない |
| `cert.pem` / `key.pem` | サーバーの自己署名 TLS 証明書と秘密鍵(10 年有効) | **失うと新しい証明書が作られ、SPKI 指紋が変わる。端末は QR で受け取った古い指紋に固定しているので、全端末がつながらなくなる。** M1 には指紋を更新する仕組みが無い(証明書の更新は M3、FR-039) |

つまり、**`cert.pem` と `key.pem` は DB のバックアップとは別に控える必要がある。**(`server_secret` も控えてよいが必須ではない。)

- 控え方(例): データ領域のボリュームから読み出して、暗号化して別の場所に置く。`key.pem` は秘密鍵なので、保管は age 鍵と同じ扱い(別の場所、チャットに貼らない)。

  ```bash
  # ボリューム名は docker volume ls で確認する(compose のプロジェクト名が前に付く。例: server_gilkaxad-data)
  docker run --rm -v <ボリューム名>:/data:ro -v "$PWD":/out busybox \
    tar -C /data -cf /out/gilkaxa-cert.tar cert.pem key.pem
  age -r <公開鍵 age1...> -o gilkaxa-cert.tar.age gilkaxa-cert.tar && rm gilkaxa-cert.tar
  ```

- 【要確認:上のコマンド(busybox イメージ、tar の出力先の権限)は未検証。T62 で確認する。証明書と鍵をバックアップに含める実装変更は人間に提案する価値がある。現状では手動の控えが唯一の対策】
- 復元のときは、`gilkaxad` を **起動する前** に控えた `cert.pem` / `key.pem` を `/data` に戻す(`ops/recovery-server.md` の手順 5)。

## 7. 定期点検

月 1 回、次を確かめて記録する。

- [ ] 管理者の `last_backup` が 24 時間以内で成功している(アプリの管理画面。【要確認:画面の場所は T50〜 で確定】)
- [ ] コピー先(ホストのディレクトリ、外部)に最新のファイルがある
- [ ] 年 1 回: 秘密鍵で実際に復元できる(§5.2)

| 点検日 | `last_backup` | コピー先の最新 | 復元の確認 | 実施者 |
| --- | --- | --- | --- | --- |
| | | | | |
